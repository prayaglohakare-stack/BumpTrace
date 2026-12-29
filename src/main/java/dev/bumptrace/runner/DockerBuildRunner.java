package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Containerized Maven build runner adapter.
 * Probes Docker daemon access explicitly; when Docker is unavailable or permission is denied,
 * returns an honest ENVIRONMENT_ERROR instead of silently misrepresenting isolation.
 *
 * NOTE: Docker execution remains UNVERIFIED until tested against a live functioning daemon.
 */
public final class DockerBuildRunner implements BuildRunner {

    private final String dockerImage;
    private final FailureClassifier classifier = new FailureClassifier();
    private final long timeoutSeconds;
    private final boolean offline;

    public DockerBuildRunner(String dockerImage, long timeoutSeconds) {
        this(dockerImage, timeoutSeconds, false);
    }

    public DockerBuildRunner(String dockerImage, long timeoutSeconds, boolean offline) {
        this.dockerImage = (dockerImage == null || dockerImage.isBlank())
                ? "maven:3.9.12-eclipse-temurin-21"
                : dockerImage;
        this.timeoutSeconds = timeoutSeconds;
        this.offline = offline;
    }

    @Override
    public String isolationMode() {
        return "DOCKER_CONTAINER(" + dockerImage + ")";
    }

    /**
     * Constructs the hardened Docker CLI command for deterministic testing and execution.
     */
    public List<String> buildDockerCommand(Path projectDir, List<String> mavenGoals, String containerName) {
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("run");
        cmd.add("--rm");
        cmd.add("--name");
        cmd.add(containerName);
        cmd.add("--cap-drop=ALL");
        cmd.add("--security-opt=no-new-privileges");
        if (offline) {
            cmd.add("--network=none");
        }
        cmd.add("-v");
        cmd.add(projectDir.toAbsolutePath().normalize() + ":/workspace");
        // Mount only ~/.m2/repository (NOT settings.xml / settings-security.xml with host credentials!)
        cmd.add("-v");
        cmd.add(System.getProperty("user.home") + "/.m2/repository:/root/.m2/repository");
        cmd.add("-w");
        cmd.add("/workspace");
        cmd.add(dockerImage);
        cmd.add("mvn");
        cmd.add("-B");
        cmd.add("-ntp");
        if (offline) {
            cmd.add("-o");
        }
        cmd.addAll(mavenGoals);
        return cmd;
    }

    @Override
    public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals) {
        return runBuild(label, projectDir, mavenGoals, null);
    }

    @Override
    public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals, Consumer<String> logListener) {
        long start = System.currentTimeMillis();
        String probe = BuildRunner.readCommandCombined(List.of("docker", "info"), 8);
        if (!probe.contains("Server Version:")) {
            String reason = probe.isBlank()
                    ? "Docker daemon unreachable or CLI unavailable."
                    : probe.lines().findFirst().orElse("Docker unavailable.");
            if (logListener != null) {
                logListener.accept("[" + label + "] Docker unavailable: " + LogSanitizer.redact(reason));
            }
            return new BuildOutcome(
                    label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                    -1, System.currentTimeMillis() - start,
                    "docker run --rm " + dockerImage + " mvn -B " + String.join(" ", mavenGoals),
                    isolationMode(), "container:" + dockerImage,
                    List.of("DOCKER_UNAVAILABLE: " + reason),
                    probe.trim(),
                    "Container isolation was requested, but Docker daemon is not accessible on this host."
            );
        }

        String containerName = "bumptrace-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        List<String> cmd = buildDockerCommand(projectDir, mavenGoals, containerName);

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            BuildRunner.applyMinimalEnvironment(pb, null);
            Process process = pb.start();
            BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(process, timeoutSeconds,
                    logListener != null ? line -> logListener.accept("[" + label + "] " + line) : null);
            long elapsed = System.currentTimeMillis() - start;
            if (!res.finished()) {
                // Best-effort removal so timed-out container does not keep running after client kill.
                BuildRunner.readCommandCombined(List.of("docker", "rm", "-f", containerName), 10);
                var c = classifier.classify(-1, true, res.output());
                return new BuildOutcome(label, c.status(), c.category(), -1, elapsed,
                        String.join(" ", cmd), isolationMode(), "container:" + dockerImage,
                        c.signatures(), c.excerpt(), "Docker build timed out.");
            }
            var c = classifier.classify(res.exitCode(), false, res.output());
            return new BuildOutcome(label, c.status(), c.category(), res.exitCode(), elapsed,
                    String.join(" ", cmd), isolationMode(), "container:" + dockerImage,
                    c.signatures(), c.excerpt(),
                    res.exitCode() == 0 ? "Docker build succeeded." : "Docker build exited with code " + res.exitCode() + ".");
        } catch (Exception e) {
            BuildRunner.readCommandCombined(List.of("docker", "rm", "-f", containerName), 10);
            String safeErr = LogSanitizer.redact(e.getMessage());
            return new BuildOutcome(label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                    -1, System.currentTimeMillis() - start,
                    String.join(" ", cmd), isolationMode(), "container:" + dockerImage,
                    List.of(e.getClass().getSimpleName() + ": " + safeErr),
                    "", "Failed to execute Docker command.");
        }
    }
}
