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

    @Test
    void detectsRootlessAndRootfulDaemonModesAndSelectsSafeIdentity() {
        String rootlessInfo = """
                Server:
                 Server Version: 29.10.2
                 Security Options:
                  seccomp
                   Profile: builtin
                  rootless
                  cgroupns
                 Kernel Version: 7.0.0
                """;
        String rootfulInfo = """
                Server:
                 Server Version: 29.10.2
                 Security Options:
                  apparmor
                  seccomp
                   Profile: builtin
                 Kernel Version: 7.0.0
                """;
        String spoofedNote = """
                Server:
                 Server Version: 29.10.2
                 Security Options:
                  seccomp
                 Name: rootless-looking-hostname
                """;

        assertEquals(DockerBuildRunner.DaemonMode.ROOTLESS, DockerBuildRunner.detectDaemonMode(rootlessInfo));
        assertEquals(DockerBuildRunner.DaemonMode.ROOTFUL, DockerBuildRunner.detectDaemonMode(rootfulInfo));
        assertEquals(DockerBuildRunner.DaemonMode.ROOTFUL, DockerBuildRunner.detectDaemonMode(spoofedNote));
        assertEquals(DockerBuildRunner.DaemonMode.UNAVAILABLE, DockerBuildRunner.detectDaemonMode(""));
        assertEquals(DockerBuildRunner.DaemonMode.UNAVAILABLE, DockerBuildRunner.detectDaemonMode("permission denied"));

        assertEquals("0:0", DockerBuildRunner.selectEffectiveContainerUser(DockerBuildRunner.DaemonMode.ROOTLESS, "1000:1000"));
        assertEquals("1000:1000", DockerBuildRunner.selectEffectiveContainerUser(DockerBuildRunner.DaemonMode.ROOTFUL, "1000:1000"));
        assertThrows(IllegalArgumentException.class,
                () -> DockerBuildRunner.selectEffectiveContainerUser(DockerBuildRunner.DaemonMode.ROOTFUL, "0:0"));
        assertThrows(IllegalStateException.class,
                () -> DockerBuildRunner.selectEffectiveContainerUser(DockerBuildRunner.DaemonMode.UNAVAILABLE, "1000:1000"));

        DockerBuildRunner runner = new DockerBuildRunner(
                "maven:3.9.12-eclipse-temurin-21", 60, true, tempDir.resolve("repo"),
                DockerLimits.defaults(), "1000:1000");
        List<String> rootlessCmd = runner.buildDockerCommand(tempDir.resolve("ws"), List.of("verify"), "bt-rl", "0:0");
        assertTrue(rootlessCmd.contains("--user"));
        assertTrue(rootlessCmd.contains("0:0"));
        assertTrue(rootlessCmd.contains("--cap-drop=ALL"));
        assertTrue(rootlessCmd.contains("--security-opt=no-new-privileges"));
        assertTrue(rootlessCmd.contains("--read-only"));
        assertTrue(rootlessCmd.contains("--network=none"));
        assertTrue(rootlessCmd.contains(tempDir.resolve("repo").toAbsolutePath().normalize() + ":/m2-repo:rw"));
    }

    @Test
    void rootlessSocketOwnershipAndEndpointPrecedenceAreStrictlyEnforced() {
        // DOCKER_HOST takes precedence over docker context inspect
        assertEquals("unix:///run/user/1000/docker.sock",
                DockerBuildRunner.resolveDockerEndpoint("unix:///run/user/1000/docker.sock", "ssh://remote"));
        assertEquals("unix:///run/user/1000/docker.sock",
                DockerBuildRunner.resolveDockerEndpoint("", "unix:///run/user/1000/docker.sock"));
        assertEquals("", DockerBuildRunner.resolveDockerEndpoint(null, "  "));

        DockerBuildRunner.SocketInspector owner1000 = p -> new DockerBuildRunner.SocketInfo(true, true, 1000L);
        DockerBuildRunner.SocketInspector owner1001 = p -> new DockerBuildRunner.SocketInfo(true, true, 1001L);
        DockerBuildRunner.SocketInspector missing = p -> new DockerBuildRunner.SocketInfo(false, false, -1L);
        DockerBuildRunner.SocketInspector regularFile = p -> new DockerBuildRunner.SocketInfo(true, false, 1000L);

        // Eligible: local unix:// socket owned by invoking UID
        assertDoesNotThrow(() -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "unix:///run/user/1000/docker.sock", 1000L, owner1000));

        // Rejected: remote ssh://, tcp://, foreign owner, missing, non-socket, malformed, blank
        assertThrows(IOException.class, () -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "ssh://user@remote-host", 1000L, owner1000));
        assertThrows(IOException.class, () -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "tcp://127.0.0.1:2376", 1000L, owner1000));
        assertThrows(IOException.class, () -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "unix:///run/user/1001/docker.sock", 1000L, owner1001));
        assertThrows(IOException.class, () -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "unix:///run/user/1000/missing.sock", 1000L, missing));
        assertThrows(IOException.class, () -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "unix:///tmp/not-a-socket", 1000L, regularFile));
        assertThrows(IOException.class, () -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "unix://relative/docker.sock", 1000L, owner1000));
        assertThrows(IOException.class, () -> DockerBuildRunner.verifyLocalRootlessSocketOwnership(
                "", 1000L, owner1000));

        // Pinned DOCKER_HOST is applied to ProcessBuilder environment
        ProcessBuilder pb = new ProcessBuilder("echo");
        DockerBuildRunner.applyPinnedDockerHost(pb, "unix:///run/user/1000/docker.sock");
        assertEquals("unix:///run/user/1000/docker.sock", pb.environment().get("DOCKER_HOST"));
    }
}
