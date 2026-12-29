package dev.bumptrace;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.experiment.PomPatcher;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.Verdict;
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
import dev.bumptrace.model.ReactorDependencySummary.ModuleTreeResult;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.FailureClassifier;
import dev.bumptrace.service.AnalysisPipeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class Phase10aHardeningTest {

    @TempDir
    Path tempDir;

    private static BuildOutcome passPre() {
        return new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "mvn verify", "TEST", "21", List.of(), "", "");
    }

    private static BuildOutcome failBrk() {
        return new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.TEST_FAILURE, 1, 10, "mvn verify", "TEST", "21", List.of("err"), "", "");
    }

    @Test
    void missingPrePatchModuleTreeForcesInconclusiveInsteadOfSkippingSideEffectCheck() throws Exception {
        Path root = tempDir.resolve("p10-pre-gap");
        Files.createDirectories(root.resolve("mod-a"));
        Files.createDirectories(root.resolve("mod-b"));
        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p10</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <properties><slf4j.ver>2.0.4</slf4j.ver></properties>
                  <modules><module>mod-a</module><module>mod-b</module></modules>
                </project>
                """);
        String child = """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p10</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>%s</artifactId>
                  <dependencies><dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>${slf4j.ver}</version></dependency></dependencies>
                </project>
                """;
        Files.writeString(root.resolve("mod-a/pom.xml"), child.formatted("mod-a"));
        Files.writeString(root.resolve("mod-b/pom.xml"), child.formatted("mod-b"));

        DependencyChange ch = new DependencyChange("org.slf4j:slf4j-api", "org.slf4j", "slf4j-api", "", "jar",
                "1.7.36", "2.0.4", "compile", "compile", true, 1, 1,
                List.of("dev.p10:mod-a", "org.slf4j:slf4j-api"),
                List.of("dev.p10:mod-a", "org.slf4j:slf4j-api"), ChangeKind.VERSION_CHANGED);
        DependencyDiff d = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        ReactorDependencySummary summary = new ReactorDependencySummary("dev.p10:root", 2, 1, 1, 1, true, List.of(
                new ModuleDependencyDiff("dev.p10:mod-a", "dev.p10:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, d, ""),
                new ModuleDependencyDiff("dev.p10:mod-b", "dev.p10:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.FAILED, null, "pre failed")
        ));

        DependencyNode preA = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p10:mod-a:jar:1.0", "\\- org.slf4j:slf4j-api:jar:2.0.4:compile"));
        ReactorTreeResult prePatch = new ReactorTreeResult("dev.p10:root", List.of(
                new ModuleTreeResult("dev.p10:mod-a", "dev.p10:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, preA, ""),
                new ModuleTreeResult("dev.p10:mod-b", "dev.p10:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.FAILED, null, "pre failed")
        ));

        DependencyNode postA = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p10:mod-a:jar:1.0", "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        DependencyNode postB = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p10:mod-b:jar:1.0", "+- org.slf4j:slf4j-api:jar:1.7.36:compile", "\\- com.example:sneaky:jar:9.9:compile"));

        BuildRunner pass = new BuildRunner() {
            @Override public BuildOutcome runBuild(String l, Path p, List<String> g) { return passPre(); }
            @Override public BuildOutcome runBuild(String l, Path p, List<String> g, Consumer<String> c) { return passPre(); }
            @Override public String isolationMode() { return "TEST"; }
        };

        CounterfactualInvestigator inv = new CounterfactualInvestigator(pass, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("dev.p10:root", List.of(
                        new ModuleTreeResult("dev.p10:mod-a", "dev.p10:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, postA, ""),
                        new ModuleTreeResult("dev.p10:mod-b", "dev.p10:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, postB, "")
                )), null, 2);

        ExperimentResult r = inv.investigate(root, passPre(), failBrk(), d, summary, prePatch, List.of("verify")).get(0);
        assertEquals(Verdict.INCONCLUSIVE, r.verdict());
        assertFalse(r.patchVerified());
        assertTrue(r.patchVerificationNote().contains("dev.p10:mod-b"), r.patchVerificationNote());
    }

    @Test
    void repeatAttemptRunsInFreshWorkspaceSoStaleFilesCannotMaskFailure() throws Exception {
        Path proj = tempDir.resolve("p10-fresh");
        Files.createDirectories(proj);
        Files.writeString(proj.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>a</artifactId><version>1.0</version>"
                        + "<dependencies><dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>2.0.4</version></dependency></dependencies></project>");

        AtomicInteger calls = new AtomicInteger();
        BuildRunner stateful = new BuildRunner() {
            @Override public BuildOutcome runBuild(String l, Path p, List<String> g) { return runBuild(l, p, g, null); }
            @Override
            public BuildOutcome runBuild(String l, Path p, List<String> g, Consumer<String> c) {
                int n = calls.incrementAndGet();
                Path sentinel = p.resolve("state.marker");
                if (n == 1) {
                    try { Files.writeString(sentinel, "created-in-attempt-1"); } catch (IOException ignored) {}
                    return new BuildOutcome(l, Status.PASS, FailureCategory.NONE, 0, 5, "mvn verify", "TEST", "21", List.of(), "", "ok");
                }
                // Attempt 2 passes ONLY if attempt 1's workspace state leaked into attempt 2.
                if (Files.exists(sentinel)) {
                    return new BuildOutcome(l, Status.PASS, FailureCategory.NONE, 0, 5, "mvn verify", "TEST", "21", List.of(), "", "leaked");
                }
                return new BuildOutcome(l, Status.REPRODUCED_FAILURE, FailureCategory.TEST_FAILURE, 1, 5, "mvn verify", "TEST", "21", List.of("err"), "", "fresh");
            }
            @Override public String isolationMode() { return "TEST"; }
        };

        DependencyNode reverted = MavenTreeResolver.parseDependencyTreeText(List.of("g:a:jar:1.0", "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        CounterfactualInvestigator inv = new CounterfactualInvestigator(stateful, new PomPatcher(), 5, dir -> reverted, null, 2);
        DependencyChange ch = new DependencyChange("org.slf4j:slf4j-api", "org.slf4j", "slf4j-api", "", "jar",
                "1.7.36", "2.0.4", "compile", "compile", true, 1, 1,
                List.of("g:a", "org.slf4j:slf4j-api"), List.of("g:a", "org.slf4j:slf4j-api"), ChangeKind.VERSION_CHANGED);
        DependencyDiff diff = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());

        ExperimentResult r = inv.investigate(proj, passPre(), failBrk(), diff, List.of("verify")).get(0);
        assertEquals(Verdict.INCONCLUSIVE, r.verdict());
        assertEquals(2, r.attemptsRun());
        assertEquals(1, r.attemptsPassed());
        assertEquals(1, r.attemptsFailed());
        assertFalse(r.consistent());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void pipelineDowngradesFlakyBreakingAndBaselineBuildsToInconclusive() throws Exception {
        Path pre = tempDir.resolve("flaky-pre");
        Path brk = tempDir.resolve("flaky-brk");
        Files.createDirectories(pre);
        Files.createDirectories(brk);
        Files.writeString(pre.resolve("pom.xml"), "<project><groupId>g</groupId><artifactId>a</artifactId><version>1.0</version></project>");
        Files.writeString(brk.resolve("pom.xml"), "<project><groupId>g</groupId><artifactId>a</artifactId><version>1.0</version></project>");

        Path fakeMvn = tempDir.resolve("fake-mvn.sh");
        Files.writeString(fakeMvn, """
                #!/bin/sh
                for arg in "$@"; do
                  case "$arg" in
                    -DoutputFile=*) OUT="${arg#-DoutputFile=}" ;;
                  esac
                done
                printf "g:a:jar:1.0\\n" > "$OUT"
                """);
        fakeMvn.toFile().setExecutable(true);
        MavenTreeResolver resolver = new MavenTreeResolver(tempDir.resolve("m2"), fakeMvn.toString(), null, true, 10);

        AtomicInteger brkCalls = new AtomicInteger();
        BuildRunner flakyBrkRunner = new BuildRunner() {
            @Override public BuildOutcome runBuild(String l, Path p, List<String> g) { return runBuild(l, p, g, null); }
            @Override public BuildOutcome runBuild(String l, Path p, List<String> g, Consumer<String> c) {
                if (l.startsWith("pre-update")) return passPre();
                return brkCalls.incrementAndGet() == 1 ? failBrk() : passPre();
            }
            @Override public String isolationMode() { return "TEST"; }
        };

        var report = new AnalysisPipeline(resolver, new DependencyDiffer(), new BytecodeApiDiffer(), flakyBrkRunner, 3, null, 2)
                .run("c1", "proj", "pre", "brk", pre, brk, List.of("install"), 1);
        assertEquals(Status.INCONCLUSIVE, report.breakingBuild().status());
        assertTrue(report.experiments().isEmpty());
        assertTrue(report.keyFindings().stream().anyMatch(f -> f.contains("install")));
        String json = new JsonReportWriter().toJson(report);
        assertTrue(json.contains("\"schemaVersion\" : \"1.0\""));
    }

    @Test
    void failureClassifierHandlesTransientTransportAndConservativeOom() {
        FailureClassifier fc = new FailureClassifier();

        for (String msg : List.of(
                "[ERROR] Could not transfer artifact org.x:y:1.0 from central: Read timed out",
                "[ERROR] java.net.SocketTimeoutException: connect timed out",
                "[ERROR] javax.net.ssl.SSLHandshakeException: PKIX path",
                "[ERROR] Failed to transfer: status code: 503",
                "[ERROR] 504 Gateway Timeout")) {
            var c = fc.classify(1, false, msg);
            assertEquals(Status.ENVIRONMENT_ERROR, c.status(), "Expected ENVIRONMENT_ERROR for: " + msg);
        }

        var testOom = fc.classify(1, false,
                "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test\njava.lang.OutOfMemoryError: Java heap space");
        assertEquals(Status.REPRODUCED_FAILURE, testOom.status());
        assertEquals(FailureCategory.TEST_FAILURE, testOom.category());

        var ambigOom = fc.classify(1, false, "[ERROR] java.lang.OutOfMemoryError: Metaspace");
        assertEquals(Status.INCONCLUSIVE, ambigOom.status());
    }

    @Test
    void structuredRepeatFieldsSerializeToJsonAndHtml() throws Exception {
        ExperimentResult er = new ExperimentResult(
                "org.slf4j:slf4j-api", "1.7.36", "2.0.4", true, "Pinned",
                List.of("verify"), true, "Verified",
                passPre(), Verdict.CONFIRMED_CAUSE, "ev",
                1, 1, 0, true);
        var report = new ExperimentResult.DiagnosticReport(
                "1.0", "2026-12-29T00:00:00Z", "0.1.0-SNAPSHOT", "id", "proj", "pre", "brk",
                new ExperimentResult.EnvironmentStatus("21", "/jdk", "3.9", false, false, "no", "LOCAL", "Linux"),
                passPre(), failBrk(),
                new DependencyDiff("t", 1, 1, List.of(), List.of(), List.of()),
                List.of(), List.of(er), List.of(), "CONFIRMED_CAUSE", List.of(), List.of());
        String json = new JsonReportWriter().toJson(report);
        assertTrue(json.contains("\"attemptsRun\" : 1"));
        assertTrue(json.contains("\"attemptsPassed\" : 1"));
        assertTrue(json.contains("\"attemptsFailed\" : 0"));
        assertTrue(json.contains("\"consistent\" : true"));
        String html = new HtmlReportWriter().render(report);
        assertTrue(html.contains("1/1 consistent"));
        assertTrue(html.contains("warning: &lt;2"));
    }
}
