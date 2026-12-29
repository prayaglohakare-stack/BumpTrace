package dev.bumptrace.server;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.DockerBuildRunner;
import dev.bumptrace.runner.LocalIsolatedBuildRunner;
import dev.bumptrace.runner.LogSanitizer;
import dev.bumptrace.server.JobRecord.JobStatus;
import dev.bumptrace.service.AnalysisPipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Manages asynchronous local BumpTrace analysis jobs while reusing the existing
 * {@link AnalysisPipeline}, {@link JsonReportWriter}, and {@link HtmlReportWriter} directly.
 */
public final class JobManager implements AutoCloseable {

    public static final Set<String> ALLOWED_GOALS = Set.of(
            "validate", "compile", "test-compile", "test", "package", "verify"
    );
    public static final long MIN_TIMEOUT_SECONDS = 30;
    public static final long MAX_TIMEOUT_SECONDS = 900;
    public static final int DEFAULT_MAX_EXPERIMENTS = 5;
    public static final int DEFAULT_MAX_BYTECODE_DIFFS = 5;
    public static final int DEFAULT_REPEAT_CONFIRMATIONS = 2;

    private final JobStore store;
    private final ZipSafetyExtractor zipExtractor;
    private final GitRepoFetcher gitFetcher;
    private final Path defaultJavaHome;
    private final String dockerImage;
    private final ExecutorService executor;

    public JobManager(JobStore store, Path defaultJavaHome) {
        this(store, new ZipSafetyExtractor(), new GitRepoFetcher(), defaultJavaHome, "maven:3.9.12-eclipse-temurin-21");
    }

