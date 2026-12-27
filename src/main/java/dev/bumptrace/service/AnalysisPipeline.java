package dev.bumptrace.service;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.experiment.PomPatcher;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.model.ExperimentResult.EnvironmentStatus;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Orchestrates the end-to-end BumpTrace diagnostic workflow.
 */
public final class AnalysisPipeline {

    public static final String TOOL_VERSION = "0.1.0-SNAPSHOT";
    public static final String SCHEMA_VERSION = "1.0";

    private final MavenTreeResolver treeResolver;
    private final DependencyDiffer differ;
    private final BytecodeApiDiffer bytecodeDiffer;
    private final BuildRunner buildRunner;
    private final CounterfactualInvestigator investigator;

    public AnalysisPipeline(MavenTreeResolver treeResolver,
                            DependencyDiffer differ,
                            BytecodeApiDiffer bytecodeDiffer,
                            BuildRunner buildRunner,
                            int maxExperiments) {
        this.treeResolver = treeResolver;
        this.differ = differ;
        this.bytecodeDiffer = bytecodeDiffer;
        this.buildRunner = buildRunner;
        this.investigator = new CounterfactualInvestigator(buildRunner, new PomPatcher(), maxExperiments);
    }

    public DiagnosticReport run(String caseId,
                                String projectName,
                                String preRef,
                                String breakingRef,
                                Path preDir,
                                Path breakingDir,
                                List<String> mavenGoals,
                                int maxBytecodeDiffs) throws IOException, InterruptedException {
        EnvironmentStatus env = BuildRunner.probeEnvironment();

        // 1. Resolve and compare Maven dependency trees
        DependencyNode preTree = treeResolver.resolveProjectTree(preDir);
        DependencyNode postTree = treeResolver.resolveProjectTree(breakingDir);
        DependencyDiff depDiff = differ.diff(preTree, postTree, "maven-dependency-plugin:3.8.1:tree + aether-jar-resolver");

        // 2. Inspect bytecode API changes for changed dependency JARs via Maven Resolver + OW2 ASM
        List<BytecodeDiffResult> bytecodeDiffs = new ArrayList<>();
        List<DependencyChange> versionChanges = depDiff.changed().stream()
                .filter(c -> c.kind() == ChangeKind.VERSION_CHANGED)
                .limit(Math.max(0, maxBytecodeDiffs))
                .toList();
        for (DependencyChange c : versionChanges) {
            Optional<Path> preJar = treeResolver.resolveJar(c.groupId(), c.artifactId(), c.classifier(), c.previousVersion());
            Optional<Path> postJar = treeResolver.resolveJar(c.groupId(), c.artifactId(), c.classifier(), c.newVersion());
            bytecodeDiffs.add(bytecodeDiffer.diffJars(
                    c.gaKey(), c.previousVersion(), c.newVersion(),
                    preJar.orElse(null), postJar.orElse(null)
            ));
        }

        // 3. Reproduce baseline pre-update and breaking-update builds in clean workspace copies
        Path preCopy = CounterfactualInvestigator.copyWorkspace(preDir, "pre");
        Path breakingCopy = CounterfactualInvestigator.copyWorkspace(breakingDir, "breaking");
        BuildOutcome preOutcome;
        BuildOutcome breakingOutcome;
        try {
            preOutcome = buildRunner.runBuild("pre-update", preCopy, mavenGoals);
            breakingOutcome = buildRunner.runBuild("breaking-update", breakingCopy, mavenGoals);
        } finally {
            CounterfactualInvestigator.deleteQuietly(preCopy);
            CounterfactualInvestigator.deleteQuietly(breakingCopy);
        }

        // 4. Run controlled counterfactual reversion experiments (only if pre=PASS and breaking=REPRODUCED_FAILURE)
        List<ExperimentResult> experiments = investigator.investigate(
                breakingDir, preOutcome, breakingOutcome, depDiff, mavenGoals);

        // 5. Summarize findings strictly supported by collected evidence
        List<String> findings = buildFindings(preOutcome, breakingOutcome, depDiff, bytecodeDiffs, experiments);
        String summaryVerdict = summarizeVerdict(preOutcome, breakingOutcome, experiments);
        List<String> limitations = buildLimitations(env);

        return new DiagnosticReport(
                SCHEMA_VERSION,
                Instant.now().toString(),
                TOOL_VERSION,
                caseId,
                projectName,
                preRef,
                breakingRef,
                env,
                preOutcome,
                breakingOutcome,
                depDiff,
                bytecodeDiffs,
                experiments,
                summaryVerdict,
                findings,
                limitations
        );
    }

