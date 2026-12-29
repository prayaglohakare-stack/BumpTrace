package dev.bumptrace.runner;

import dev.bumptrace.runner.DockerBuildRunner.DockerLimits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DockerBuildRunnerCleanupTest {

    @TempDir
    Path tempDir;

    @Test
    void cleanupFailureIsLoggedAndReturnedWithoutMaskingPrimaryError() {
        List<String> logs = new ArrayList<>();
        AtomicBoolean invoked = new AtomicBoolean();
        DockerBuildRunner runner = new DockerBuildRunner(
                "maven:3.9.12-eclipse-temurin-21", 60, true, tempDir,
                DockerLimits.defaults(), "1000:1000",
                name -> {
                    invoked.set(true);
                    throw new IOException("daemon denied removal of " + name);
                });

        String note = runner.runBoundedCleanup("bumptrace-abc123", logs::add, "test-label");
        assertTrue(invoked.get(), "Injected cleanup action must be called");
        assertTrue(note.contains("Container cleanup failed for bumptrace-abc123"), note);
        assertTrue(note.contains("daemon denied removal"), note);
        assertEquals(1, logs.size());
        assertTrue(logs.get(0).contains("bumptrace-abc123"));
    }

    @Test
    void interruptStatusIsRestoredAfterCleanup() {
        AtomicBoolean sawUninterruptedDuringCleanup = new AtomicBoolean();
        DockerBuildRunner runner = new DockerBuildRunner(
                "maven:3.9.12-eclipse-temurin-21", 60, true, tempDir,
                DockerLimits.defaults(), "1000:1000",
                name -> sawUninterruptedDuringCleanup.set(!Thread.currentThread().isInterrupted()));

        Thread.currentThread().interrupt();
        try {
            String note = runner.runCleanupPreservingInterrupt("bumptrace-int1", true, null, "lbl");
            assertEquals("", note);
            assertTrue(sawUninterruptedDuringCleanup.get(), "Cleanup should run with interrupt cleared");
            assertTrue(Thread.currentThread().isInterrupted(), "Interrupt flag must be restored after cleanup");
        } finally {
            Thread.interrupted(); // Clear for test runner hygiene
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void forceRemoveContainerSurfacesNonZeroExitAndTimeout() throws Exception {
        Path failScript = tempDir.resolve("fail-rm.sh");
        Files.writeString(failScript, "#!/bin/sh\necho 'permission denied' >&2\nexit 1\n");
        failScript.toFile().setExecutable(true);

        IOException exitEx = assertThrows(IOException.class,
                () -> DockerBuildRunner.forceRemoveContainer(List.of(failScript.toString()), 5));
        assertTrue(exitEx.getMessage().contains("exited 1"), exitEx.getMessage());
        assertTrue(exitEx.getMessage().contains("permission denied"), exitEx.getMessage());

        Path hangScript = tempDir.resolve("hang-rm.sh");
        Files.writeString(hangScript, "#!/bin/sh\nsleep 15\n");
        hangScript.toFile().setExecutable(true);

        long t0 = System.currentTimeMillis();
        IOException toEx = assertThrows(IOException.class,
                () -> DockerBuildRunner.forceRemoveContainer(List.of(hangScript.toString()), 1));
        assertTrue(toEx.getMessage().contains("timed out"), toEx.getMessage());
        assertTrue(System.currentTimeMillis() - t0 < 8_000, "Cleanup timeout must be bounded");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void fallbackUserFailsFastOnRestrictedHostOwnedMount() throws Exception {
        Path ws = tempDir.resolve("ws-0700");
        Path repo = tempDir.resolve("repo-0700");
        Files.createDirectories(ws);
        Files.createDirectories(repo);
        Files.setPosixFilePermissions(ws, PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(repo, PosixFilePermissions.fromString("rwx------"));

        IOException ex = assertThrows(IOException.class,
                () -> DockerBuildRunner.ensureMountIdentityAccessible("65534:65534", ws, repo));
        assertTrue(ex.getMessage().contains("65534:65534"), ex.getMessage());
        assertTrue(ex.getMessage().contains("not writable/searchable by others"), ex.getMessage());

        // Valid matching host non-root UID passes without loosening 0700 permissions
        assertDoesNotThrow(() -> DockerBuildRunner.ensureMountIdentityAccessible("1000:1000", ws, repo));
    }

    @Test
    void validateContainerUserRejectsLeadingZeroRootAndOverflow() {
        assertThrows(IllegalArgumentException.class, () -> DockerBuildRunner.validateContainerUser("00:1000"));
        assertThrows(IllegalArgumentException.class, () -> DockerBuildRunner.validateContainerUser("000:1000"));
        assertThrows(IllegalArgumentException.class, () -> DockerBuildRunner.validateContainerUser("+0:1000"));
        assertThrows(IllegalArgumentException.class, () -> DockerBuildRunner.validateContainerUser("-1:1000"));
        assertThrows(IllegalArgumentException.class, () -> DockerBuildRunner.validateContainerUser("4294967296:1000"));
        assertEquals("1000:1000", DockerBuildRunner.validateContainerUser("1000:1000"));
    }
}
