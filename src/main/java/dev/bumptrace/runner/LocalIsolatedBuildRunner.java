package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Runs Maven in a clean copied workspace directory with explicit JAVA_HOME, batch flags,
 * deadlock-free async output draining, timeout enforcement, and structured log classification.
 */
public final class LocalIsolatedBuildRunner implements BuildRunner {

    private final FailureClassifier classifier = new FailureClassifier();
    private final String mavenExecutable;
    private final Path javaHome;
    private final long timeoutSeconds;
    private final boolean offline;
    private final Path localRepoPath;

    public LocalIsolatedBuildRunner(String mavenExecutable, Path javaHome, long timeoutSeconds, boolean offline) {
        this(mavenExecutable, javaHome, timeoutSeconds, offline, null);
    }

    public LocalIsolatedBuildRunner(String mavenExecutable,
                                    Path javaHome,
                                    long timeoutSeconds,
                                    boolean offline,
                                    Path localRepoPath) {
        this.mavenExecutable = BuildRunner.resolveMavenExecutable(mavenExecutable);
        this.javaHome = javaHome;
        this.timeoutSeconds = timeoutSeconds;
        this.offline = offline;
        this.localRepoPath = localRepoPath != null ? localRepoPath.toAbsolutePath().normalize() : null;
    }

    public Path localRepoPath() {
        return localRepoPath;
    }

    public static LocalIsolatedBuildRunner defaults() {
        String jh = System.getenv("JAVA_HOME");
        Path javaHomePath = (jh != null && !jh.isBlank()) ? Path.of(jh) : Path.of(System.getProperty("java.home"));
        return new LocalIsolatedBuildRunner("mvn", javaHomePath, 240, false);
    }

    @Override
    public String isolationMode() {
        return "LOCAL_ISOLATED_TEMP_COPY";
    }

    @Override
    public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals) {
        return runBuild(label, projectDir, mavenGoals, null);
    }

    @Override
    public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals, Consumer<String> logListener) {
        List<String> cmd = buildMavenCommand(projectDir, mavenGoals);

        String cmdDisplay = String.join(" ", cmd);
        String javaVer = javaHome != null ? javaHome.getFileName().toString() : System.getProperty("java.version");
        long start = System.currentTimeMillis();

        if (logListener != null) {
            logListener.accept("[" + label + "] $ " + cmdDisplay + " (JDK " + javaVer + ")");
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(projectDir.toFile());
            pb.redirectErrorStream(true);
            BuildRunner.applyMinimalEnvironment(pb, javaHome);

            Process process = pb.start();
            BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(process, timeoutSeconds,
                    logListener != null ? line -> {
                        if (isUsefulMavenLine(line)) {
                            logListener.accept("[" + label + "] " + line);
                        }
                    } : null);
            long elapsed = System.currentTimeMillis() - start;

            if (!res.finished()) {
                if (logListener != null) {
                    logListener.accept("[" + label + "] TIMEOUT after " + timeoutSeconds + "s.");
                }
                FailureClassifier.Classification c = classifier.classify(-1, true, res.output());
                return new BuildOutcome(
                        label, c.status(), c.category(), -1, elapsed,
                        cmdDisplay, isolationMode(), javaVer,
                        c.signatures(), c.excerpt(),
                        "Build exceeded timeout of " + timeoutSeconds + "s."
                );
            }

            if (logListener != null) {
                logListener.accept("[" + label + "] Finished (exit " + res.exitCode() + ", " + elapsed + " ms).");
            }
            FailureClassifier.Classification c = classifier.classify(res.exitCode(), false, res.output());
            return new BuildOutcome(
                    label, c.status(), c.category(), res.exitCode(), elapsed,
                    cmdDisplay, isolationMode(), javaVer,
                    c.signatures(), c.excerpt(),
                    res.exitCode() == 0 ? "Build succeeded cleanly." : "Build exited with code " + res.exitCode() + "."
            );
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            long elapsed = System.currentTimeMillis() - start;
            if (logListener != null) {
                logListener.accept("[" + label + "] Launch error: " + LogSanitizer.redact(e.getMessage()));
            }
            return new BuildOutcome(
                    label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                    -1, elapsed, cmdDisplay, isolationMode(), javaVer,
                    List.of(e.getClass().getSimpleName() + ": " + LogSanitizer.redact(e.getMessage())),
                    "", "Failed to launch Maven process: " + LogSanitizer.redact(e.getMessage())
            );
        }
    }

    public List<String> buildMavenCommand(Path projectDir, List<String> mavenGoals) {
        List<String> cmd = new ArrayList<>();
        cmd.add(mavenExecutable);
        cmd.add("-B");
        cmd.add("-ntp");
        if (offline) {
            cmd.add("-o");
        }
        if (localRepoPath != null) {
            cmd.add("-Dmaven.repo.local=" + localRepoPath);
        }
        cmd.addAll(mavenGoals);
        return cmd;
    }

    private static boolean isUsefulMavenLine(String line) {
        return line.startsWith("[ERROR]")
                || line.startsWith("[WARNING]")
                || line.startsWith("[INFO] ---")
                || line.startsWith("[INFO] Building ")
                || line.startsWith("[INFO] Tests run:")
                || line.startsWith("[INFO] BUILD ")
                || line.startsWith("[INFO] Total time:")
                || line.contains("Found Banned Dependency:")
                || line.contains("Rule ")
                || line.contains("<<< FAILURE!")
                || line.contains("<<< ERROR!");
    }
}