    public JobManager(JobStore store,
                      ZipSafetyExtractor zipExtractor,
                      GitRepoFetcher gitFetcher,
                      Path defaultJavaHome,
                      String dockerImage) {
        this.store = store;
        this.zipExtractor = zipExtractor;
        this.gitFetcher = gitFetcher;
        this.defaultJavaHome = defaultJavaHome;
        this.dockerImage = dockerImage;
        // Single-worker queue keeps local CPU/disk predictable and avoids concurrent Maven repo contention.
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "bumptrace-job-worker");
            t.setDaemon(true);
            return t;
        });
    }

    public JobStore store() {
        return store;
    }

    public List<String> validateAndNormalizeGoals(String goalsCsv) {
        if (goalsCsv == null || goalsCsv.isBlank()) {
            return List.of("verify");
        }
        List<String> parsed = java.util.Arrays.stream(goalsCsv.split("[,\\s]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (parsed.isEmpty()) {
            return List.of("verify");
        }
        for (String g : parsed) {
            if (!ALLOWED_GOALS.contains(g)) {
                throw new IllegalArgumentException("Unsupported Maven goal '" + g + "'. Allowed: "
                        + String.join(", ", ALLOWED_GOALS.stream().sorted().toList()));
            }
        }
        return parsed;
    }

    public long validateTimeout(long timeoutSeconds) {
        if (timeoutSeconds < MIN_TIMEOUT_SECONDS || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("Timeout must be between " + MIN_TIMEOUT_SECONDS
                    + " and " + MAX_TIMEOUT_SECONDS + " seconds.");
        }
        return timeoutSeconds;
    }

    public Path resolveJavaHome(String requested) {
        if (requested == null || requested.isBlank()) {
            return defaultJavaHome;
        }
        Path p = Path.of(requested.trim()).normalize();
        if (!Files.isDirectory(p) || !Files.isExecutable(p.resolve("bin/java"))) {
            throw new IllegalArgumentException("Invalid JAVA_HOME: directory does not contain executable bin/java.");
        }
        return p;
    }

    public JobRecord submitGitJob(GitRepoFetcher.ValidatedGitRequest gitReq,
                                  String projectName,
                                  List<String> goals,
                                  long timeoutSeconds,
                                  boolean useDocker,
                                  boolean offline,
                                  Path javaHome) throws IOException {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String displayProject = (projectName == null || projectName.isBlank())
                ? deriveProjectNameFromUrl(gitReq.normalizedUrl())
                : projectName.trim();

        JobRecord record = new JobRecord(
                id, "github", displayProject,
                gitReq.preRef(), gitReq.breakingRef(), gitReq.normalizedUrl(),
                goals, timeoutSeconds, useDocker, offline,
                javaHome.toAbsolutePath().toString(),
                JobStatus.QUEUED, "Queued for repository fetch and analysis.",
                now, now, null, null, null, false, false
        );
        store.save(record);
        store.appendLog(id, "Job queued (mode=github, repo=" + gitReq.normalizedUrl()
                + ", pre=" + gitReq.preRef() + ", breaking=" + gitReq.breakingRef()
                + ", goals=" + String.join(",", goals) + ").");

        executor.submit(() -> executeGitJob(record, gitReq, javaHome));
        return record;
    }

    public JobRecord submitZipJob(Path preZip,
                                  Path breakingZip,
                                  String preLabel,
                                  String breakingLabel,
                                  String projectName,
                                  List<String> goals,
                                  long timeoutSeconds,
                                  boolean useDocker,
                                  boolean offline,
                                  Path javaHome) throws IOException {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        Path uploadsDir = store.jobDir(id).resolve("uploads");
        Files.createDirectories(uploadsDir);
        Path savedPreZip = uploadsDir.resolve("pre.zip");
        Path savedBrkZip = uploadsDir.resolve("breaking.zip");
        Files.copy(preZip, savedPreZip, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(breakingZip, savedBrkZip, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        String displayProject = (projectName == null || projectName.isBlank())
                ? "uploaded-maven-project"
                : projectName.trim();
        JobRecord record = new JobRecord(
                id, "zip", displayProject,
                (preLabel == null || preLabel.isBlank()) ? "pre.zip" : preLabel.trim(),
                (breakingLabel == null || breakingLabel.isBlank()) ? "breaking.zip" : breakingLabel.trim(),
                null,
                goals, timeoutSeconds, useDocker, offline,
                javaHome.toAbsolutePath().toString(),
                JobStatus.QUEUED, "Queued for archive extraction and analysis.",
                now, now, null, null, null, false, false
        );
        store.save(record);
        store.appendLog(id, "Job queued (mode=zip, project=" + displayProject
                + ", goals=" + String.join(",", goals) + ").");

        executor.submit(() -> executeZipJob(record, savedPreZip, savedBrkZip, uploadsDir, javaHome));
        return record;
    }

    private void executeGitJob(JobRecord initial, GitRepoFetcher.ValidatedGitRequest gitReq, Path javaHome) {
        String id = initial.jobId();
        Path workDir = null;
        try {
            initial = update(initial, JobStatus.PREPARING_WORKSPACES, "Cloning repository and creating detached worktrees.");
            workDir = Files.createTempDirectory("bumptrace-job-git-");
            GitRepoFetcher.ClonedPair pair = gitFetcher.fetchPair(gitReq, workDir, msg -> store.appendLog(id, msg));
            runPipelineAndPersist(initial, pair.preDir(), pair.breakingDir(), javaHome);
        } catch (Exception e) {
            failJob(initial, e);
        } finally {
            CounterfactualInvestigator.deleteQuietly(workDir);
        }
    }

    private void executeZipJob(JobRecord initial, Path preZip, Path breakingZip, Path uploadsDir, Path javaHome) {
        String id = initial.jobId();
        Path extractDir = null;
        try {
            initial = update(initial, JobStatus.PREPARING_WORKSPACES, "Validating and safely extracting uploaded ZIP archives.");
            extractDir = Files.createTempDirectory("bumptrace-job-zip-");
            var preRes = zipExtractor.extractAndLocateProject(preZip, extractDir.resolve("pre"), "Known-good ZIP");
            store.appendLog(id, "Extracted known-good ZIP (" + preRes.entryCount() + " entries, " + preRes.totalBytes() + " bytes).");
            var brkRes = zipExtractor.extractAndLocateProject(breakingZip, extractDir.resolve("breaking"), "Breaking ZIP");
            store.appendLog(id, "Extracted breaking ZIP (" + brkRes.entryCount() + " entries, " + brkRes.totalBytes() + " bytes).");

            runPipelineAndPersist(initial, preRes.projectRoot(), brkRes.projectRoot(), javaHome);
        } catch (Exception e) {
            failJob(initial, e);
        } finally {
            CounterfactualInvestigator.deleteQuietly(extractDir);
            CounterfactualInvestigator.deleteQuietly(uploadsDir);
        }
    }

    private void runPipelineAndPersist(JobRecord record, Path preDir, Path breakingDir, Path javaHome)
            throws IOException, InterruptedException {
        String id = record.jobId();
        record = update(record, JobStatus.RUNNING_ANALYSIS,
                "Running BumpTrace AnalysisPipeline (tree diff, OW2 ASM, build reproduction, experiments).");
        store.appendLog(id, "Starting AnalysisPipeline with goals=" + String.join(",", record.goals())
                + ", timeout=" + record.timeoutSeconds() + "s, useDocker=" + record.useDocker()
                + ", offline=" + record.offline());

        Path m2 = Path.of(System.getProperty("user.home"), ".m2", "repository");
        MavenTreeResolver resolver = new MavenTreeResolver(m2, "mvn", javaHome, record.offline(), record.timeoutSeconds());
        BuildRunner runner = record.useDocker()
                ? new DockerBuildRunner(dockerImage, record.timeoutSeconds(), record.offline())
                : new LocalIsolatedBuildRunner("mvn", javaHome, record.timeoutSeconds(), record.offline());

        AnalysisPipeline pipeline = createPipeline(resolver, runner, msg -> store.appendLog(id, msg));

        DiagnosticReport report = pipeline.run(
                id,
                record.projectName(),
                record.preRef(),
                record.breakingRef(),
                preDir,
                breakingDir,
                record.goals(),
                DEFAULT_MAX_BYTECODE_DIFFS
        );

        Path jsonOut = store.jsonReportFile(id);
        Path htmlOut = store.htmlReportFile(id);
        new JsonReportWriter().write(report, jsonOut);
        new HtmlReportWriter().write(report, htmlOut);

        boolean envError = report.preBuild().status() == BuildOutcome.Status.ENVIRONMENT_ERROR
                || report.breakingBuild().status() == BuildOutcome.Status.ENVIRONMENT_ERROR;
        JobStatus finalStatus = envError ? JobStatus.ENVIRONMENT_ERROR : JobStatus.SUCCEEDED;
        String finalMsg = envError
                ? "Completed with environment error — inspect report for details."
                : "Analysis complete — JSON and HTML reports ready.";

        store.appendLog(id, "Pipeline finished with status=" + finalStatus + " | verdict=" + report.summaryVerdict());
        String now = Instant.now().toString();
        store.save(new JobRecord(
                record.jobId(), record.sourceMode(), record.projectName(),
                record.preRef(), record.breakingRef(), record.repoUrl(),
                record.goals(), record.timeoutSeconds(), record.useDocker(),
                record.offline(), record.javaHome(),
                finalStatus, finalMsg,
                record.createdAt(), now, now,
                report.summaryVerdict(), null,
                Files.isRegularFile(jsonOut),
                Files.isRegularFile(htmlOut)
        ));
    }

    public AnalysisPipeline createPipeline(MavenTreeResolver resolver,
                                           BuildRunner runner,
                                           java.util.function.Consumer<String> logListener) {
        return createPipeline(resolver, runner, logListener, DEFAULT_REPEAT_CONFIRMATIONS);
    }

    public AnalysisPipeline createPipeline(MavenTreeResolver resolver,
                                           BuildRunner runner,
                                           java.util.function.Consumer<String> logListener,
                                           int repeatConfirmations) {
        return new AnalysisPipeline(
                resolver, new DependencyDiffer(), new BytecodeApiDiffer(), runner,
                DEFAULT_MAX_EXPERIMENTS, logListener, repeatConfirmations);
    }

    private JobRecord update(JobRecord prev, JobStatus status, String message) throws IOException {
        store.appendLog(prev.jobId(), "[" + status + "] " + message);
        JobRecord next = new JobRecord(
                prev.jobId(), prev.sourceMode(), prev.projectName(),
                prev.preRef(), prev.breakingRef(), prev.repoUrl(),
                prev.goals(), prev.timeoutSeconds(), prev.useDocker(),
                prev.offline(), prev.javaHome(),
                status, message,
                prev.createdAt(), Instant.now().toString(), null,
                prev.summaryVerdict(), null,
                prev.hasJsonReport(), prev.hasHtmlReport()
        );
        store.save(next);
        return next;
    }

    private void failJob(JobRecord prev, Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        String rawErr = (e.getMessage() == null || e.getMessage().isBlank())
                ? e.getClass().getSimpleName()
                : e.getMessage();
        String errMsg = LogSanitizer.redact(rawErr);
        store.appendLog(prev.jobId(), "[FAILED] " + errMsg);
        try {
            String now = Instant.now().toString();
            store.save(new JobRecord(
                    prev.jobId(), prev.sourceMode(), prev.projectName(),
                    prev.preRef(), prev.breakingRef(), prev.repoUrl(),
                    prev.goals(), prev.timeoutSeconds(), prev.useDocker(),
                    prev.offline(), prev.javaHome(),
                    JobStatus.FAILED, "Analysis failed — see error message and logs.",
                    prev.createdAt(), now, now,
                    null, errMsg,
                    Files.isRegularFile(store.jsonReportFile(prev.jobId())),
                    Files.isRegularFile(store.htmlReportFile(prev.jobId()))
            ));
        } catch (IOException ignored) {
            // Best-effort failure record write
        }
    }

    public static String deriveProjectNameFromUrl(String url) {
        try {
            String path = java.net.URI.create(url).getPath();
            if (path == null) {
                return "maven-project";
            }
            String cleaned = path.replaceAll("^/+|/+$", "").replaceAll("\\.git$", "");
            return cleaned.isBlank() ? "maven-project" : cleaned;
        } catch (Exception e) {
            return "maven-project";
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
