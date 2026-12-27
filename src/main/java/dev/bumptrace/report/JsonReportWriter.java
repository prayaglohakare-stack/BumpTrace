package dev.bumptrace.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Serializes a DiagnosticReport to formatted JSON.
 */
public final class JsonReportWriter {

    private final ObjectMapper mapper;

    public JsonReportWriter() {
        this.mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    public void write(DiagnosticReport report, Path outputFile) throws IOException {
        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }
        mapper.writeValue(outputFile.toFile(), report);
    }

    public String toJson(DiagnosticReport report) throws IOException {
        return mapper.writeValueAsString(report);
    }
}
