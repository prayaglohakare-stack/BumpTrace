package dev.bumptrace;

import dev.bumptrace.runner.DockerBuildRunner;
import dev.bumptrace.runner.DockerBuildRunner.DockerLimits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DockerBuildRunnerHardeningTest {

    @TempDir
    Path tempDir;

    @Test
    void selectsExplicitOrSessionRepoAndNeverMountsHostRepoWhenIsolated() {
        Path ws = tempDir.resolve("ws");
        Path customRepo = tempDir.resolve("custom-m2");
        DockerBuildRunner isolated = new DockerBuildRunner("maven:3.9.12-eclipse-temurin-21", 120, true, customRepo);
        List<String> cmd = isolated.buildDockerCommand(ws, List.of("verify"), "bumptrace-iso1");

        String expectedMount = customRepo.toAbsolutePath().normalize() + ":/m2-repo:rw";
        assertTrue(cmd.contains(expectedMount), "Expected explicit repo mount: " + cmd);
        assertTrue(cmd.contains("-Dmaven.repo.local=/m2-repo"));
        String hostDefault = Path.of(System.getProperty("user.home"), ".m2", "repository").toAbsolutePath().normalize().toString();
        assertFalse(cmd.stream().anyMatch(a -> a.startsWith(hostDefault + ":")), "Must not mount host ~/.m2/repository when explicit repo set");

        // Default mode (null repo) still uses host repo
        DockerBuildRunner defaultRunner = new DockerBuildRunner("maven:3.9.12-eclipse-temurin-21", 120, false, null);
        List<String> defaultCmd = defaultRunner.buildDockerCommand(ws, List.of("verify"), "bumptrace-def1");
        assertTrue(defaultCmd.stream().anyMatch(a -> a.equals(hostDefault + ":/m2-repo:rw")));
    }

    @Test
    void enforcesNonRootReadOnlyTmpfsAndNoDangerousMounts() {
        Path ws = tempDir.resolve("ws");
        Path repo = tempDir.resolve("session-repo");
        DockerBuildRunner runner = new DockerBuildRunner(
                "maven:3.9.12-eclipse-temurin-21", 120, true, repo, DockerLimits.defaults(), "1000:1000");
        List<String> cmd = runner.buildDockerCommand(ws, List.of("verify"), "bumptrace-sec1");

        assertTrue(cmd.contains("--user"));
        assertTrue(cmd.contains("1000:1000"));
        assertTrue(cmd.contains("--cap-drop=ALL"));
        assertTrue(cmd.contains("--security-opt=no-new-privileges"));
        assertTrue(cmd.contains("--read-only"));
        assertTrue(cmd.contains("/tmp:rw,noexec,nosuid,size=512m"));
        assertTrue(cmd.contains("--memory=2048m"));
        assertTrue(cmd.contains("--cpus=2"));
        assertTrue(cmd.contains("--pids-limit=256"));
        assertTrue(cmd.contains("--network=none"));
        assertTrue(cmd.contains("-o"));
        assertTrue(cmd.contains("HOME=/tmp"));
        assertTrue(cmd.contains("TMPDIR=/tmp"));
        assertTrue(cmd.contains("MAVEN_CONFIG=/tmp/.m2"));
        assertFalse(cmd.stream().anyMatch(a -> a.contains("docker.sock")));
        assertFalse(cmd.stream().anyMatch(a -> a.contains("settings.xml")));
        assertFalse(cmd.stream().anyMatch(a -> a.contains("/root/.m2")));
    }

    @Test
    void validatesResourceLimitsAndRejectsRootOrMalformedUser() {
        DockerLimits custom = new DockerLimits(1024, 1.5, 128, 256);
        assertEquals("1.50", custom.formattedCpus());

        assertThrows(IllegalArgumentException.class, () -> new DockerLimits(0, 2, 256, 512));
        assertThrows(IllegalArgumentException.class, () -> new DockerLimits(-1, 2, 256, 512));
        assertThrows(IllegalArgumentException.class, () -> new DockerLimits(2048, 0, 256, 512));
        assertThrows(IllegalArgumentException.class, () -> new DockerLimits(2048, Double.NaN, 256, 512));
        assertThrows(IllegalArgumentException.class, () -> new DockerLimits(2048, 2, 0, 512));
        assertThrows(IllegalArgumentException.class, () -> new DockerLimits(2048, 2, 256, 0));

        assertThrows(IllegalArgumentException.class,
                () -> new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "0:0"));
        assertThrows(IllegalArgumentException.class,
                () -> new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "00:1000"));
        assertThrows(IllegalArgumentException.class,
                () -> new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "000:1000"));
        assertThrows(IllegalArgumentException.class,
                () -> new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "+0:1000"));
        assertThrows(IllegalArgumentException.class,
                () -> new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "-1:1000"));
        assertThrows(IllegalArgumentException.class,
                () -> new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "999999999999:1000"));
        assertThrows(IllegalArgumentException.class,
                () -> new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "root"));
        assertEquals("1000:1000", new DockerBuildRunner("img", 60, false, null, DockerLimits.defaults(), "01000:1000").containerUser());
    }

    @Test
    void onlineModeOmitsNetworkNoneAndUniqueContainerNamesDiffer() {
        DockerBuildRunner online = new DockerBuildRunner("maven:3.9.12-eclipse-temurin-21", 120, false, tempDir);
        List<String> cmd = online.buildDockerCommand(tempDir, List.of("verify"), DockerBuildRunner.generateContainerName());
        assertFalse(cmd.contains("--network=none"));
        assertFalse(cmd.contains("-o"));

        assertNotEquals(DockerBuildRunner.generateContainerName(), DockerBuildRunner.generateContainerName());
    }

    @Test
    void exposesValidatedConfigurationGetters() {
        DockerBuildRunner runner = new DockerBuildRunner(
                "maven:3.9.12-eclipse-temurin-21", 60, true, tempDir, DockerLimits.defaults(), "1000:1000");
        assertEquals(DockerLimits.defaults(), runner.limits());
        assertEquals("1000:1000", runner.containerUser());
        assertTrue(runner.isOffline());
        assertEquals(tempDir.toAbsolutePath().normalize(), runner.localRepoPath());
    }
}
