package dev.bumptrace.model;

import dev.bumptrace.runner.ReproducibilityInspector.ReproducibilityInfo;

import java.util.List;

/**
 * Result of a single controlled counterfactual experiment (reverting one dependency change).
 */
public record ExperimentResult(
        String candidateGa,
        String testedVersion,
        String originalBreakingVersion,
        boolean direct,
        String intervention,
        List<String> goalsExecuted,
        boolean patchVerified,
        String patchVerificationNote,
        BuildOutcome buildOutcome,
        Verdict verdict,
        String evidence,
        int attemptsRun,
        int attemptsPassed,
        int attemptsFailed,
        boolean consistent
) {
    public ExperimentResult {
        goalsExecuted = (goalsExecuted == null) ? List.of() : List.copyOf(goalsExecuted);
    }

    /**
     * Backward-compatible constructor defaulting structured repeat fields when omitted by legacy callers.
     */
    public ExperimentResult(
            String candidateGa,
            String testedVersion,
            String originalBreakingVersion,
            boolean direct,
            String intervention,
            List<String> goalsExecuted,
            boolean patchVerified,
            String patchVerificationNote,
            BuildOutcome buildOutcome,
            Verdict verdict,
            String evidence
    ) {
        this(candidateGa, testedVersion, originalBreakingVersion, direct, intervention, goalsExecuted,
                patchVerified, patchVerificationNote, buildOutcome, verdict, evidence,
                0, 0, 0, false);
    }

    public enum Verdict {
        CONFIRMED_CAUSE,
        FAILURE_SIGNATURE_CHANGED,
        NO_EFFECT,
        PATCH_NOT_EFFECTIVE,
        ENVIRONMENT_ERROR,
        INCONCLUSIVE
    }

    public record EnvironmentStatus(
            String javaVersion,
            String javaHome,
            String mavenVersion,
            boolean dockerCliAvailable,
            boolean dockerDaemonAccessible,
            String dockerNote,
            String activeIsolationMode,
            String osInfo
    ) {}

    public record DiagnosticReport(
            String schemaVersion,
            String generatedAt,
            String toolVersion,
            String caseId,
            String projectName,
            String preRef,
            String breakingRef,
            EnvironmentStatus environment,
            BuildOutcome preBuild,
            BuildOutcome breakingBuild,
            DependencyDiff dependencyDiff,
            ReactorDependencySummary reactorDependencySummary,
            ReproducibilityInfo reproducibility,
            List<BytecodeDiffResult> bytecodeDiffs,
            List<ExperimentResult> experiments,
            List<ExclusionExperimentResult> exclusionExperiments,
            String summaryVerdict,
            List<String> keyFindings,
            List<String> limitations
    ) {
        public DiagnosticReport {
            exclusionExperiments = (exclusionExperiments == null) ? List.of() : List.copyOf(exclusionExperiments);
        }

        public DiagnosticReport(
                String schemaVersion,
                String generatedAt,
                String toolVersion,
                String caseId,
                String projectName,
                String preRef,
                String breakingRef,
                EnvironmentStatus environment,
                BuildOutcome preBuild,
                BuildOutcome breakingBuild,
                DependencyDiff dependencyDiff,
                ReactorDependencySummary reactorDependencySummary,
                List<BytecodeDiffResult> bytecodeDiffs,
                List<ExperimentResult> experiments,
                List<ExclusionExperimentResult> exclusionExperiments,
                String summaryVerdict,
                List<String> keyFindings,
                List<String> limitations
        ) {
            this(schemaVersion, generatedAt, toolVersion, caseId, projectName, preRef, breakingRef,
                    environment, preBuild, breakingBuild, dependencyDiff, reactorDependencySummary, null,
                    bytecodeDiffs, experiments, exclusionExperiments, summaryVerdict, keyFindings, limitations);
        }

        public DiagnosticReport(
                String schemaVersion,
                String generatedAt,
                String toolVersion,
                String caseId,
                String projectName,
                String preRef,
                String breakingRef,
                EnvironmentStatus environment,
                BuildOutcome preBuild,
                BuildOutcome breakingBuild,
                DependencyDiff dependencyDiff,
                List<BytecodeDiffResult> bytecodeDiffs,
                List<ExperimentResult> experiments,
                List<ExclusionExperimentResult> exclusionExperiments,
                String summaryVerdict,
                List<String> keyFindings,
                List<String> limitations
        ) {
            this(schemaVersion, generatedAt, toolVersion, caseId, projectName, preRef, breakingRef,
                    environment, preBuild, breakingBuild, dependencyDiff, null, null, bytecodeDiffs, experiments,
                    exclusionExperiments, summaryVerdict, keyFindings, limitations);
        }

        public DiagnosticReport(
                String schemaVersion,
                String generatedAt,
                String toolVersion,
                String caseId,
                String projectName,
                String preRef,
                String breakingRef,
                EnvironmentStatus environment,
                BuildOutcome preBuild,
                BuildOutcome breakingBuild,
                DependencyDiff dependencyDiff,
                List<BytecodeDiffResult> bytecodeDiffs,
                List<ExperimentResult> experiments,
                String summaryVerdict,
                List<String> keyFindings,
                List<String> limitations
        ) {
            this(schemaVersion, generatedAt, toolVersion, caseId, projectName, preRef, breakingRef,
                    environment, preBuild, breakingBuild, dependencyDiff, null, null, bytecodeDiffs, experiments,
                    List.of(), summaryVerdict, keyFindings, limitations);
        }
    }
}
