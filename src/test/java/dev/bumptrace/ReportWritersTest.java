package dev.bumptrace;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.BytecodeDiffResult.RelocatedClass;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.ExclusionExperimentResult;
import dev.bumptrace.model.ExclusionExperimentResult.ExclusionVerdict;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import dev.bumptrace.service.AnalysisPipeline;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReportWritersTest {

    @Test
    void serializesJsonEscapesHtmlAndRendersDynamicEditorialReport() throws IOException {
        var env = new EnvironmentStatus("21", "/usr/lib/jvm/java-21", "Apache Maven 3.9.12",
                true, false, "Socket permission denied", "LOCAL_ISOLATED_TEMP_COPY", "Linux");
        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 120,
                "mvn verify", "LOCAL_ISOLATED_TEMP_COPY", "21", List.of(), "ok", "ok");
        var brk = new BuildOutcome("breaking", Status.REPRODUCED_FAILURE, FailureCategory.ENFORCER_FAILURE, 1, 140,
                "mvn verify", "LOCAL_ISOLATED_TEMP_COPY", "21",
                List.of("error: <script>alert(1)</script>"), "[ERROR] <script>boom</script>", "failed");
        var addedEntry = new DependencyEntry(
                new ArtifactCoord("net.bytebuddy", "byte-buddy", "1.12.10", "compile", "jar", ""),
                false, 2,
                List.of("org.example:sample-app", "org.example:core-lib", "net.bytebuddy:byte-buddy")
        );
        var diff = new DependencyDiff("test", 16, 17, List.of(), List.of(addedEntry), List.of());
        var bc = new BytecodeDiffResult(
                "org.example:core-lib", "3.22.0", "3.23.0", "ANALYZED",
                "Inspected", 2985, 737, 0, List.of(), 1,
                List.of(new RelocatedClass(
                        "org.example.internal.bytebuddy.ByteBuddy",
                        "net.bytebuddy.ByteBuddy",
                        "net.bytebuddy:byte-buddy", "1.12.10", true))
        );
        var excl = new ExclusionExperimentResult(
                "net.bytebuddy:byte-buddy", "1.12.10", "org.example:core-lib",
                List.of("org.example:sample-app", "org.example:core-lib", "net.bytebuddy:byte-buddy"),
                "Added <exclusion> net.bytebuddy:byte-buddy under direct <dependency> org.example:core-lib",
                List.of("verify"), true, "Verified resolved tree: net.bytebuddy:byte-buddy is absent after exclusion.",
                pre, ExclusionVerdict.TRIGGER_LOCATED,
                "Trigger located (not a safe fix): excluding net.bytebuddy:byte-buddy passed verify."
        );
        List<String> findings = AnalysisPipeline.buildFindings(pre, brk, diff, List.of(bc), List.of(), List.of(excl));
        var report = new DiagnosticReport(
                "1.0", "2026-12-29T06:00:00Z", "0.1.0-SNAPSHOT",
                "case-1", "demo-proj", "abc", "def", env, pre, brk,
                diff, List.of(bc), List.of(), List.of(excl), "REPRODUCED", findings, List.of("Limitation 1")
        );

        assertTrue(findings.stream().anyMatch(f ->
                f.contains("net.bytebuddy:byte-buddy:1.12.10") && f.contains("org.example:sample-app -> org.example:core-lib -> net.bytebuddy:byte-buddy")));
        assertTrue(findings.stream().anyMatch(f ->
                f.contains("0 unmatched signature(s)") && f.contains("1 relocated/unshaded class(es)")));
        assertTrue(findings.stream().anyMatch(f ->
                f.contains("Exclusion experiment") && f.contains("TRIGGER_LOCATED") && f.contains("NOT a safe fix")));

        // JSON schema compatibility + round-trip deserialization
        String json = new JsonReportWriter().toJson(report);
        assertTrue(json.contains("\"schemaVersion\" : \"1.0\""));
        assertTrue(json.contains("\"caseId\" : \"case-1\""));
        assertTrue(json.contains("\"totalRelocatedClasses\" : 1"));
        assertTrue(json.contains("\"exclusionExperiments\""));
        assertTrue(json.contains("\"TRIGGER_LOCATED\""));
        DiagnosticReport roundTrip = new ObjectMapper().readValue(json, DiagnosticReport.class);
        assertEquals("case-1", roundTrip.caseId());
        assertEquals(1, roundTrip.exclusionExperiments().size());

        // Redesigned HTML report structure, dynamic provenance, escaping & responsive guards
        String html = new HtmlReportWriter().render(report);
        assertTrue(html.contains("demo-proj"));
        assertTrue(html.contains("BREAKING UPDATE REPRODUCED"));
        assertTrue(html.contains("org.example:sample-app"));
        assertTrue(html.contains("org.example:core-lib"));
        assertTrue(html.contains("Maven Enforcer failure"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>alert(1)</script>"));
        assertTrue(html.contains("0 changed / +1 / -0"));
        assertTrue(html.contains("Added transitive exclusion experiments"));
        assertTrue(html.contains("TRIGGER_LOCATED (not a safe fix)"));
        assertTrue(html.contains("Unmatched signatures"));
        assertTrue(html.contains("Relocated / unshaded"));
        assertTrue(html.contains("details class=\"evidence-item\""));
        assertTrue(html.contains("class=\"table-wrap\""));
        assertTrue(html.contains("name=\"viewport\""));
        assertTrue(html.contains("prefers-reduced-motion: reduce"));
        // Must not hardcode assertj-guava benchmark names for a different project
        assertFalse(html.contains("assertj-guava"));
    }

    @Test
    void handlesEmptyAndNullFieldsGracefullyWithoutNpe() {
        var emptyReport = new DiagnosticReport(
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null
        );
        String html = new HtmlReportWriter().render(emptyReport);
        assertTrue(html.contains("ANALYSIS INCONCLUSIVE"));
        assertTrue(html.contains("No dependency version, scope, or membership differences"));
        assertTrue(html.contains("No version-reversion experiments were executed"));
        assertTrue(html.contains("No transitive exclusion experiments were executed"));
        assertTrue(html.contains("No changed dependency JAR pairs were inspected"));
        assertTrue(html.contains("No limitations were recorded"));
    }

    @Test
    void rendersDistinctStatusHeadlinesForEnvironmentBaselineAndPassingReports() {
        var pass = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 50, "mvn verify", "LOCAL", "21", List.of(), "", "");
        var envErr = new BuildOutcome("brk", Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR, -1, 10, "mvn verify", "DOCKER", "21", List.of("SOCKET"), "", "");
        var fail = new BuildOutcome("pre", Status.REPRODUCED_FAILURE, FailureCategory.TEST_FAILURE, 1, 90, "mvn verify", "LOCAL", "21", List.of(), "", "");
        var diff = new DependencyDiff("test", 1, 1, List.of(), List.of(), List.of());

        var envReport = new DiagnosticReport("1.0", "now", "0.1.0", "c1", "p1", "a", "b",
                null, pass, envErr, diff, List.of(), List.of(), List.of(), "ENV", List.of(), List.of());
        assertTrue(new HtmlReportWriter().render(envReport).contains("ENVIRONMENT ERROR"));

        var baseFailReport = new DiagnosticReport("1.0", "now", "0.1.0", "c2", "p2", "a", "b",
                null, fail, fail, diff, List.of(), List.of(), List.of(), "INC", List.of(), List.of());
        assertTrue(new HtmlReportWriter().render(baseFailReport).contains("BASELINE DID NOT PASS"));

        var noFailReport = new DiagnosticReport("1.0", "now", "0.1.0", "c3", "p3", "a", "b",
                null, pass, pass, diff, List.of(), List.of(), List.of(), "PASS", List.of(), List.of());
        assertTrue(new HtmlReportWriter().render(noFailReport).contains("NO BREAKING FAILURE REPRODUCED"));
    }
}
