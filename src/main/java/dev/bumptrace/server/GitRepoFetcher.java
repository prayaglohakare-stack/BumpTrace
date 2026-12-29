package dev.bumptrace.server;

import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.LogSanitizer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Hardened GitHub repository validator and shallow worktree fetcher.
 *
 * Security controls:
 *   - Allowlists strictly https://github.com/&lt;owner&gt;/&lt;repo&gt; (no other hosts, ports, creds, queries, fragments)
 *   - Resolves DNS records before cloning and rejects private/loopback/link-local/multicast IPs (SSRF guard)
 *   - Disables global/system gitconfig, hooks, symlinks, file protocol, and redirects during git execution
 *   - Enforces timeouts and terminates descendant processes via BuildRunner.executeWithTimeout
 */
public final class GitRepoFetcher {

    private static final Set<String> ALLOWED_HOSTS = Set.of("github.com");
    private static final Pattern SAFE_REF = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/\\-]{0,127}$");
    private static final Pattern GITHUB_REPO_PATH = Pattern.compile("^/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:\\.git)?/?$");
    private static final long DEFAULT_TIMEOUT_SECONDS = 120;
    private static final long MAX_CHECKOUT_BYTES = 200L * 1024 * 1024; // 200 MiB safety guard per worktree

    public record ValidatedGitRequest(String normalizedUrl, String preRef, String breakingRef) {}

    public static final class InvalidGitInputException extends IOException {
        public InvalidGitInputException(String message) {
            super(message);
        }
    }

    /**
     * Strictly validates repository URL and both refs. Only HTTPS URLs without credentials are accepted.
     */
    public ValidatedGitRequest validate(String rawUrl, String preRef, String breakingRef) throws InvalidGitInputException {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new InvalidGitInputException("Repository URL is required.");
        }
        String url = rawUrl.trim();
        if (url.startsWith("-")) {
            throw new InvalidGitInputException("Repository URL cannot start with '-'.");
        }
        if (containsControlChars(url)) {
            throw new InvalidGitInputException("Repository URL contains invalid control characters.");
        }

        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new InvalidGitInputException("Repository URL is malformed: " + e.getMessage());
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new InvalidGitInputException("Only https:// repository URLs are allowed.");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            throw new InvalidGitInputException("Embedded credentials in repository URL are not allowed.");
        }
        if (uri.getPort() != -1 && uri.getPort() != 443) {
            throw new InvalidGitInputException("Custom ports in repository URLs are not allowed.");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (!ALLOWED_HOSTS.contains(host)) {
            throw new InvalidGitInputException("Only github.com repositories are allowed in this local MVP.");
        }
        if (uri.getQuery() != null || uri.getFragment() != null) {
            throw new InvalidGitInputException("Repository URL must not contain query parameters or fragments.");
        }
        String path = uri.getPath();
        if (path == null || !GITHUB_REPO_PATH.matcher(path).matches()) {
            throw new InvalidGitInputException("Repository URL must match https://github.com/<owner>/<repo>.");
        }
        if (path.contains("..")) {
            throw new InvalidGitInputException("Repository URL path must not contain '..'.");
        }

        String validPre = validateRef(preRef, "Known-good ref");
        String validBrk = validateRef(breakingRef, "Breaking ref");
        if (validPre.equals(validBrk)) {
            throw new InvalidGitInputException("Known-good ref and breaking ref must be different.");
        }
        return new ValidatedGitRequest(uri.toString(), validPre, validBrk);
    }

    public String validateRef(String rawRef, String label) throws InvalidGitInputException {
        if (rawRef == null || rawRef.isBlank()) {
            throw new InvalidGitInputException(label + " is required.");
        }
        String ref = rawRef.trim();
        if (!SAFE_REF.matcher(ref).matches()) {
            throw new InvalidGitInputException(label + " contains unsupported characters or starts with '-'.");
        }
        if (ref.contains("..") || ref.contains("//") || ref.contains("@{") || ref.endsWith(".lock") || ref.endsWith("/")) {
            throw new InvalidGitInputException(label + " is not a valid safe Git ref.");
        }
        return ref;
    }

    public record ClonedPair(Path repoDir, Path preDir, Path breakingDir) {}

    /**
     * Clones a blobless bare-checkout repository into {@code workspaceDir} and adds two detached
     * worktrees for {@code preRef} and {@code breakingRef}. Both must contain {@code pom.xml}.
     */
    public ClonedPair fetchPair(ValidatedGitRequest req, Path workspaceDir, java.util.function.Consumer<String> log)
            throws IOException, InterruptedException {
        verifyPublicDnsResolution(URI.create(req.normalizedUrl()).getHost());

        Files.createDirectories(workspaceDir);
        Path repoDir = workspaceDir.resolve("repo");
        Path preDir = workspaceDir.resolve("pre");
        Path breakingDir = workspaceDir.resolve("breaking");
        Path safeEmptyHome = workspaceDir.resolve("empty-home");
        Files.createDirectories(safeEmptyHome);

        log.accept("Cloning repository metadata: " + req.normalizedUrl());
        runGit(workspaceDir, safeEmptyHome, List.of(
                "git",
                "-c", "core.hooksPath=/dev/null",
                "-c", "protocol.file.allow=never",
                "-c", "core.symlinks=false",
                "-c", "http.followRedirects=false",
                "clone", "--filter=blob:none", "--no-checkout", "--", req.normalizedUrl(), repoDir.toString()));

        log.accept("Fetching known-good ref: " + req.preRef());
        runGit(repoDir, safeEmptyHome, List.of(
                "git", "-c", "core.hooksPath=/dev/null", "-c", "http.followRedirects=false",
                "fetch", "--depth=1", "origin", req.preRef()));
        runGit(repoDir, safeEmptyHome, List.of(
                "git", "-c", "core.hooksPath=/dev/null", "-c", "core.symlinks=false",
                "worktree", "add", "--detach", preDir.toString(), "FETCH_HEAD"));
        enforceWorktreeSize(preDir, req.preRef());

        log.accept("Fetching suspected breaking ref: " + req.breakingRef());
        runGit(repoDir, safeEmptyHome, List.of(
                "git", "-c", "core.hooksPath=/dev/null", "-c", "http.followRedirects=false",
                "fetch", "--depth=1", "origin", req.breakingRef()));
        runGit(repoDir, safeEmptyHome, List.of(
                "git", "-c", "core.hooksPath=/dev/null", "-c", "core.symlinks=false",
                "worktree", "add", "--detach", breakingDir.toString(), "FETCH_HEAD"));
        enforceWorktreeSize(breakingDir, req.breakingRef());

        if (!Files.isRegularFile(preDir.resolve("pom.xml"))) {
            throw new InvalidGitInputException("Known-good ref '" + req.preRef() + "' does not contain a root pom.xml.");
        }
        if (!Files.isRegularFile(breakingDir.resolve("pom.xml"))) {
            throw new InvalidGitInputException("Breaking ref '" + req.breakingRef() + "' does not contain a root pom.xml.");
        }
        return new ClonedPair(repoDir, preDir, breakingDir);
    }

    private void verifyPublicDnsResolution(String host) throws InvalidGitInputException {
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs.length == 0) {
                throw new InvalidGitInputException("Could not resolve host: " + host);
            }
            for (InetAddress a : addrs) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                        || a.isSiteLocalAddress() || a.isMulticastAddress()) {
                    throw new InvalidGitInputException("Refused non-public resolved address for host: " + host);
                }
            }
        } catch (InvalidGitInputException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidGitInputException("DNS resolution failed for host '" + host + "'.");
        }
    }

    private void enforceWorktreeSize(Path dir, String ref) throws IOException {
        long total = 0;
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.toList()) {
                if (Files.isRegularFile(p) && !Files.isSymbolicLink(p)) {
                    total += Files.size(p);
                    if (total > MAX_CHECKOUT_BYTES) {
                        throw new InvalidGitInputException("Checkout for ref '" + ref + "' exceeds 200 MiB size limit.");
                    }
                }
            }
        }
    }

    private void runGit(Path cwd, Path emptyHome, List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        BuildRunner.applyMinimalEnvironment(pb, null);
        pb.environment().put("HOME", emptyHome.toAbsolutePath().toString());
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("GIT_ALLOW_PROTOCOL", "https");
        Process process = pb.start();
        BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(process, DEFAULT_TIMEOUT_SECONDS);
        if (!res.finished()) {
            throw new IOException("Git command timed out after " + DEFAULT_TIMEOUT_SECONDS + "s.");
        }
        if (res.exitCode() != 0) {
            throw new IOException("Git command failed (exit " + res.exitCode() + "): "
                    + LogSanitizer.redact(tail(res.output(), 10)));
        }
    }

    private static boolean containsControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static String tail(String text, int maxLines) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String[] lines = text.split("\\R");
        int start = Math.max(0, lines.length - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            sb.append(lines[i]).append(' ');
        }
        return sb.toString().trim();
    }
}
