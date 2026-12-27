package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;

import java.nio.file.Path;
import java.util.List;

/**
 * Controlled Maven build execution interface.
 */
public interface BuildRunner {

    BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals);

    String isolationMode();

    static EnvironmentStatus probeEnvironment() {
        String javaVersion = System.getProperty("java.version", "unknown");
        String javaHomeEnv = System.getenv("JAVA_HOME");
        String javaHome = (javaHomeEnv != null && !javaHomeEnv.isBlank())
                ? javaHomeEnv : System.getProperty("java.home", "unknown");
        String mavenVersion = readCommandFirstLine(List.of("mvn", "-version"), 10);
        if (mavenVersion.isBlank()) {
            mavenVersion = "unavailable";
        }
        String dockerVersion = readCommandFirstLine(List.of("docker", "--version"), 5);
        boolean dockerCli = !dockerVersion.isBlank();
        String dockerInfo = readCommandCombined(List.of("docker", "info"), 8);
        boolean dockerAccessible = dockerCli && dockerInfo.contains("Server Version:");
        String dockerNote;
        if (!dockerCli) {
            dockerNote = "Docker CLI not installed on this host.";
        } else if (dockerAccessible) {
            dockerNote = "Docker daemon accessible and available for containerized runs.";
        } else if (dockerInfo.toLowerCase().contains("permission denied")) {
            dockerNote = "Docker CLI present (" + dockerVersion.trim() + "), but daemon socket returned permission denied. Falling back to isolated temp-copy Maven runner.";
        } else {
            dockerNote = "Docker CLI present, but daemon is not reachable. Falling back to isolated temp-copy Maven runner.";
        }
        String osInfo = System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " (" + System.getProperty("os.arch") + ")";
        String activeMode = dockerAccessible ? "DOCKER_OR_LOCAL_ISOLATED" : "LOCAL_ISOLATED_TEMP_COPY";
        return new EnvironmentStatus(
                javaVersion, javaHome, mavenVersion,
                dockerCli, dockerAccessible, dockerNote,
                activeMode, osInfo
        );
    }

    private static String readCommandFirstLine(List<String> cmd, int timeoutSec) {
        String out = readCommandCombined(cmd, timeoutSec);
        int nl = out.indexOf('\n');
        String first = (nl >= 0 ? out.substring(0, nl) : out).trim();
        return first.replaceAll("\\u001B\\[[;\\d]*[A-Za-z]", "").trim();
    }

    static String readCommandCombined(List<String> cmd, int timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] bytes = p.getInputStream().readAllBytes();
            boolean ok = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
            if (!ok) {
                p.destroyForcibly();
                return "";
            }
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
