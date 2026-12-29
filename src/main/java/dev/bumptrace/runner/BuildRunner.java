package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Controlled Maven build execution interface.
 */
public interface BuildRunner {

    int MAX_CAPTURED_BYTES = 2 * 1024 * 1024; // 2 MiB cap to avoid OOM on runaway logs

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
            dockerNote = "Docker CLI present (" + dockerVersion.trim() + "), but daemon socket returned permission denied. Falling back to local temporary-copy Maven runner.";
        } else {
            dockerNote = "Docker CLI present, but daemon is not reachable. Falling back to local temporary-copy Maven runner.";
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

    /**
     * Strips ANSI CSI escape sequences BEFORE trimming whitespace/control chars.
     * Calling String.trim() first would remove leading ESC (0x1B <= 0x20) and leave orphan "[1m".
     */
    static String stripAnsi(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("\\u001B\\[[;?\\d]*[ -/]*[@-~]", "");
    }

    static ProcessResult executeWithTimeout(Process process, long timeoutSeconds) throws InterruptedException {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4096];
            try (InputStream in = process.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    int remaining = MAX_CAPTURED_BYTES - captured.size();
                    if (remaining > 0) {
                        captured.write(buf, 0, Math.min(n, remaining));
                    }
                }
            } catch (IOException ignored) {
                // Stream closed when process exits or is forcibly destroyed on timeout.
            }
        }, "bumptrace-process-drain");
        reader.setDaemon(true);
        reader.start();

        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
        reader.join(2000);
        String output = stripAnsi(captured.toString(StandardCharsets.UTF_8));
        return new ProcessResult(finished, finished ? process.exitValue() : -1, output);
    }

    record ProcessResult(boolean finished, int exitCode, String output) {}

    private static String readCommandFirstLine(List<String> cmd, int timeoutSec) {
        String out = stripAnsi(readCommandCombined(cmd, timeoutSec));
        int nl = out.indexOf('\n');
        return (nl >= 0 ? out.substring(0, nl) : out).trim();
    }

    static String readCommandCombined(List<String> cmd, int timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            ProcessResult res = executeWithTimeout(p, timeoutSec);
            return res.finished() ? res.output() : "";
        } catch (Exception e) {
            return "";
        }
    }
}
