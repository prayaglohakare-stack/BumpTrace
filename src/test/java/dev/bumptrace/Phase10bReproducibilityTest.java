package dev.bumptrace;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.DockerBuildRunner;
import dev.bumptrace.runner.LocalIsolatedBuildRunner;
import dev.bumptrace.runner.ReproducibilityInspector;
import dev.bumptrace.runner.ReproducibilityInspector.RepositoryMode;
import dev.bumptrace.runner.ReproducibilityInspector.ReproducibilityInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Phase10bReproducibilityTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsDotMvnConfigExtensionsAndDynamicVersionRangesWithoutLeakingContents() throws Exception {
        Path pre = tempDir.resolve("pre");
        Path brk = tempDir.resolve("brk");
        Files.createDirectories(pre.resolve(".mvn"));
        Files.createDirectories(brk.resolve(".mvn"));
        Files.writeString(pre.resolve("pom.xml"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>a</artifactId><version>1.0</version>
                  <dependencies>
                    <dependency><groupId>org.example</groupId><artifactId>dyn</artifactId><version>[1.0,2.0)</version></dependency>
                  </dependencies>
                </project>
                """);
        Files.writeString(brk.resolve("pom.xml"), Files.readString(pre.resolve("pom.xml")));
        Files.writeString(brk.resolve(".mvn/maven.config"), "-DsecretToken=DO_NOT_LEAK_ME\n");
        Files.writeString(brk.resolve(".mvn/extensions.xml"), "<extensions><extension/></extensions>\n");

        ReproducibilityInfo info = ReproducibilityInspector.inspect(pre, brk, List.of("verify"), RepositoryMode.SHARED_HOST, null);
        assertTrue(info.projectMavenConfigPresent());
        assertEquals(64, info.projectMavenConfigSha256().length());
        assertTrue(info.projectExtensionsPresent());
        assertEquals(64, info.projectExtensionsSha256().length());
        assertEquals(1, info.dynamicVersionRanges().size());
        assertTrue(info.dynamicVersionRanges().get(0).contains("org.example:dyn=[1.0,2.0)"));
        assertFalse(info.toString().contains("DO_NOT_LEAK_ME"));
    }

    @Test
    void localRepoConfigurationReachesRunnerAndLeavesDefaultUnchanged() {
        Path repo = tempDir.resolve("custom-m2");

        LocalIsolatedBuildRunner defaultRunner = new LocalIsolatedBuildRunner("mvn", null, 60, false);
        assertFalse(defaultRunner.buildMavenCommand(tempDir, List.of("verify")).stream()
                .anyMatch(a -> a.startsWith("-Dmaven.repo.local=")));

        LocalIsolatedBuildRunner isolatedRunner = new LocalIsolatedBuildRunner("mvn", null, 60, false, repo);
        List<String> cmd = isolatedRunner.buildMavenCommand(tempDir, List.of("verify"));
        assertTrue(cmd.contains("-Dmaven.repo.local=" + repo.toAbsolutePath().normalize()));

        MavenTreeResolver defaultRes = new MavenTreeResolver(tempDir, "mvn", null, false, 60);
        assertNull(defaultRes.explicitLocalRepo());
        MavenTreeResolver isolatedRes = new MavenTreeResolver(repo, "mvn", null, false, 60, repo);
        assertEquals(repo.toAbsolutePath().normalize(), isolatedRes.explicitLocalRepo());
    }

    @Test
    void sessionRepositoryLifecycleCreatesDistinctReposAndNeverDeletesUserRepo() throws Exception {
        Path session1 = ReproducibilityInspector.createSessionRepository();
        Path session2 = ReproducibilityInspector.createSessionRepository();
        Path userRepo = tempDir.resolve("user-m2");
        Files.createDirectories(userRepo);
        Files.writeString(userRepo.resolve("keep.txt"), "safe");

        assertNotEquals(session1, session2);
        assertTrue(Files.isDirectory(session1));
        assertTrue(Files.isDirectory(session2));

        // Must never delete a user-specified repo even if passed alongside an owned session root
        ReproducibilityInspector.deleteSessionRepositoryIfOwned(userRepo, session1);
        assertTrue(Files.exists(userRepo.resolve("keep.txt")));

        ReproducibilityInspector.deleteSessionRepositoryIfOwned(session1, session1);
        ReproducibilityInspector.deleteSessionRepositoryIfOwned(session2, session2);
        assertFalse(Files.exists(session1));
        assertFalse(Files.exists(session2));
    }

    @Test
    void dockerCommandIncludesHardeningFlagsAndOfflineNetworkIsolation() {
        DockerBuildRunner offlineDocker = new DockerBuildRunner("maven:3.9.12-eclipse-temurin-21", 120, true);
        List<String> offlineCmd = offlineDocker.buildDockerCommand(tempDir, List.of("verify"), "bumptrace-test123");
        assertTrue(offlineCmd.contains("--name"));
        assertTrue(offlineCmd.contains("bumptrace-test123"));
        assertTrue(offlineCmd.contains("--cap-drop=ALL"));
        assertTrue(offlineCmd.contains("--security-opt=no-new-privileges"));
        assertTrue(offlineCmd.contains("--network=none"));
        assertTrue(offlineCmd.contains("-o"));

        DockerBuildRunner onlineDocker = new DockerBuildRunner("maven:3.9.12-eclipse-temurin-21", 120, false);
        List<String> onlineCmd = onlineDocker.buildDockerCommand(tempDir, List.of("verify"), "bumptrace-test456");
        assertFalse(onlineCmd.contains("--network=none"));
        assertTrue(onlineCmd.contains("--cap-drop=ALL"));
    }

    @Test
    void legacyReportJsonWithoutReproducibilityRemainsReadableAndHtmlShowsRepoMode() throws Exception {
        ReproducibilityInfo rep = ReproducibilityInspector.inspect(
                tempDir, tempDir, List.of("verify"), RepositoryMode.SESSION_ISOLATED, tempDir.resolve("bumptrace-m2-session-abc"));
        var report = new ExperimentResult.DiagnosticReport(
                "1.0", "2026-12-29T00:00:00Z", "0.1.0-SNAPSHOT", "id", "proj", "pre", "brk",
                new ExperimentResult.EnvironmentStatus("21", "/jdk", "3.9", false, false, "no", "LOCAL", "Linux"),
                new dev.bumptrace.model.BuildOutcome("pre", dev.bumptrace.model.BuildOutcome.Status.PASS,
                        dev.bumptrace.model.BuildOutcome.FailureCategory.NONE, 0, 10, "mvn", "LOCAL", "21", List.of(), "", ""),
                new dev.bumptrace.model.BuildOutcome("brk", dev.bumptrace.model.BuildOutcome.Status.REPRODUCED_FAILURE,
                        dev.bumptrace.model.BuildOutcome.FailureCategory.TEST_FAILURE, 1, 10, "mvn", "LOCAL", "21", List.of(), "", ""),
                new DependencyDiff("t", 1, 1, List.of(), List.of(), List.of()),
                null, rep, List.of(), List.of(), List.of(), "INCONCLUSIVE", List.of(), List.of());

        String json = new JsonReportWriter().toJson(report);
        assertTrue(json.contains("\"repositoryMode\" : \"SESSION_ISOLATED\""));
        assertTrue(json.contains("\"schemaVersion\" : \"1.0\""));
        String html = new HtmlReportWriter().render(report);
        assertTrue(html.contains("SESSION_ISOLATED"));

        // Ensure existing historical reports remain readable as valid JSON schema 1.0
        var node = new ObjectMapper().readTree(Path.of("examples/kauri-phase8-919c808279/report.json").toFile());
        assertEquals("1.0", node.get("schemaVersion").asText());
    }
}
