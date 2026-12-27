package dev.bumptrace;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReportWritersTest {

    @Test
    void serializesJsonAndEscapesHtmlSafely() throws IOException {
        var env = new EnvironmentStatus("21", "/usr/lib/jvm/java-21", "Maven 3.9.12",
                true, false, "Socket permission denied", "LOCAL_ISOLATED_TEMP_COPY", "Linux");
        var pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 120,
                "mvn test-compile", "LOCAL_ISOLATED_TEMP_COPY", "21", List.of(), "ok", "ok");
        var brk = new BuildOutcome("breaking", Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 140,
                "mvn test-compile", "LOCAL_ISOLATED_TEMP_COPY", "21",
                List.of("error: <script>alert(1)</script>"), "[ERROR] <script>boom</script>", "failed");
        var report = new DiagnosticReport(
                "1.0", "2026-12-27T10:00:00Z", "0.1.0-SNAPSHOT",
                "case-1", "demo-proj", "abc", "def", env, pre, brk,
                new DependencyDiff("test", 1, 1, List.of(), List.of(), List.of()),
                List.of(), List.of(), "CONFIRMED_CAUSE", List.of("Finding 1"), List.of("Limitation 1")
        );

        String json = new JsonReportWriter().toJson(report);
        assertTrue(json.contains("\"caseId\" : \"case-1\""));
        assertTrue(json.contains("\"REPRODUCED_FAILURE\""));

        String html = new HtmlReportWriter().render(report);
        assertTrue(html.contains("demo-proj"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>alert(1)</script>"));
    }
}
