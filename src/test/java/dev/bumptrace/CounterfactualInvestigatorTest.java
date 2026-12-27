package dev.bumptrace;

import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.experiment.PomPatcher;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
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
    void confirmsCauseOnlyWhenRevertingCandidateRestoresPass() throws IOException {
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

        List<ExperimentResult> results = new CounterfactualInvestigator(fakeRunner, new PomPatcher(), 5)
                .investigate(project, pre, brk, diff, List.of("test-compile"));

        assertEquals(2, results.size());
        assertEquals(Verdict.CONFIRMED_CAUSE, results.get(0).verdict());
        assertEquals(Verdict.NO_EFFECT, results.get(1).verdict());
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
