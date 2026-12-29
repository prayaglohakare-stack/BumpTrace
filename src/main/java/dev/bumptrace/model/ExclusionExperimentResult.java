package dev.bumptrace.model;

import java.util.List;

/**
 * Result of a controlled transitive dependency exclusion experiment.
 * Reported separately from version-reversion counterfactuals:
 * a TRIGGER_LOCATED pass locates the dependency trigger — it does NOT prove the exclusion is a safe fix.
 */
public record ExclusionExperimentResult(
        String excludedGa,
        String excludedVersion,
        String introducingDirectGa,
        List<String> provenancePath,
        String intervention,
        List<String> goalsExecuted,
        boolean patchVerified,
        String patchVerificationNote,
        BuildOutcome buildOutcome,
        ExclusionVerdict verdict,
        String evidence
) {
    public ExclusionExperimentResult {
        provenancePath = (provenancePath == null) ? List.of() : List.copyOf(provenancePath);
        goalsExecuted = (goalsExecuted == null) ? List.of() : List.copyOf(goalsExecuted);
    }

    public enum ExclusionVerdict {
        TRIGGER_LOCATED,
        STILL_FAILING,
        PATCH_NOT_EFFECTIVE,
        ENVIRONMENT_ERROR,
        INCONCLUSIVE
    }
}
