package dev.bumptrace;

import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.BytecodeDiffResult.RelocatedClass;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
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
    void serializesJsonEscapesHtmlAndSurfacesAddedTransitiveAndRelocatedClasses() throws IOException {
        var env = new EnvironmentStatus("21", "/usr/lib/jvm/java-21", "Apache Maven 3.9.12",
                true, false, "Socket permission denied", "LOCAL_ISOLATED_TEMP_COPY", "Linux");
        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 120,
                "mvn test-compile", "LOCAL_ISOLATED_TEMP_COPY", "21", List.of(), "ok", "ok");
        var brk = new BuildOutcome("breaking", Status.REPRODUCED_FAILURE, FailureCategory.ENFORCER_FAILURE, 1, 140,
                "mvn test-compile", "LOCAL_ISOLATED_TEMP_COPY", "21",
                List.of("error: <script>alert(1)</script>"), "[ERROR] <script>boom</script>", "failed");
        var addedEntry = new DependencyEntry(
                new ArtifactCoord("net.bytebuddy", "byte-buddy", "1.12.10", "compile", "jar", ""),
                false, 2,
                List.of("org.assertj:assertj-guava", "org.assertj:assertj-core", "net.bytebuddy:byte-buddy")
        );
        var diff = new DependencyDiff("test", 16, 17, List.of(), List.of(addedEntry), List.of());
        var bc = new BytecodeDiffResult(
                "org.assertj:assertj-core", "3.22.0", "3.23.0", "ANALYZED",
                "Inspected", 2985, 737, 0, List.of(), 1,
                List.of(new RelocatedClass(
                        "org.assertj.core.internal.bytebuddy.ByteBuddy",
                        "net.bytebuddy.ByteBuddy",
                        "net.bytebuddy:byte-buddy", "1.12.10", true))
        );
        List<String> findings = AnalysisPipeline.buildFindings(pre, brk, diff, List.of(bc), List.of());
        var report = new DiagnosticReport(
                "1.0", "2026-12-29T06:00:00Z", "0.1.0-SNAPSHOT",
                "case-1", "demo-proj", "abc", "def", env, pre, brk,
                diff, List.of(bc), List.of(), "CONFIRMED_CAUSE", findings, List.of("Limitation 1")
        );

        assertTrue(findings.stream().anyMatch(f ->
                f.contains("net.bytebuddy:byte-buddy:1.12.10") && f.contains("org.assertj:assertj-guava -> org.assertj:assertj-core -> net.bytebuddy:byte-buddy")));
        assertTrue(findings.stream().anyMatch(f ->
                f.contains("0 unmatched removed public/protected API symbol(s)") && f.contains("1 relocated/unshaded class(es)")));

        String json = new JsonReportWriter().toJson(report);
        assertTrue(json.contains("\"caseId\" : \"case-1\""));
        assertTrue(json.contains("\"totalRelocatedClasses\" : 1"));

        String html = new HtmlReportWriter().render(report);
        assertTrue(html.contains("demo-proj"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>alert(1)</script>"));
        assertTrue(html.contains("0 changed / +1 / -0"));
        assertTrue(html.contains("1 relocated/unshaded class(es) reported separately"));
        assertTrue(html.contains("Relocated / Unshaded Classes Matched in Companion JARs"));
    }
}
