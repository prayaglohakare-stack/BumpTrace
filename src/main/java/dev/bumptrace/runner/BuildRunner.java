package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Controlled Maven build execution interface.
 */
public interface BuildRunner {

    int MAX_CAPTURED_BYTES = 2 * 1024 * 1024; // 2 MiB total cap (head + ring tail)
    int MAX_HEAD_BYTES = 512 * 1024;          // 512 KiB initial excerpt
    int MAX_TAIL_BYTES = MAX_CAPTURED_BYTES - MAX_HEAD_BYTES; // 1.5 MiB ring buffer for terminal errors
    Set<String> ALLOWED_ENV_VARS = Set.of(
            "PATH", "HOME", "USER", "LOGNAME", "TMPDIR", "TEMP", "TMP",
            "LANG", "LC_ALL", "LC_CTYPE", "JAVA_HOME", "M2_HOME", "MAVEN_HOME",
            "SYSTEMROOT", "WINDIR", "COMSPEC", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA"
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
            String currentPath = env.getOrDefault("PATH", isWindows() ? "" : "/usr/bin:/bin");
            String sep = File.pathSeparator;
            env.put("PATH", currentPath.isEmpty()
                    ? javaHome.resolve("bin").toString()
                    : javaHome.resolve("bin") + sep + currentPath);
        }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * Resolves a Maven executable portably without invoking a shell.
     * Prefers explicit valid paths, otherwise probes MAVEN_HOME/M2_HOME and PATH (mvn.cmd / mvn.bat on Windows).
     */
    static String resolveMavenExecutable(String configured) {
        if (configured != null && !configured.isBlank() && !"mvn".equals(configured.trim())) {
            return configured.trim();
        }
        boolean win = isWindows();
        List<String> candidates = win ? List.of("mvn.cmd", "mvn.bat", "mvn") : List.of("mvn");
        for (String envVar : List.of("MAVEN_HOME", "M2_HOME")) {
            String home = System.getenv(envVar);
            if (home != null && !home.isBlank()) {
                for (String c : candidates) {
                    Path p = Path.of(home, "bin", c);
                    if (Files.isRegularFile(p) && (win || Files.isExecutable(p))) {
                        return p.toAbsolutePath().toString();
                    }
                }
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String dir : pathEnv.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (dir.isBlank()) continue;
                for (String c : candidates) {
                    Path p = Path.of(dir, c);
                    if (Files.isRegularFile(p) && (win || Files.isExecutable(p))) {
                        return p.toAbsolutePath().toString();
                    }
                }
            }
        }
        return win ? "mvn.cmd" : "mvn";
    }

