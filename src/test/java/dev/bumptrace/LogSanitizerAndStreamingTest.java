package dev.bumptrace;

import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.LogSanitizer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LogSanitizerAndStreamingTest {

    @Test
    void redactsCommonSecretsTokensAndUrlCredentials() {
        String sample = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abcdef "
                + "X-BumpTrace-Token: myLocalToken123456 "
                + "https://alice:s3cr3tpass@github.com/org/repo.git "
                + "ghp_0123456789abcdefghij "
                + "AKIAIOSFODNN7EXAMPLE "
                + "sk-0123456789abcdefghijkl "
                + "password=supersecretvalue api_key=myapikey12345";
        String redacted = LogSanitizer.redact(sample);

        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertFalse(redacted.contains("myLocalToken123456"));
        assertFalse(redacted.contains("s3cr3tpass"));
        assertFalse(redacted.contains("ghp_0123456789abcdefghij"));
        assertFalse(redacted.contains("AKIAIOSFODNN7EXAMPLE"));
        assertFalse(redacted.contains("sk-0123456789abcdefghijkl"));
        assertFalse(redacted.contains("supersecretvalue"));
        assertFalse(redacted.contains("myapikey12345"));
        assertTrue(redacted.contains("<REDACTED>"));
        assertTrue(redacted.contains("https://<REDACTED>@github.com/org/repo.git"));
    }

    @Test
    void minimalEnvironmentStripsHostSecretsAndPreservesJavaHome() {
        ProcessBuilder pb = new ProcessBuilder("env");
        pb.environment().put("GITHUB_TOKEN", "ghp_secretValue0123456789");
        pb.environment().put("AWS_SECRET_ACCESS_KEY", "aws-secret");
        pb.environment().put("BUMPTRACE_API_TOKEN", "api-token-secret");
        pb.environment().put("OPENAI_API_KEY", "sk-secret");

        Path jh = Path.of(System.getProperty("java.home"));
        BuildRunner.applyMinimalEnvironment(pb, jh);

        assertFalse(pb.environment().containsKey("GITHUB_TOKEN"));
        assertFalse(pb.environment().containsKey("AWS_SECRET_ACCESS_KEY"));
        assertFalse(pb.environment().containsKey("BUMPTRACE_API_TOKEN"));
        assertFalse(pb.environment().containsKey("OPENAI_API_KEY"));
        assertEquals(jh.toAbsolutePath().toString(), pb.environment().get("JAVA_HOME"));
        assertTrue(pb.environment().get("PATH").startsWith(jh.resolve("bin").toString()));
    }

    @Test
    void executeWithTimeoutStreamsAnsiStrippedRedactedLinesLive() throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                "sh", "-c",
                "printf '\\033[1m[INFO] line-one\\033[0m\\n'; "
                        + "echo 'Bearer secretTokenValue12345'; "
                        + "echo 'last-line-no-nl'"
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();

        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(p, 10, lines::add);

        assertTrue(res.finished());
        assertEquals(0, res.exitCode());
        assertEquals(3, lines.size(), () -> "Unexpected streamed lines: " + lines);
        assertEquals("[INFO] line-one", lines.get(0));
        assertTrue(lines.get(1).contains("<REDACTED>"));
        assertFalse(lines.get(1).contains("secretTokenValue12345"));
        assertEquals("last-line-no-nl", lines.get(2));
    }
}
