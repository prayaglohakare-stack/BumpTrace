package dev.bumptrace;

import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.experiment.PomPatcher;
import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExclusionExperimentResult;
import dev.bumptrace.model.ExclusionExperimentResult.ExclusionVerdict;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.Verdict;
import dev.bumptrace.runner.BuildRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CounterfactualInvestigatorTest {

    @TempDir
    Path tempDir;

    @Test
    void confirmsCauseOnlyWhenTreeVerifiedAndReversionRestoresPass() throws IOException {
        Path project = createMinimalPomProject(tempDir.resolve("proj"));
        BuildRunner fakeRunner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals) {
                try {
                    String pom = Files.readString(projectDir.resolve("pom.xml"));
                    if (pom.contains("<version>1.24</version>")) {
                        return new BuildOutcome(label, Status.PASS, FailureCategory.NONE,
                                0, 50, "mvn test-compile", "FAKE", "21", List.of(), "ok", "ok");
                    }
                    return new BuildOutcome(label, Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE,
                            1, 50, "mvn test-compile", "FAKE", "21", List.of("sig1"), "fail", "fail");
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };

        CounterfactualInvestigator.TreeVerifier verifier = dir -> {
            String pom = Files.readString(dir.resolve("pom.xml"));
            String snakeVer = pom.contains("<version>1.24</version>") ? "1.24" : "2.0";
            String otherVer = pom.contains("<version>1.0</version>") && pom.contains("other") ? "1.0" : "1.1";
            return treeWith(snakeVer, otherVer);
        };

        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 10, "", "FAKE", "21", List.of("sig1"), "", "");
        var diff = new DependencyDiff("test", 2, 2, List.of(
                new DependencyChange("org.yaml:snakeyaml", "org.yaml", "snakeyaml", "",
                        "1.24", "2.0", "compile", "compile", true, 1, 1,
                        List.of("app", "org.yaml:snakeyaml"), List.of("app", "org.yaml:snakeyaml"), ChangeKind.VERSION_CHANGED),
                new DependencyChange("com.example:other", "com.example", "other", "",
                        "1.0", "1.1", "compile", "compile", true, 1, 1,
                        List.of("app", "com.example:other"), List.of("app", "com.example:other"), ChangeKind.VERSION_CHANGED)
        ), List.of(), List.of());

        List<ExperimentResult> results = new CounterfactualInvestigator(fakeRunner, new PomPatcher(), 5, verifier)
                .investigate(project, pre, brk, diff, List.of("test-compile"));

        assertEquals(2, results.size());
        assertEquals(Verdict.CONFIRMED_CAUSE, results.get(0).verdict());
        assertTrue(results.get(0).patchVerified());
        assertEquals(List.of("test-compile"), results.get(0).goalsExecuted());
        assertEquals(Verdict.NO_EFFECT, results.get(1).verdict());
    }

    @Test
    void reportsPatchNotEffectiveWhenResolvedTreeStaysAtBreakingVersion() throws IOException {
        Path project = createMinimalPomProject(tempDir.resolve("proj_bom"));
        BuildRunner shouldNotRun = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                throw new AssertionError("Should not run build when patched tree stays on breaking version!");
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };
        CounterfactualInvestigator.TreeVerifier bomOverridesBack = dir -> treeWith("2.0", "1.1");

        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 10, "", "FAKE", "21", List.of("sig1"), "", "");
        var diff = new DependencyDiff("test", 1, 1, List.of(
                new DependencyChange("org.yaml:snakeyaml", "org.yaml", "snakeyaml", "",
                        "1.24", "2.0", "compile", "compile", true, 1, 1, List.of(), List.of(), ChangeKind.VERSION_CHANGED)
        ), List.of(), List.of());

        var results = new CounterfactualInvestigator(shouldNotRun, new PomPatcher(), 5, bomOverridesBack)
                .investigate(project, pre, brk, diff, List.of("validate"));

        assertEquals(1, results.size());
        assertFalse(results.get(0).patchVerified());
        assertEquals(Verdict.PATCH_NOT_EFFECTIVE, results.get(0).verdict());
    }

    @Test
    void downgradesPassToInconclusiveWhenTreeVerificationIsUnavailable() throws IOException {
        Path project = createMinimalPomProject(tempDir.resolve("proj_unverified"));
        BuildRunner passRunner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                return new BuildOutcome(label, Status.PASS, FailureCategory.NONE, 0, 25, "mvn validate", "FAKE", "21", List.of(), "ok", "ok");
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };

        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 10, "", "FAKE", "21", List.of("sig1"), "", "");
        var diff = new DependencyDiff("test", 1, 1, List.of(
                new DependencyChange("org.yaml:snakeyaml", "org.yaml", "snakeyaml", "",
                        "1.24", "2.0", "compile", "compile", true, 1, 1, List.of(), List.of(), ChangeKind.VERSION_CHANGED)
        ), List.of(), List.of());

        // Null treeVerifier -> cannot verify intervention took effect -> must NOT claim CONFIRMED_CAUSE
        var results = new CounterfactualInvestigator(passRunner, new PomPatcher(), 5, null)
                .investigate(project, pre, brk, diff, List.of("validate"));

        assertEquals(1, results.size());
        assertFalse(results.get(0).patchVerified());
        assertEquals(Verdict.INCONCLUSIVE, results.get(0).verdict());
    }

    @Test
    void normalizesTempWorkspacePathsWhenComparingSignatures() throws IOException {
        Path project = createMinimalPomProject(tempDir.resolve("proj_norm"));
        BuildRunner sameErrDifferentTempPath = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                return new BuildOutcome(label, Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE,
                        1, 25, "mvn test-compile", "FAKE", "21",
                        List.of("/tmp/bumptrace-exp-other-99999/src/App.java:[10,4] cannot find symbol"), "fail", "fail");
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };

        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 10, "", "FAKE", "21",
                List.of("/tmp/bumptrace-exp-breaking-12345/src/App.java:[10,4] cannot find symbol"), "", "");
        var diff = new DependencyDiff("test", 1, 1, List.of(
                new DependencyChange("com.example:other", "com.example", "other", "",
                        "1.0", "1.1", "compile", "compile", true, 1, 1, List.of(), List.of(), ChangeKind.VERSION_CHANGED)
        ), List.of(), List.of());

        var results = new CounterfactualInvestigator(sameErrDifferentTempPath, new PomPatcher(), 5, d -> treeWith("2.0", "1.0"))
                .investigate(project, pre, brk, diff, List.of("test-compile"));

        assertEquals(Verdict.NO_EFFECT, results.get(0).verdict());
    }

    @Test
    void normalizesVolatileElapsedTimesWithoutStrippingUnrelatedNumbers() {
        String a = "com.example.HttpTest  Time elapsed: 0.012 s  <<< FAILURE! line 42 version 1.12.10";
        String b = "com.example.HttpTest   Time elapsed:  1.456 sec  <<< FAILURE! line 42 version 1.12.10";
        String c = "com.example.HttpTest Time elapsed: 9ms <<< FAILURE! line 42 version 1.12.10";

        String na = CounterfactualInvestigator.normalizeSignature(a);
        String nb = CounterfactualInvestigator.normalizeSignature(b);
        String nc = CounterfactualInvestigator.normalizeSignature(c);

        assertEquals(na, nb);
        assertEquals(na, nc);
        assertTrue(na.contains("Time elapsed: <TIME>"));
        assertTrue(na.contains("line 42"));
        assertTrue(na.contains("version 1.12.10"));
    }

    @Test
    void skipsExperimentsWhenBaselineDidNotPass() throws IOException {
        Path project = createMinimalPomProject(tempDir.resolve("proj2"));
        BuildRunner shouldNotRun = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                throw new AssertionError("Should not run experiments when baseline fails!");
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };
        var envErr = new BuildOutcome("pre", Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR, -1, 10, "", "FAKE", "21", List.of("NET"), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 10, "", "FAKE", "21", List.of("sig1"), "", "");
        var diff = new DependencyDiff("test", 1, 1, List.of(
                new DependencyChange("org.yaml:snakeyaml", "org.yaml", "snakeyaml", "",
                        "1.24", "2.0", "compile", "compile", true, 1, 1, List.of(), List.of(), ChangeKind.VERSION_CHANGED)
        ), List.of(), List.of());

        var results = new CounterfactualInvestigator(shouldNotRun, new PomPatcher(), 5)
                .investigate(project, envErr, brk, diff, List.of("test-compile"));
        assertTrue(results.isEmpty());
    }

    @Test
    void exclusionLocatesTriggerWhenTreeVerifiedAbsentAndBuildPasses() throws IOException {
        Path project = createAssertjLikePom(tempDir.resolve("excl_pass"));
        BuildRunner runner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                try {
                    String pom = Files.readString(dir.resolve("pom.xml"));
                    assertTrue(pom.contains("<artifactId>byte-buddy</artifactId>"));
                    return new BuildOutcome(label, Status.PASS, FailureCategory.NONE,
                            0, 100, "mvn verify", "FAKE", "21", List.of(), "ok", "ok");
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };
        CounterfactualInvestigator.TreeVerifier absentAfterExclusion = dir -> treeWithoutByteBuddy();
        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.ENFORCER_FAILURE, 1, 10, "", "FAKE", "21", List.of("banned"), "", "");
        var diff = diffWithAddedByteBuddy();

        List<ExclusionExperimentResult> res = new CounterfactualInvestigator(runner, new PomPatcher(), 5, absentAfterExclusion)
                .investigateExclusions(project, pre, brk, diff, List.of("verify"));

        assertEquals(1, res.size());
        assertEquals(ExclusionVerdict.TRIGGER_LOCATED, res.get(0).verdict());
        assertTrue(res.get(0).patchVerified());
        assertEquals("org.assertj:assertj-core", res.get(0).introducingDirectGa());
        assertEquals(List.of("verify"), res.get(0).goalsExecuted());
        assertTrue(res.get(0).evidence().toLowerCase().contains("not a safe fix"));
    }

    @Test
    void exclusionReportsPatchNotEffectiveWhenArtifactRemainsInTree() throws IOException {
        Path project = createAssertjLikePom(tempDir.resolve("excl_noop"));
        BuildRunner shouldNotRun = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                throw new AssertionError("Should not run build when exclusion did not remove artifact from tree!");
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };
        CounterfactualInvestigator.TreeVerifier stillPresent = dir -> treeWithByteBuddy();
        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.ENFORCER_FAILURE, 1, 10, "", "FAKE", "21", List.of("banned"), "", "");
        var diff = diffWithAddedByteBuddy();

        List<ExclusionExperimentResult> res = new CounterfactualInvestigator(shouldNotRun, new PomPatcher(), 5, stillPresent)
                .investigateExclusions(project, pre, brk, diff, List.of("verify"));

        assertEquals(1, res.size());
        assertFalse(res.get(0).patchVerified());
        assertEquals(ExclusionVerdict.PATCH_NOT_EFFECTIVE, res.get(0).verdict());
    }

    @Test
    void exclusionReportsStillFailingWhenBuildFailsAfterArtifactRemoved() throws IOException {
        Path project = createAssertjLikePom(tempDir.resolve("excl_fail"));
        BuildRunner stillFails = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                return new BuildOutcome(label, Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE,
                        1, 100, "mvn verify", "FAKE", "21", List.of("NoClassDefFoundError"), "fail", "fail");
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };
        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.ENFORCER_FAILURE, 1, 10, "", "FAKE", "21", List.of("banned"), "", "");
        var diff = diffWithAddedByteBuddy();

        List<ExclusionExperimentResult> res = new CounterfactualInvestigator(stillFails, new PomPatcher(), 5, d -> treeWithoutByteBuddy())
                .investigateExclusions(project, pre, brk, diff, List.of("verify"));

        assertEquals(1, res.size());
        assertTrue(res.get(0).patchVerified());
        assertEquals(ExclusionVerdict.STILL_FAILING, res.get(0).verdict());
    }

    @Test
    void exclusionDowngradesPassToInconclusiveWithoutTreeVerification() throws IOException {
        Path project = createAssertjLikePom(tempDir.resolve("excl_unverified"));
        BuildRunner passRunner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                return new BuildOutcome(label, Status.PASS, FailureCategory.NONE, 0, 50, "mvn verify", "FAKE", "21", List.of(), "ok", "ok");
            }

            @Override
            public String isolationMode() {
                return "FAKE";
            }
        };
        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "FAKE", "21", List.of(), "", "");
        var brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.ENFORCER_FAILURE, 1, 10, "", "FAKE", "21", List.of("banned"), "", "");

        List<ExclusionExperimentResult> res = new CounterfactualInvestigator(passRunner, new PomPatcher(), 5, null)
                .investigateExclusions(project, pre, brk, diffWithAddedByteBuddy(), List.of("verify"));

        assertEquals(1, res.size());
        assertFalse(res.get(0).patchVerified());
        assertEquals(ExclusionVerdict.INCONCLUSIVE, res.get(0).verdict());
    }

    private DependencyDiff diffWithAddedByteBuddy() {
        var added = new DependencyEntry(
                new ArtifactCoord("net.bytebuddy", "byte-buddy", "1.12.10", "compile", "jar", ""),
                false, 2,
                List.of("org.assertj:assertj-guava", "org.assertj:assertj-core", "net.bytebuddy:byte-buddy")
        );
        return new DependencyDiff("test", 1, 2, List.of(), List.of(added), List.of());
    }

    private DependencyNode treeWithoutByteBuddy() {
        var root = new ArtifactCoord("org.assertj", "assertj-guava", "3.4.1-SNAPSHOT", "compile", "jar", "");
        var core = new DependencyNode(
                new ArtifactCoord("org.assertj", "assertj-core", "3.23.0", "compile", "jar", ""),
                1, List.of("org.assertj:assertj-guava", "org.assertj:assertj-core"), List.of());
        return new DependencyNode(root, 0, List.of("org.assertj:assertj-guava"), List.of(core));
    }

    private DependencyNode treeWithByteBuddy() {
        var root = new ArtifactCoord("org.assertj", "assertj-guava", "3.4.1-SNAPSHOT", "compile", "jar", "");
        var bb = new DependencyNode(
                new ArtifactCoord("net.bytebuddy", "byte-buddy", "1.12.10", "compile", "jar", ""),
                2, List.of("org.assertj:assertj-guava", "org.assertj:assertj-core", "net.bytebuddy:byte-buddy"), List.of());
        var core = new DependencyNode(
                new ArtifactCoord("org.assertj", "assertj-core", "3.23.0", "compile", "jar", ""),
                1, List.of("org.assertj:assertj-guava", "org.assertj:assertj-core"), List.of(bb));
        return new DependencyNode(root, 0, List.of("org.assertj:assertj-guava"), List.of(core));
    }

    private Path createAssertjLikePom(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.assertj</groupId>
                  <artifactId>assertj-guava</artifactId>
                  <version>3.4.1-SNAPSHOT</version>
                  <dependencies>
                    <dependency>
                      <groupId>org.assertj</groupId>
                      <artifactId>assertj-core</artifactId>
                      <version>3.23.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        return dir;
    }

    private DependencyNode treeWith(String snakeVer, String otherVer) {
        var rootCoord = new ArtifactCoord("io.demo", "app", "1.0", "compile", "jar", "");
        var snake = new DependencyNode(
                new ArtifactCoord("org.yaml", "snakeyaml", snakeVer, "compile", "jar", ""),
                1, List.of("io.demo:app", "org.yaml:snakeyaml"), List.of());
        var other = new DependencyNode(
                new ArtifactCoord("com.example", "other", otherVer, "compile", "jar", ""),
                1, List.of("io.demo:app", "com.example:other"), List.of());
        return new DependencyNode(rootCoord, 0, List.of("io.demo:app"), List.of(snake, other));
    }

    private Path createMinimalPomProject(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>io.demo</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>org.yaml</groupId>
                      <artifactId>snakeyaml</artifactId>
                      <version>2.0</version>
                    </dependency>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>other</artifactId>
                      <version>1.1</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        return dir;
    }
}
