package dev.bumptrace.model;

import java.util.List;

/**
 * Result of executing a controlled Maven build.
 * Explicitly separates real reproduced build failures from environment/infrastructure errors.
 */
public record BuildOutcome(
        String label,
        Status status,
        FailureCategory failureCategory,
        int exitCode,
        long durationMs,
        String command,
        String isolationMode,
        String javaVersionUsed,
        List<String> signatures,
        String logExcerpt,
        String notes
) {
    public enum Status {
        PASS,
        REPRODUCED_FAILURE,
        ENVIRONMENT_ERROR,
        INCONCLUSIVE
    }

    public enum FailureCategory {
        NONE,
        COMPILATION_FAILURE,
        TEST_FAILURE,
        ENFORCER_FAILURE,
        DEPENDENCY_LOCK_FAILURE,
        DEPENDENCY_RESOLUTION_FAILURE,
        OTHER_BUILD_FAILURE,
        ENVIRONMENT_ERROR
    }
}
