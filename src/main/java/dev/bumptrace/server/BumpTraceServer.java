package dev.bumptrace.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.LogSanitizer;
import dev.bumptrace.service.AnalysisPipeline;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;

/**
 * Local-only HTTP API + optional static file server for BumpTrace's "Analyze Your Project" workflow.
 *
 * SECURITY: Always binds to loopback (127.0.0.1). Maven projects execute arbitrary plugins and tests;
 * temporary-copy execution is NOT secure sandboxing. Do not expose this server publicly.
 */
public final class BumpTraceServer implements AutoCloseable {

    public static final String TOKEN_HEADER = "X-BumpTrace-Token";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SECURITY_WARNING =
            "Local-only MVP. Maven projects execute arbitrary plugins and tests; "
                    + "temporary-copy execution shares the host OS, network, and ~/.m2/repository and is NOT a secure sandbox.";

    private final HttpServer server;
    private final JobManager jobManager;
    private final JobStore jobStore;
    private final ZipSafetyExtractor zipExtractor;
    private final GitRepoFetcher gitFetcher;
    private final MultipartParser multipartParser;
    private final Path staticDir;
    private final String apiToken;
    private final byte[] apiTokenBytes;

    public BumpTraceServer(int port, Path jobsDir, Path staticDir, Path defaultJavaHome) throws IOException {
        this(port, jobsDir, staticDir, defaultJavaHome, null);
    }