    static EnvironmentStatus probeEnvironment() {
        String javaVersion = System.getProperty("java.version", "unknown");
        String javaHomeEnv = System.getenv("JAVA_HOME");
        String javaHome = (javaHomeEnv != null && !javaHomeEnv.isBlank())
                ? javaHomeEnv : System.getProperty("java.home", "unknown");
        String mavenExec = resolveMavenExecutable("mvn");
        String mavenVersion = readCommandFirstLine(List.of(mavenExec, "-version"), 10);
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
        BoundedHeadTailBuffer captured = new BoundedHeadTailBuffer(MAX_HEAD_BYTES, MAX_TAIL_BYTES);
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4096];
            StringBuilder lineBuf = new StringBuilder();
            try (InputStream in = process.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    captured.append(buf, 0, n);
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

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            destroyProcessTree(process);
            try {
                reader.join(1000);
            } catch (InterruptedException ignored) {
                // Preserve original interruption below
            }
            Thread.currentThread().interrupt();
            throw ie;
        }
        if (!finished) {
            destroyProcessTree(process);
        }
        reader.join(2000);
        String output = LogSanitizer.redact(stripAnsi(captured.toUtf8String()));
        return new ProcessResult(finished, finished ? process.exitValue() : -1, output, captured.wasTruncated());
    }

    private static void destroyProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {}
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    record ProcessResult(boolean finished, int exitCode, String output, boolean truncated) {
        ProcessResult(boolean finished, int exitCode, String output) {
            this(finished, exitCode, output, false);
        }
    }

    /**
     * Bounded capture buffer that keeps the first {@code maxHead} bytes and the last {@code maxTail} bytes
     * in a fixed-size ring buffer so Maven's terminal failure near the end of verbose logs is never discarded.
     */
    final class BoundedHeadTailBuffer {
        private final ByteArrayOutputStream head;
        private final int maxHead;
        private final byte[] tail;
        private int tailPos = 0;
        private int tailSize = 0;
        private long skippedBytes = 0;

        public BoundedHeadTailBuffer(int maxHead, int maxTail) {
            this.maxHead = Math.max(0, maxHead);
            this.head = new ByteArrayOutputStream(Math.min(this.maxHead, 65_536));
            this.tail = new byte[Math.max(1, maxTail)];
        }

        public void append(byte[] src, int off, int len) {
            int remaining = len;
            int idx = off;
            if (head.size() < maxHead) {
                int toHead = Math.min(remaining, maxHead - head.size());
                head.write(src, idx, toHead);
                idx += toHead;
                remaining -= toHead;
            }
            for (int i = 0; i < remaining; i++) {
                if (tailSize == tail.length) {
                    skippedBytes++;
                } else {
                    tailSize++;
                }
                tail[tailPos] = src[idx + i];
                tailPos = (tailPos + 1) % tail.length;
            }
        }

        public boolean wasTruncated() {
            return skippedBytes > 0;
        }

        public String toUtf8String() {
            byte[] headBytes = head.toByteArray();
            byte[] tailBytes = new byte[tailSize];
            if (tailSize > 0) {
                if (tailSize < tail.length) {
                    System.arraycopy(tail, 0, tailBytes, 0, tailSize);
                } else {
                    int firstPart = tail.length - tailPos;
                    System.arraycopy(tail, tailPos, tailBytes, 0, firstPart);
                    System.arraycopy(tail, 0, tailBytes, firstPart, tailPos);
                }
            }

            // When nothing was truncated, decode head + tail contiguously so a multibyte UTF-8 sequence
            // spanning the internal maxHead boundary is reconstructed without replacement characters.
            if (skippedBytes == 0) {
                if (tailBytes.length == 0) {
                    return new String(headBytes, StandardCharsets.UTF_8);
                }
                if (headBytes.length == 0) {
                    return new String(tailBytes, StandardCharsets.UTF_8);
                }
                byte[] combined = new byte[headBytes.length + tailBytes.length];
                System.arraycopy(headBytes, 0, combined, 0, headBytes.length);
                System.arraycopy(tailBytes, 0, combined, headBytes.length, tailBytes.length);
                return new String(combined, StandardCharsets.UTF_8);
            }

            // When middle bytes were omitted, trim any incomplete trailing UTF-8 sequence from head
            // and any orphaned leading continuation bytes (10xxxxxx) from tail to avoid U+FFFD artifacts.
            int headEnd = trimTrailingIncompleteUtf8(headBytes);
            int tailStart = skipLeadingUtf8Continuations(tailBytes);
            StringBuilder sb = new StringBuilder();
            if (headEnd > 0) {
                sb.append(new String(headBytes, 0, headEnd, StandardCharsets.UTF_8));
            }
            if (tailStart < tailBytes.length) {
                sb.append("\n... [output truncated: ")
                        .append(skippedBytes)
                        .append(" middle byte(s) omitted; preserved head + tail] ...\n");
                sb.append(new String(tailBytes, tailStart, tailBytes.length - tailStart, StandardCharsets.UTF_8));
            }
            return sb.toString();
        }

        private static int trimTrailingIncompleteUtf8(byte[] bytes) {
            int len = bytes.length;
            if (len == 0) {
                return 0;
            }
            int idx = len - 1;
            int contCount = 0;
            while (idx >= 0 && contCount < 3 && (bytes[idx] & 0xC0) == 0x80) {
                idx--;
                contCount++;
            }
            if (idx < 0) {
                return 0; // Entire tail of head is orphaned continuation bytes
            }
            int lead = bytes[idx] & 0xFF;
            int expectedLen;
            if ((lead & 0x80) == 0) {
                expectedLen = 1;
            } else if ((lead & 0xE0) == 0xC0) {
                expectedLen = 2;
            } else if ((lead & 0xF0) == 0xE0) {
                expectedLen = 3;
            } else if ((lead & 0xF8) == 0xF0) {
                expectedLen = 4;
            } else {
                return len; // Not a valid lead byte; leave untouched
            }
            int actualLen = len - idx;
            return actualLen < expectedLen ? idx : len;
        }

        private static int skipLeadingUtf8Continuations(byte[] bytes) {
            int start = 0;
            int limit = Math.min(bytes.length, 3);
            while (start < limit && (bytes[start] & 0xC0) == 0x80) {
                start++;
            }
            return start;
        }
    }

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
