package dev.bumptrace.server;

import java.util.List;

/**
 * Persistent metadata record for a local BumpTrace analysis job.
 * Zero fake progress percentages — reports real lifecycle states and timestamps only.
 */
public record JobRecord(
        String jobId,
        String sourceMode,
        String projectName,
        String preRef,
        String breakingRef,
        String repoUrl,
        List<String> goals,
        long timeoutSeconds,
        boolean useDocker,
        boolean offline,
        String javaHome,
        JobStatus status,
        String stageMessage,
        String createdAt,
        String updatedAt,
        String completedAt,
        String summaryVerdict,
        String errorMessage,
        boolean hasJsonReport,
        boolean hasHtmlReport
) {
    public enum JobStatus {
        QUEUED,
        VALIDATING,
        PREPARING_WORKSPACES,
        RUNNING_ANALYSIS,
        SUCCEEDED,
        FAILED,
        ENVIRONMENT_ERROR
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isTerminal() {
        return status == JobStatus.SUCCEEDED
                || status == JobStatus.FAILED
                || status == JobStatus.ENVIRONMENT_ERROR;
    }
}