    public BumpTraceServer(int port, Path jobsDir, Path staticDir, Path defaultJavaHome, String configuredToken) throws IOException {
        this.jobStore = new JobStore(jobsDir);
        this.zipExtractor = new ZipSafetyExtractor();
        this.gitFetcher = new GitRepoFetcher();
        this.multipartParser = new MultipartParser();
        this.jobManager = new JobManager(jobStore, zipExtractor, gitFetcher, defaultJavaHome, "maven:3.9.12-eclipse-temurin-21");
        this.staticDir = (staticDir != null && Files.isDirectory(staticDir)) ? staticDir.toRealPath() : null;
        if (configuredToken != null && !configuredToken.isBlank()) {
            String trimmed = configuredToken.trim();
            if (trimmed.length() < 16) {
                throw new IllegalArgumentException("API token must be at least 16 characters long.");
            }
            this.apiToken = trimmed;
        } else {
            byte[] raw = new byte[32];
            RANDOM.nextBytes(raw);
            this.apiToken = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        }
        this.apiTokenBytes = this.apiToken.getBytes(StandardCharsets.UTF_8);

        // Strictly loopback-only binding.
        InetSocketAddress addr = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port);
        this.server = HttpServer.create(addr, 0);
        this.server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "bumptrace-http");
            t.setDaemon(true);
            return t;
        }));
        registerRoutes();
    }

    public String apiToken() {
        return apiToken;
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public JobStore store() {
        return jobStore;
    }

    private void registerRoutes() {
        server.createContext("/api/health", this::handleHealth);
        server.createContext("/api/validate", this::handleValidate);
        server.createContext("/api/jobs", this::handleJobs);
        server.createContext("/", this::handleStatic);
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!checkOriginAndPreflight(ex)) return;
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method not allowed"));
            return;
        }
        EnvironmentStatus env = BuildRunner.probeEnvironment();
        Map<String, Object> envSummary = new LinkedHashMap<>();
        envSummary.put("javaVersion", env.javaVersion());
        envSummary.put("mavenVersion", env.mavenVersion());
        envSummary.put("dockerCliAvailable", env.dockerCliAvailable());
        envSummary.put("dockerDaemonAccessible", env.dockerDaemonAccessible());
        envSummary.put("dockerNote", env.dockerNote());
        envSummary.put("activeIsolationMode", env.activeIsolationMode());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("localOnly", true);
        body.put("bindAddress", "127.0.0.1");
        body.put("authRequired", true);
        body.put("tokenHeader", TOKEN_HEADER);
        body.put("toolVersion", AnalysisPipeline.TOOL_VERSION);
        body.put("schemaVersion", AnalysisPipeline.SCHEMA_VERSION);
        body.put("environment", envSummary);
        body.put("allowedGoals", JobManager.ALLOWED_GOALS.stream().sorted().toList());
        body.put("supportedModes", List.of("github", "zip"));
        body.put("limits", Map.of(
                "maxZipBytes", ZipSafetyExtractor.MAX_ZIP_BYTES,
                "maxTotalUncompressedBytes", ZipSafetyExtractor.MAX_TOTAL_UNCOMPRESSED,
                "maxZipEntries", ZipSafetyExtractor.MAX_ENTRIES,
                "maxJobLogBytes", JobStore.MAX_JOB_LOG_BYTES,
                "minTimeoutSeconds", JobManager.MIN_TIMEOUT_SECONDS,
                "maxTimeoutSeconds", JobManager.MAX_TIMEOUT_SECONDS
        ));
        body.put("securityWarning", SECURITY_WARNING);
        sendJson(ex, 200, body);
    }

    private void handleValidate(HttpExchange ex) throws IOException {
        if (!checkOriginAndPreflight(ex)) return;
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method not allowed"));
            return;
        }
        if (!requireAuth(ex)) return;
        String contentType = Optional.ofNullable(ex.getRequestHeaders().getFirst("Content-Type")).orElse("");
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, Object> normalized = new LinkedHashMap<>();

        if (contentType.toLowerCase().startsWith("multipart/form-data")) {
            Path tmpDir = Files.createTempDirectory("bumptrace-validate-");
            try {
                var mp = multipartParser.parse(contentType, ex.getRequestBody(), tmpDir, MultipartParser.MAX_REQUEST_BYTES);
                validateCommonOptions(mp.fields(), errors, warnings, normalized);

                var preZip = mp.files().get("preZip");
                var brkZip = mp.files().get("breakingZip");
                if (preZip == null) {
                    errors.add("Known-good Maven project ZIP (preZip) is required.");
                } else {
                    try {
                        int count = zipExtractor.preflightScanZip(preZip.tempFile(), "Known-good ZIP");
                        normalized.put("preZip", Map.of("filename", preZip.filename(), "sizeBytes", preZip.sizeBytes(), "entries", count));
                    } catch (ZipSafetyExtractor.InvalidArchiveException e) {
                        errors.add(e.getMessage());
                    }
                }
                if (brkZip == null) {
                    errors.add("Breaking Maven project ZIP (breakingZip) is required.");
                } else {
                    try {
                        int count = zipExtractor.preflightScanZip(brkZip.tempFile(), "Breaking ZIP");
                        normalized.put("breakingZip", Map.of("filename", brkZip.filename(), "sizeBytes", brkZip.sizeBytes(), "entries", count));
                    } catch (ZipSafetyExtractor.InvalidArchiveException e) {
                        errors.add(e.getMessage());
                    }
                }
                normalized.put("sourceMode", "zip");
                normalized.put("projectName", mp.fields().getOrDefault("projectName", "uploaded-maven-project"));
            } catch (IOException e) {
                errors.add("Upload parsing failed: " + LogSanitizer.redact(e.getMessage()));
            } finally {
                CounterfactualInvestigator.deleteQuietly(tmpDir);
            }
        } else {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> json = MAPPER.readValue(readSmallBody(ex.getRequestBody(), 65_536), Map.class);
                Map<String, String> fields = stringifyMap(json);
                validateCommonOptions(fields, errors, warnings, normalized);
                try {
                    var req = gitFetcher.validate(fields.get("repoUrl"), fields.get("preRef"), fields.get("breakingRef"));
                    normalized.put("sourceMode", "github");
                    normalized.put("repoUrl", req.normalizedUrl());
                    normalized.put("preRef", req.preRef());
                    normalized.put("breakingRef", req.breakingRef());
                    normalized.put("projectName", JobManager.deriveProjectNameFromUrl(req.normalizedUrl()));
                } catch (GitRepoFetcher.InvalidGitInputException e) {
                    errors.add(LogSanitizer.redact(e.getMessage()));
                }
            } catch (IOException e) {
                errors.add("Invalid JSON payload: " + LogSanitizer.redact(e.getMessage()));
            }
        }

        warnings.add(SECURITY_WARNING);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("valid", errors.isEmpty());
        resp.put("errors", errors);
        resp.put("warnings", warnings);
        resp.put("normalizedConfig", normalized);
        sendJson(ex, errors.isEmpty() ? 200 : 400, resp);
    }

    private void handleJobs(HttpExchange ex) throws IOException {
        if (!checkOriginAndPreflight(ex)) return;
        if (!requireAuth(ex)) return;
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);

        // /api/jobs
        if (path.equals("/api/jobs") || path.equals("/api/jobs/")) {
            if ("GET".equals(method)) {
                List<Map<String, Object>> list = jobStore.list().stream().map(this::toJobView).toList();
                sendJson(ex, 200, Map.of("jobs", list));
                return;
            }
            if ("POST".equals(method)) {
                handleCreateJob(ex);
                return;
            }
            sendJson(ex, 405, Map.of("error", "Method not allowed"));
            return;
        }

        // /api/jobs/{jobId}[/sub]
        String rest = path.substring("/api/jobs/".length());
        if (rest.contains("..") || rest.contains("\\")) {
            sendJson(ex, 400, Map.of("error", "Invalid job identifier."));
            return;
        }
        String[] parts = rest.split("/");
        if (parts.length == 0 || parts.length > 2) {
            sendJson(ex, 404, Map.of("error", "Unknown job resource."));
            return;
        }
        String jobId = parts[0];
        if (!JobStore.isValidJobId(jobId)) {
            sendJson(ex, 400, Map.of("error", "Invalid job identifier."));
            return;
        }
        Optional<JobRecord> opt = jobStore.get(jobId);
        if (opt.isEmpty()) {
            sendJson(ex, 404, Map.of("error", "Job not found: " + jobId));
            return;
        }
        JobRecord job = opt.get();

        if (parts.length == 1) {
            if ("GET".equals(method)) {
                sendJson(ex, 200, toJobView(job));
                return;
            }
            if ("DELETE".equals(method)) {
                try {
                    jobStore.delete(jobId);
                    sendJson(ex, 200, Map.of("deleted", true, "jobId", jobId));
                } catch (IllegalStateException e) {
                    sendJson(ex, 409, Map.of("error", e.getMessage()));
                }
                return;
            }
            sendJson(ex, 405, Map.of("error", "Method not allowed"));
            return;
        }

        String sub = parts[1];
        if (!"GET".equals(method)) {
            sendJson(ex, 405, Map.of("error", "Method not allowed"));
            return;
        }
        switch (sub) {
            case "logs" -> {
                String logs = jobStore.readLogs(jobId);
                String query = Optional.ofNullable(ex.getRequestURI().getQuery()).orElse("");
                if (query.contains("format=json")) {
                    List<String> lines = logs.isEmpty() ? List.of() : List.of(logs.split("\\R"));
                    sendJson(ex, 200, Map.of("jobId", jobId, "status", job.status().name(), "lines", lines));
                } else {
                    sendBytes(ex, 200, "text/plain; charset=utf-8", logs.getBytes(StandardCharsets.UTF_8));
                }
            }
            case "report.json" -> {
                Path jsonFile = jobStore.jsonReportFile(jobId);
                if (!Files.isRegularFile(jsonFile)) {
                    sendJson(ex, 409, Map.of("error", "JSON report is not available yet (status: " + job.status() + ")."));
                    return;
                }
                sendBytes(ex, 200, "application/json; charset=utf-8", Files.readAllBytes(jsonFile));
            }
            case "report.html" -> {
                Path htmlFile = jobStore.htmlReportFile(jobId);
                if (!Files.isRegularFile(htmlFile)) {
                    sendJson(ex, 409, Map.of("error", "HTML report is not available yet (status: " + job.status() + ")."));
                    return;
                }
                ex.getResponseHeaders().set("Content-Security-Policy",
                        "default-src 'none'; style-src 'unsafe-inline' https://fonts.googleapis.com; font-src https://fonts.gstatic.com; script-src 'unsafe-inline'; img-src 'self' data:;");
                sendBytes(ex, 200, "text/html; charset=utf-8", Files.readAllBytes(htmlFile));
            }
            default -> sendJson(ex, 404, Map.of("error", "Unknown job resource."));
        }
    }

    private void handleCreateJob(HttpExchange ex) throws IOException {
        String contentType = Optional.ofNullable(ex.getRequestHeaders().getFirst("Content-Type")).orElse("");
        if (contentType.toLowerCase().startsWith("multipart/form-data")) {
            Path tmpDir = Files.createTempDirectory("bumptrace-upload-");
            try {
                var mp = multipartParser.parse(contentType, ex.getRequestBody(), tmpDir, MultipartParser.MAX_REQUEST_BYTES);
                List<String> errors = new ArrayList<>();
                List<String> warnings = new ArrayList<>();
                Map<String, Object> norm = new LinkedHashMap<>();
                validateCommonOptions(mp.fields(), errors, warnings, norm);

                var preZip = mp.files().get("preZip");
                var brkZip = mp.files().get("breakingZip");
                if (preZip == null) errors.add("Known-good Maven project ZIP (preZip) is required.");
                if (brkZip == null) errors.add("Breaking Maven project ZIP (breakingZip) is required.");
                if (preZip != null) {
                    try {
                        zipExtractor.preflightScanZip(preZip.tempFile(), "Known-good ZIP");
                    } catch (ZipSafetyExtractor.InvalidArchiveException e) {
                        errors.add(e.getMessage());
                    }
                }
                if (brkZip != null) {
                    try {
                        zipExtractor.preflightScanZip(brkZip.tempFile(), "Breaking ZIP");
                    } catch (ZipSafetyExtractor.InvalidArchiveException e) {
                        errors.add(e.getMessage());
                    }
                }
                if (!errors.isEmpty()) {
                    sendJson(ex, 400, Map.of("error", "Validation failed", "errors", errors));
                    return;
                }

                @SuppressWarnings("unchecked")
                List<String> goals = (List<String>) norm.get("goals");
                long timeout = (long) norm.get("timeoutSeconds");
                boolean useDocker = (boolean) norm.get("useDocker");
                boolean offline = (boolean) norm.get("offline");
                Path javaHome = jobManager.resolveJavaHome(mp.fields().get("javaHome"));

                JobRecord job = jobManager.submitZipJob(
                        preZip.tempFile(), brkZip.tempFile(),
                        preZip.filename(), brkZip.filename(),
                        mp.fields().get("projectName"),
                        goals, timeout, useDocker, offline, javaHome
                );
                sendJson(ex, 202, toJobView(job));
            } catch (IllegalArgumentException | IOException e) {
                String msg = LogSanitizer.redact(e.getMessage());
                sendJson(ex, 400, Map.of("error", msg, "errors", List.of(msg)));
            } finally {
                CounterfactualInvestigator.deleteQuietly(tmpDir);
            }
            return;
        }

        // JSON mode (GitHub repository)
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> json = MAPPER.readValue(readSmallBody(ex.getRequestBody(), 65_536), Map.class);
            Map<String, String> fields = stringifyMap(json);
            List<String> errors = new ArrayList<>();
            List<String> warnings = new ArrayList<>();
            Map<String, Object> norm = new LinkedHashMap<>();
            validateCommonOptions(fields, errors, warnings, norm);

            GitRepoFetcher.ValidatedGitRequest gitReq = null;
            try {
                gitReq = gitFetcher.validate(fields.get("repoUrl"), fields.get("preRef"), fields.get("breakingRef"));
            } catch (GitRepoFetcher.InvalidGitInputException e) {
                errors.add(e.getMessage());
            }
            if (!errors.isEmpty() || gitReq == null) {
                sendJson(ex, 400, Map.of("error", "Validation failed", "errors", errors));
                return;
            }

            @SuppressWarnings("unchecked")
            List<String> goals = (List<String>) norm.get("goals");
            long timeout = (long) norm.get("timeoutSeconds");
            boolean useDocker = (boolean) norm.get("useDocker");
            boolean offline = (boolean) norm.get("offline");
            Path javaHome = jobManager.resolveJavaHome(fields.get("javaHome"));

            JobRecord job = jobManager.submitGitJob(
                    gitReq, fields.get("projectName"),
                    goals, timeout, useDocker, offline, javaHome
            );
            sendJson(ex, 202, toJobView(job));
        } catch (IllegalArgumentException | IOException e) {
            String msg = LogSanitizer.redact(e.getMessage());
            sendJson(ex, 400, Map.of("error", msg, "errors", List.of(msg)));
        }
    }

    private void validateCommonOptions(Map<String, String> fields,
                                       List<String> errors,
                                       List<String> warnings,
                                       Map<String, Object> normalized) {
        try {
            List<String> goals = jobManager.validateAndNormalizeGoals(fields.get("goals"));
            normalized.put("goals", goals);
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
        }

        long timeout = 240;
        String tStr = fields.get("timeoutSeconds");
        if (tStr != null && !tStr.isBlank()) {
            try {
                timeout = jobManager.validateTimeout(Long.parseLong(tStr.trim()));
            } catch (Exception e) {
                errors.add("Timeout must be an integer between " + JobManager.MIN_TIMEOUT_SECONDS
                        + " and " + JobManager.MAX_TIMEOUT_SECONDS + " seconds.");
            }
        }
        normalized.put("timeoutSeconds", timeout);

        boolean useDocker = parseBoolean(fields.get("useDocker"));
        boolean offline = parseBoolean(fields.get("offline"));
        normalized.put("useDocker", useDocker);
        normalized.put("offline", offline);

        try {
            jobManager.resolveJavaHome(fields.get("javaHome"));
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
        }

        if (useDocker) {
            EnvironmentStatus env = BuildRunner.probeEnvironment();
            if (!env.dockerDaemonAccessible()) {
                warnings.add("Docker daemon is not accessible on this host (" + env.dockerNote()
                        + "). Submitting with --use-docker will return ENVIRONMENT_ERROR.");
            }
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        if (staticDir == null) {
            sendJson(ex, 404, Map.of("error", "Static docs directory not configured."));
            return;
        }
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method not allowed"));
            return;
        }
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod()) && !"HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "Method not allowed"));
            return;
        }
        String rawPath = ex.getRequestURI().getPath();
        if (rawPath == null || rawPath.isEmpty()) rawPath = "/";
        if (rawPath.startsWith("/")) rawPath = rawPath.substring(1);
        Path candidate = staticDir.resolve(rawPath).normalize();
        if (!candidate.startsWith(staticDir)) {
            sendJson(ex, 403, Map.of("error", "Forbidden"));
            return;
        }
        if (Files.isDirectory(candidate)) {
            candidate = candidate.resolve("index.html");
        }
        if (!Files.isRegularFile(candidate) || !candidate.toRealPath().startsWith(staticDir)) {
            sendJson(ex, 404, Map.of("error", "Not found"));
            return;
        }
        byte[] bytes = Files.readAllBytes(candidate);
        sendBytes(ex, 200, contentTypeFor(candidate), bytes);
    }

    private Map<String, Object> toJobView(JobRecord j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jobId", j.jobId());
        m.put("sourceMode", j.sourceMode());
        m.put("projectName", j.projectName());
        m.put("preRef", j.preRef());
        m.put("breakingRef", j.breakingRef());
        m.put("repoUrl", j.repoUrl());
        m.put("goals", j.goals());
        m.put("timeoutSeconds", j.timeoutSeconds());
        m.put("useDocker", j.useDocker());
        m.put("offline", j.offline());
        m.put("status", j.status().name());
        m.put("stageMessage", j.stageMessage());
        m.put("createdAt", j.createdAt());
        m.put("updatedAt", j.updatedAt());
        m.put("completedAt", j.completedAt());
        m.put("summaryVerdict", j.summaryVerdict());
        m.put("errorMessage", j.errorMessage() == null ? null : LogSanitizer.redact(j.errorMessage()));
        m.put("hasJsonReport", j.hasJsonReport());
        m.put("hasHtmlReport", j.hasHtmlReport());
        m.put("links", Map.of(
                "self", "/api/jobs/" + j.jobId(),
                "logs", "/api/jobs/" + j.jobId() + "/logs",
                "reportJson", "/api/jobs/" + j.jobId() + "/report.json",
                "reportHtml", "/api/jobs/" + j.jobId() + "/report.html"
        ));
        return m;
    }

    private boolean requireAuth(HttpExchange ex) throws IOException {
        String provided = ex.getRequestHeaders().getFirst(TOKEN_HEADER);
        if (provided == null || provided.isEmpty()) {
            sendJson(ex, 401, Map.of("error", "Unauthorized. Provide the local API token via the " + TOKEN_HEADER + " header."));
            return false;
        }
        byte[] providedBytes = provided.trim().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(apiTokenBytes, providedBytes)) {
            sendJson(ex, 401, Map.of("error", "Unauthorized. Invalid " + TOKEN_HEADER + " header."));
            return false;
        }
        return true;
    }

    /**
     * Validates the Origin header using exact URI parsing (scheme, host, port).
     * Rejects disallowed cross-origin requests to /api/* with HTTP 403 and handles OPTIONS preflight.
     * Returns true if request processing should continue.
     */
    private boolean checkOriginAndPreflight(HttpExchange ex) throws IOException {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null) {
            if (!isAllowedOrigin(origin)) {
                sendJson(ex, 403, Map.of("error", "Origin is not allowed by BumpTrace local policy."));
                return false;
            }
            applyCorsHeaders(ex, origin.trim());
        }
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            applySecurityHeaders(ex);
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return false;
        }
        return true;
    }

    boolean isAllowedOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(origin.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return false;
            }
            if (uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return false;
            }
            String path = uri.getRawPath();
            if (path != null && !path.isEmpty()) {
                return false;
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            String lowerHost = host.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            if ("http".equals(lowerScheme) && ("127.0.0.1".equals(lowerHost) || "localhost".equals(lowerHost))) {
                return port == port();
            }
            if ("https".equals(lowerScheme) && "prayaglohakare-stack.github.io".equals(lowerHost)) {
                return port == -1 || port == 443;
            }
            return false;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void applyCorsHeaders(HttpExchange ex, String allowedOrigin) {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", allowedOrigin);
        ex.getResponseHeaders().set("Vary", "Origin");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, " + TOKEN_HEADER);
    }

    private void applySecurityHeaders(HttpExchange ex) {
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("X-Frame-Options", "DENY");
        ex.getResponseHeaders().set("Referrer-Policy", "no-referrer");
    }

    private void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        sendBytes(ex, status, "application/json; charset=utf-8", bytes);
    }

    private void sendBytes(HttpExchange ex, int status, String contentType, byte[] bytes) throws IOException {
        applySecurityHeaders(ex);
        if (ex.getRequestURI().getPath().startsWith("/api/")) {
            ex.getResponseHeaders().set("Cache-Control", "no-store");
        }
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null && isAllowedOrigin(origin)) {
            applyCorsHeaders(ex, origin.trim());
        }
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static byte[] readSmallBody(InputStream in, int maxBytes) throws IOException {
        byte[] buf = in.readNBytes(maxBytes + 1);
        if (buf.length > maxBytes) {
            throw new IOException("Request payload too large.");
        }
        return buf;
    }

    private static Map<String, String> stringifyMap(Map<String, Object> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) return out;
        for (var e : raw.entrySet()) {
            if (e.getValue() != null) {
                out.put(e.getKey(), String.valueOf(e.getValue()));
            }
        }
        return out;
    }

    private static boolean parseBoolean(String value) {
        return value != null && ("true".equalsIgnoreCase(value) || "1".equals(value) || "on".equalsIgnoreCase(value));
    }

    private static String contentTypeFor(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (name.endsWith(".json")) return "application/json; charset=utf-8";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".txt")) return "text/plain; charset=utf-8";
        return "application/octet-stream";
    }

    @Override
    public void close() {
        server.stop(0);
        jobManager.close();
    }
}
