package dev.bumptrace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.BytecodeDiffResult.ApiChange;
import dev.bumptrace.model.BytecodeDiffResult.ChangeType;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;
import dev.bumptrace.model.ReactorDependencySummary.ModuleTreeResult;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.LocalIsolatedBuildRunner;
import dev.bumptrace.runner.ReproducibilityInspector.ReproducibilityInfo;
import dev.bumptrace.service.AnalysisPipeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class Phase11AdversarialValidationTest {

    @Test
    void htmlReportEscapesUntrustedContentAndRendersReproducibilityFingerprints() {
        String xss = "<script>alert('xss')</script><img src=x onerror=\"alert(1)\">";
        EnvironmentStatus env = new EnvironmentStatus(
                "21", "/usr/lib/jvm/java-21-openjdk-amd64", "3.9.12",
                false, false, "not used", "LOCAL_TEMP_COPY", "Linux");
        BuildOutcome pre = new BuildOutcome(
                "pre", Status.PASS, FailureCategory.NONE, 0, 100,
                "mvn " + xss, "LOCAL_TEMP_COPY", "21", List.of(), "ok " + xss, "");
        BuildOutcome brk = new BuildOutcome(
                "brk", Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 200,
                "mvn compile", "LOCAL_TEMP_COPY", "21",
                List.of("sig " + xss), "[ERROR] " + xss, "");
        DependencyChange ch = new DependencyChange(
                "g:" + xss, "g", xss, "", "jar", "1.0", "2.0",
                "compile", "compile", true, 1, 1,
                List.of("root", "g:" + xss), List.of("root", "g:" + xss), ChangeKind.VERSION_CHANGED);
        DependencyDiff diff = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        ReproducibilityInfo repro = new ReproducibilityInfo(
                "SESSION_ISOLATED", "/tmp/bumptrace-m2-session-abc",
                List.of("verify"), true, "0123456789abcdef0123456789abcdef",
                false, "", true, "fedcba9876543210fedcba9876543210",
                false, "", List.of("g:a:[1.0,2.0)" + xss));

        DiagnosticReport report = new DiagnosticReport(
                "1.0", "2026-12-30T00:00:00Z", "0.1.0-SNAPSHOT",
                "case-" + xss, "proj-" + xss, "pre-" + xss, "brk-" + xss,
                env, pre, brk, diff, null, repro, List.of(), List.of(), List.of(),
                "INCONCLUSIVE — " + xss,
                List.of("finding " + xss),
                List.of("limit " + xss)
        );

        String html = new HtmlReportWriter().render(report);
        assertFalse(html.contains("<script>alert('xss')</script>"), "Unescaped script tag in HTML report");
        assertFalse(html.contains("<img src=x onerror="), "Unescaped img onerror in HTML report");
        assertTrue(html.contains("&lt;script&gt;alert(&#39;xss&#39;)&lt;/script&gt;"));
        assertTrue(html.contains("Reproducibility fingerprints"));
        assertTrue(html.contains("SESSION_ISOLATED"));
        assertTrue(html.contains("present (sha256:0123456789ab)"));
        assertTrue(html.contains("present (sha256:fedcba987654)"));
        assertTrue(html.contains("Dynamic version ranges:"));
    }

    @Test
    void htmlReportHandlesNullAndPartialFieldsWithoutThrowing() {
        DependencyChange nullScopeChange = new DependencyChange(
                "g:a", "g", "a", "", "jar", "1.0", "2.0",
                null, null, true, 1, 1,
                List.of("root", "g:a"), List.of("root", "g:a"), ChangeKind.VERSION_CHANGED);
        BytecodeDiffResult nullTypeDiff = new BytecodeDiffResult(
                "g:a", "1.0", "2.0", "ANALYZED", "note", 1, 1,
                1, List.of(new ApiChange(null, "com.example.A", "m", "()V", "void com.example.A.m()")),
                0, List.of(), 0, 0);
        BuildOutcome partialBuild = new BuildOutcome(
                "brk", Status.REPRODUCED_FAILURE, null, 1, 50,
                "mvn test", "LOCAL_TEMP_COPY", null, null, null, null);
        DiagnosticReport report = new DiagnosticReport(
                "1.0", null, null, null, null, null, null,
                null, null, partialBuild,
                new DependencyDiff("test", 1, 1, List.of(nullScopeChange), List.of(), List.of()),
                null, null, List.of(nullTypeDiff), List.of(), List.of(),
                null, null, null
        );

        String html = assertDoesNotThrow(() -> new HtmlReportWriter().render(report));
        assertTrue(html.contains("UNAVAILABLE"));
        assertTrue(html.contains("UNKNOWN"));
    }

    @Test
    void historicalBenchmarkReportsRemainValidSchemaV1AndRenderCleanly() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path examplesDir = Path.of("examples");
        assertTrue(Files.isDirectory(examplesDir), "examples/ directory must exist");
        List<Path> reportFiles;
        try (Stream<Path> s = Files.walk(examplesDir, 2)) {
            reportFiles = s.filter(p -> p.getFileName().toString().equals("report.json")).sorted().toList();
        }
        assertTrue(reportFiles.size() >= 8, "Expected at least 8 historical benchmark reports, found " + reportFiles.size());

        HtmlReportWriter htmlWriter = new HtmlReportWriter();
        for (Path reportFile : reportFiles) {
            JsonNode root = mapper.readTree(reportFile.toFile());
            assertEquals("1.0", root.path("schemaVersion").asText(), "Schema version mismatch in " + reportFile);
            for (String required : List.of("caseId", "projectName", "preBuild", "breakingBuild", "dependencyDiff", "summaryVerdict")) {
                assertTrue(root.has(required) && !root.get(required).isNull(),
                        "Missing required field '" + required + "' in " + reportFile);
            }
            DiagnosticReport parsed = mapper.treeToValue(root, DiagnosticReport.class);
            String rendered = assertDoesNotThrow(() -> htmlWriter.render(parsed),
                    "HtmlReportWriter failed on historical report " + reportFile);
            assertTrue(rendered.contains("<!DOCTYPE html>"));
        }
    }

    @Test
    void isolatedSessionRepoWarningsAndLimitationsDoNotClaimSharedM2(@TempDir Path tmp) throws Exception {
        // Create a real local Maven repo dir with session prefix; use an explicit stub Maven binary so no network is hit
        Path pre = Files.createDirectories(tmp.resolve("pre"));
        Path brk = Files.createDirectories(tmp.resolve("brk"));
        Path sessionRepo = Files.createDirectories(tmp.resolve("bumptrace-m2-session-test"));
        Files.writeString(pre.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>app</artifactId><version>1.0</version>"
                        + "<dependencies><dependency><groupId>com.example</groupId><artifactId>lib</artifactId><version>1.0-SNAPSHOT</version></dependency></dependencies></project>");
        Files.writeString(brk.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>app</artifactId><version>1.0</version>"
                        + "<dependencies><dependency><groupId>com.example</groupId><artifactId>lib</artifactId><version>2.0-SNAPSHOT</version></dependency></dependencies></project>");

        Path fakeMvn = tmp.resolve("fake-mvn.sh");
        Files.writeString(fakeMvn, """
                #!/usr/bin/env bash
                OUT=""
                for a in "$@"; do
                  case "$a" in -DoutputFile=*) OUT="${a#-DoutputFile=}" ;; esac
                done
                if [ -n "$OUT" ]; then
                  mkdir -p "$(dirname "$OUT")"
                  if grep -q "2.0-SNAPSHOT" pom.xml 2>/dev/null; then
                    printf 'g:app:jar:1.0\\n\\- com.example:lib:jar:2.0-SNAPSHOT:compile\\n' > "$OUT"
                  else
                    printf 'g:app:jar:1.0\\n\\- com.example:lib:jar:1.0-SNAPSHOT:compile\\n' > "$OUT"
                  fi
                fi
                exit 0
                """);
        fakeMvn.toFile().setExecutable(true);

        MavenTreeResolver resolver = new MavenTreeResolver(sessionRepo, fakeMvn.toString(), null, true, 15, sessionRepo);
        BuildRunner stubRunner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals) {
                return runBuild(label, projectDir, mavenGoals, null);
            }
            @Override
            public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals, Consumer<String> logListener) {
                return new BuildOutcome(label, Status.PASS, FailureCategory.NONE, 0, 10, "mvn", isolationMode(), "21", List.of(), "", "");
            }
            @Override
            public String isolationMode() {
                return "LOCAL_TEMP_COPY";
            }
        };

        AnalysisPipeline pipeline = new AnalysisPipeline(
                resolver, new DependencyDiffer(), new BytecodeApiDiffer(), stubRunner, 1, null, 2);
        DiagnosticReport report = pipeline.run(
                "case-iso", "app", "pre", "brk", pre, brk, List.of("install"), 0);

        String allFindings = String.join("\n", report.keyFindings());
        String allLimitations = String.join("\n", report.limitations());
        assertTrue(allFindings.contains("SESSION_ISOLATED"), "Expected SESSION_ISOLATED in findings: " + allFindings);
        assertFalse(allFindings.contains("shared ~/.m2/repository"),
                "SESSION_ISOLATED findings must not claim writes to shared ~/.m2/repository: " + allFindings);
        assertFalse(allLimitations.contains("sharing ~/.m2/repository"),
                "SESSION_ISOLATED limitations must not claim sharing ~/.m2/repository: " + allLimitations);

        // Verify JSON round-trip preserves reproducibility block and schema v1.0
        String json = new JsonReportWriter().toJson(report);
        JsonNode node = new ObjectMapper().readTree(json);
        assertEquals("1.0", node.path("schemaVersion").asText());
        assertEquals("SESSION_ISOLATED", node.path("reproducibility").path("repositoryMode").asText());
    }
}
