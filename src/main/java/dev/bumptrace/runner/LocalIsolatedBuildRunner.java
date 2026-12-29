package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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

    public LocalIsolatedBuildRunner(String mavenExecutable, Path javaHome, long timeoutSeconds, boolean offline) {
        this.mavenExecutable = (mavenExecutable == null || mavenExecutable.isBlank()) ? "mvn" : mavenExecutable;
        this.javaHome = javaHome;
        this.timeoutSeconds = timeoutSeconds;
        this.offline = offline;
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
        List<String> cmd = new ArrayList<>();
        cmd.add(mavenExecutable);
        cmd.add("-B");
        cmd.add("-ntp");
        if (offline) {
            cmd.add("-o");
        }
        cmd.addAll(mavenGoals);

        String cmdDisplay = String.join(" ", cmd);
        String javaVer = javaHome != null ? javaHome.getFileName().toString() : System.getProperty("java.version");
        long start = System.currentTimeMillis();

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(projectDir.toFile());
            pb.redirectErrorStream(true);
            if (javaHome != null && Files.isDirectory(javaHome)) {
                pb.environment().put("JAVA_HOME", javaHome.toAbsolutePath().toString());
                String currentPath = pb.environment().getOrDefault("PATH", "");
                pb.environment().put("PATH", javaHome.resolve("bin") + ":" + currentPath);
            }

            Process process = pb.start();
            BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(process, timeoutSeconds);
            long elapsed = System.currentTimeMillis() - start;

            if (!res.finished()) {
                FailureClassifier.Classification c = classifier.classify(-1, true, res.output());
                return new BuildOutcome(
                        label, c.status(), c.category(), -1, elapsed,
                        cmdDisplay, isolationMode(), javaVer,
                        c.signatures(), c.excerpt(),
                        "Build exceeded timeout of " + timeoutSeconds + "s."
                );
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
            return new BuildOutcome(
                    label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                    -1, elapsed, cmdDisplay, isolationMode(), javaVer,
                    List.of(e.getClass().getSimpleName() + ": " + e.getMessage()),
                    "", "Failed to launch Maven process: " + e.getMessage()
            );
        }
    }
}