    private static String summarizeVerdict(BuildOutcome pre, BuildOutcome breaking, List<ExperimentResult> experiments) {
        if (pre.status() == BuildOutcome.Status.ENVIRONMENT_ERROR
                || breaking.status() == BuildOutcome.Status.ENVIRONMENT_ERROR) {
            return "ENVIRONMENT_ERROR — Build could not be cleanly reproduced due to host/environment constraints.";
        }
        if (pre.status() != BuildOutcome.Status.PASS) {
            return "INCONCLUSIVE — Pre-update baseline did not pass (" + pre.status() + ": " + pre.failureCategory() + ").";
        }
        if (breaking.status() != BuildOutcome.Status.REPRODUCED_FAILURE) {
            return "INCONCLUSIVE — Breaking update did not reproduce a failure (" + breaking.status() + ").";
        }
        List<String> confirmed = experiments.stream()
                .filter(e -> e.verdict() == ExperimentResult.Verdict.CONFIRMED_CAUSE)
                .map(ExperimentResult::candidateGa)
                .toList();
        if (!confirmed.isEmpty()) {
            return "CONFIRMED_CAUSE — Controlled reversion confirmed responsibility: " + String.join(", ", confirmed) + ".";
        }
        return "REPRODUCED_BUT_UNCONFIRMED — Breaking failure (" + breaking.failureCategory()
                + ") reproduced, but no single reversion restored a green build.";
    }

    private static List<String> buildFindings(BuildOutcome pre,
                                              BuildOutcome breaking,
                                              DependencyDiff diff,
                                              List<BytecodeDiffResult> bytecodeDiffs,
                                              List<ExperimentResult> experiments) {
        List<String> out = new ArrayList<>();
        out.add("Dependency tree diff found " + diff.changed().size() + " changed ("
                + diff.directChangedCount() + " direct, " + diff.transitiveChangedCount() + " transitive), "
                + diff.added().size() + " added, and " + diff.removed().size() + " removed dependencies.");
        out.add("Baseline build: " + pre.status() + " (" + pre.failureCategory() + ", exit " + pre.exitCode()
                + ", " + pre.durationMs() + " ms). Breaking build: " + breaking.status()
                + " (" + breaking.failureCategory() + ", exit " + breaking.exitCode()
                + ", " + breaking.durationMs() + " ms).");
        for (BytecodeDiffResult b : bytecodeDiffs) {
            out.add("ASM bytecode diff for " + b.artifactGa() + " (" + b.previousVersion() + " -> " + b.newVersion()
                    + "): " + b.totalChangesCount() + " removed public/protected API symbol(s) [" + b.status() + "].");
        }
        for (ExperimentResult e : experiments) {
            out.add("Experiment [" + e.candidateGa() + " -> " + e.testedVersion() + "]: "
                    + e.verdict() + " (" + e.buildOutcome().status() + ", exit " + e.buildOutcome().exitCode() + ").");
        }
        return out;
    }

    private static List<String> buildLimitations(EnvironmentStatus env) {
        List<String> lims = new ArrayList<>();
        if (!env.dockerDaemonAccessible()) {
            lims.add("Docker daemon is not accessible on this host; builds ran in copied local temp workspaces sharing the host Maven repository (~/.m2/repository).");
        }
        lims.add("Single-change reversion experiments test one dependency at a time and may not isolate coupled multi-dependency updates.");
        lims.add("OW2 ASM bytecode inspection reports removed public/protected classes, constructors, methods, and fields; behavioral/runtime changes without signature removals require test execution.");
        lims.add("Maven dependency tree resolution uses maven-dependency-plugin:tree for full parent/BOM/profile accuracy; Aether is used directly for JAR resolution and artifact-level graph queries.");
        return lims;
    }
}
