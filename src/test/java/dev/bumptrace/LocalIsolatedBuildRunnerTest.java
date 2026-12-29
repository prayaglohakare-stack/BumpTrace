package dev.bumptrace;

import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.LocalIsolatedBuildRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LocalIsolatedBuildRunnerTest {

    @TempDir
    Path tempDir;

    @Test
    void stripsAnsiEscapeCodesBeforeTrimming() {
        String raw = "\u001B[1mApache Maven 3.9.12\u001B[m\n";
        assertEquals("Apache Maven 3.9.12", BuildRunner.stripAnsi(raw).trim());
        assertEquals("Plain text", BuildRunner.stripAnsi("Plain text"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void enforcesTimeoutWithoutDeadlockingOnSilentHungProcess() throws Exception {
        // Fake `mvn` executable that ignores flags and sleeps silently while holding stdout open.
        Path fakeMvn = tempDir.resolve("fake-mvn");
        Files.writeString(fakeMvn, "#!/bin/sh\nexec sleep 10\n");
        Files.setPosixFilePermissions(fakeMvn, PosixFilePermissions.fromString("rwxr-xr-x"));

        LocalIsolatedBuildRunner runner = new LocalIsolatedBuildRunner(fakeMvn.toString(), null, 1, false);
        long start = System.currentTimeMillis();
        var outcome = runner.runBuild("hung-test", tempDir, List.of("test-compile"));
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(Status.ENVIRONMENT_ERROR, outcome.status());
        assertEquals(FailureCategory.ENVIRONMENT_ERROR, outcome.failureCategory());
        assertEquals(List.of("BUILD_TIMEOUT"), outcome.signatures());
        assertTrue(elapsed >= 900 && elapsed < 6000,
                "Timeout should fire after ~1s without deadlocking for full 10s sleep (elapsed=" + elapsed + "ms)");
    }
}
