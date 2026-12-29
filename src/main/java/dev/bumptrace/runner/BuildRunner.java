package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Controlled Maven build execution interface.
 */
public interface BuildRunner {

    int MAX_CAPTURED_BYTES = 2 * 1024 * 1024; // 2 MiB cap to avoid OOM on runaway logs
    Set<String> ALLOWED_ENV_VARS = Set.of(
            "PATH", "HOME", "USER", "LOGNAME", "TMPDIR", "TEMP", "TMP",
            "LANG", "LC_ALL", "LC_CTYPE", "JAVA_HOME", "M2_HOME", "MAVEN_HOME"
    );

    BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals);

    /**
     * Optional streaming overload emitting ANSI-stripped, secret-redacted log lines while executing.
     */
    default BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals, Consumer<String> logListener) {
        return runBuild(label, projectDir, mavenGoals);
    }

    String isolationMode();

    /**
     * Restricts subprocess environment variables to an explicit minimal allowlist so host secrets
     * (API keys, GitHub tokens, BUMPTRACE_API_TOKEN, AWS credentials, etc.) are not passed to untrusted Maven plugins.
     */
    static void applyMinimalEnvironment(ProcessBuilder pb, Path javaHome) {
        Map<String, String> env = pb.environment();
        Map<String, String> filtered = new LinkedHashMap<>();
        for (String key : ALLOWED_ENV_VARS) {
            String val = env.get(key);
            if (val != null) {
                filtered.put(key, val);
            }
        }
        env.clear();
        env.putAll(filtered);
        if (javaHome != null && Files.isDirectory(javaHome)) {
            env.put("JAVA_HOME", javaHome.toAbsolutePath().toString());
            String currentPath = env.getOrDefault("PATH", "/usr/bin:/bin");
            env.put("PATH", javaHome.resolve("bin") + ":" + currentPath);
        }
    }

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
        return executeWithTimeout(process, timeoutSeconds, null);
    }

    static ProcessResult executeWithTimeout(Process process, long timeoutSeconds, Consumer<String> lineListener) throws InterruptedException {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4096];
            StringBuilder lineBuf = new StringBuilder();
            try (InputStream in = process.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    int remaining = MAX_CAPTURED_BYTES - captured.size();
                    if (remaining > 0) {
                        captured.write(buf, 0, Math.min(n, remaining));
                    }
                    if (lineListener != null) {
                        String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                        lineBuf.append(chunk);
                        int nl;
                        while ((nl = lineBuf.indexOf("\n")) >= 0) {
                            String rawLine = lineBuf.substring(0, nl).replace("\r", "");
                            lineBuf.delete(0, nl + 1);
                            String clean = LogSanitizer.redact(stripAnsi(rawLine));
                            if (!clean.isEmpty()) {
                                try {
                                    lineListener.accept(clean);
                                } catch (Exception ignored) {
                                    // Never abort stream draining if a log consumer fails
                                }
                            }
                        }
                        if (lineBuf.length() > 16_384) {
                            lineBuf.setLength(0);
                        }
                    }
                }
                if (lineListener != null && lineBuf.length() > 0) {
                    String clean = LogSanitizer.redact(stripAnsi(lineBuf.toString().replace("\r", "")));
                    if (!clean.isEmpty()) {
                        try {
                            lineListener.accept(clean);
                        } catch (Exception ignored) {}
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
            try {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (Exception ignored) {}
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
        reader.join(2000);
        String output = LogSanitizer.redact(stripAnsi(captured.toString(StandardCharsets.UTF_8)));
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
