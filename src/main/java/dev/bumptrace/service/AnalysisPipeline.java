package dev.bumptrace.service;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.bytecode.BytecodeApiDiffer.CompanionJar;
import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.experiment.PomPatcher;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExclusionExperimentResult;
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
import java.util.function.Consumer;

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
    private final Consumer<String> logListener;

    public AnalysisPipeline(MavenTreeResolver treeResolver,
                            DependencyDiffer differ,
                            BytecodeApiDiffer bytecodeDiffer,
                            BuildRunner buildRunner,
                            int maxExperiments) {
        this(treeResolver, differ, bytecodeDiffer, buildRunner, maxExperiments, null);
    }

    public AnalysisPipeline(MavenTreeResolver treeResolver,
                            DependencyDiffer differ,
                            BytecodeApiDiffer bytecodeDiffer,
                            BuildRunner buildRunner,
                            int maxExperiments,
                            Consumer<String> logListener) {
        this.treeResolver = treeResolver;
        this.differ = differ;
        this.bytecodeDiffer = bytecodeDiffer;
        this.buildRunner = buildRunner;
        this.logListener = logListener;
        this.investigator = new CounterfactualInvestigator(
                buildRunner, new PomPatcher(), maxExperiments, treeResolver::resolveProjectTree, logListener);
    }

    private void emitLog(String message) {
        if (logListener != null) {
            logListener.accept(message);
        }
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
        emitLog("Resolving pre-update and breaking dependency trees...");
        DependencyNode preTree = treeResolver.resolveProjectTree(preDir);
        DependencyNode postTree = treeResolver.resolveProjectTree(breakingDir);
        DependencyDiff depDiff = differ.diff(preTree, postTree, "maven-dependency-plugin:3.8.1:tree + aether-jar-resolver");
        emitLog("Tree diff complete: " + depDiff.changed().size() + " changed, " + depDiff.added().size() + " added, " + depDiff.removed().size() + " removed.");

        // 2. Resolve newly added post-update JARs as relocation companions so unshaded classes aren't falsely flagged as removed
        List<CompanionJar> companionJars = resolveAddedCompanionJars(depDiff);

        // 3. Inspect bytecode API changes for changed dependency JARs via Maven Resolver + OW2 ASM
        List<BytecodeDiffResult> bytecodeDiffs = new ArrayList<>();
        List<DependencyChange> versionChanges = depDiff.changed().stream()
                .filter(c -> c.kind() == ChangeKind.VERSION_CHANGED)
                .limit(Math.max(0, maxBytecodeDiffs))
                .toList();
        for (DependencyChange c : versionChanges) {
            emitLog("Inspecting bytecode for " + c.gaKey() + " (" + c.previousVersion() + " -> " + c.newVersion() + ")...");
            Optional<Path> preJar = treeResolver.resolveJar(c.groupId(), c.artifactId(), c.classifier(), c.previousVersion());
            Optional<Path> postJar = treeResolver.resolveJar(c.groupId(), c.artifactId(), c.classifier(), c.newVersion());
            bytecodeDiffs.add(bytecodeDiffer.diffJars(
                    c.gaKey(), c.previousVersion(), c.newVersion(),
                    preJar.orElse(null), postJar.orElse(null), companionJars
            ));
        }

        // 4. Reproduce baseline pre-update and breaking-update builds in clean workspace copies
        Path preCopy = CounterfactualInvestigator.copyWorkspace(preDir, "pre");
        Path breakingCopy = CounterfactualInvestigator.copyWorkspace(breakingDir, "breaking");
        BuildOutcome preOutcome;
        BuildOutcome breakingOutcome;
        try {
            preOutcome = buildRunner.runBuild("pre-update", preCopy, mavenGoals, logListener);
            breakingOutcome = buildRunner.runBuild("breaking-update", breakingCopy, mavenGoals, logListener);
        } finally {
            CounterfactualInvestigator.deleteQuietly(preCopy);
            CounterfactualInvestigator.deleteQuietly(breakingCopy);
        }

        // 5. Run controlled counterfactual reversion experiments and separate transitive exclusion experiments
        List<ExperimentResult> experiments = investigator.investigate(
                breakingDir, preOutcome, breakingOutcome, depDiff, mavenGoals);
        List<ExclusionExperimentResult> exclusionExperiments = investigator.investigateExclusions(
                breakingDir, preOutcome, breakingOutcome, depDiff, mavenGoals);

        // 6. Summarize findings strictly supported by collected evidence
        List<String> findings = buildFindings(preOutcome, breakingOutcome, depDiff, bytecodeDiffs, experiments, exclusionExperiments);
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
                exclusionExperiments,
                summaryVerdict,
                findings,
                limitations
        );
    }

    private List<CompanionJar> resolveAddedCompanionJars(DependencyDiff depDiff) {
        List<CompanionJar> companions = new ArrayList<>();
        for (DependencyEntry entry : depDiff.added()) {
            var coord = entry.coord();
            if (!"jar".equals(coord.type())) {
                continue;
            }
            Optional<Path> jar = treeResolver.resolveJar(coord.groupId(), coord.artifactId(), coord.classifier(), coord.version());
            jar.ifPresent(path -> companions.add(new CompanionJar(coord.gaKey(), coord.version(), path)));
        }
        return companions;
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
            return "CONFIRMED_CAUSE — Verified reversion confirmed responsibility: " + String.join(", ", confirmed) + ".";
        }
        return "REPRODUCED_BUT_UNCONFIRMED — Breaking failure (" + breaking.failureCategory()
                + ") reproduced, but no verified single reversion restored a green build.";
    }

    public static List<String> buildFindings(BuildOutcome pre,
                                             BuildOutcome breaking,
                                             DependencyDiff diff,
                                             List<BytecodeDiffResult> bytecodeDiffs,
                                             List<ExperimentResult> experiments) {
        return buildFindings(pre, breaking, diff, bytecodeDiffs, experiments, List.of());
    }

    public static List<String> buildFindings(BuildOutcome pre,
                                             BuildOutcome breaking,
                                             DependencyDiff diff,
                                             List<BytecodeDiffResult> bytecodeDiffs,
                                             List<ExperimentResult> experiments,
                                             List<ExclusionExperimentResult> exclusionExperiments) {
        List<String> out = new ArrayList<>();
        out.add("Dependency tree diff found " + diff.changed().size() + " changed ("
                + diff.directChangedCount() + " direct, " + diff.transitiveChangedCount() + " transitive), "
                + diff.added().size() + " added, and " + diff.removed().size() + " removed dependencies.");
        for (DependencyEntry e : diff.added()) {
            out.add("Added " + (e.direct() ? "direct" : "transitive") + " dependency: "
                    + e.coord().gav() + " (" + e.coord().scope() + ") via " + String.join(" -> ", e.path()) + ".");
        }
        for (DependencyEntry e : diff.removed()) {
            out.add("Removed " + (e.direct() ? "direct" : "transitive") + " dependency: "
                    + e.coord().gav() + " (" + e.coord().scope() + ") previously via " + String.join(" -> ", e.path()) + ".");
        }
        out.add("Baseline build: " + pre.status() + " (" + pre.failureCategory() + ", exit " + pre.exitCode()
                + ", " + pre.durationMs() + " ms). Breaking build: " + breaking.status()
                + " (" + breaking.failureCategory() + ", exit " + breaking.exitCode()
                + ", " + breaking.durationMs() + " ms).");
        for (BytecodeDiffResult b : bytecodeDiffs) {
            String msg = "ASM bytecode diff for " + b.artifactGa() + " (" + b.previousVersion() + " -> " + b.newVersion()
                    + "): " + b.totalChangesCount() + " unmatched signature(s), "
                    + b.totalRelocatedClasses() + " relocated/unshaded class(es)"
                    + (b.totalMovedToSuperclass() > 0 ? ", " + b.totalMovedToSuperclass() + " moved to superclass" : "")
                    + (b.totalBridgeMatched() > 0 ? ", " + b.totalBridgeMatched() + " bridge-matched" : "")
                    + " [" + b.status() + "].";
            out.add(msg);
        }
        for (ExperimentResult e : experiments) {
            out.add("Experiment [" + e.candidateGa() + " -> " + e.testedVersion()
                    + ", goals=" + String.join(" ", e.goalsExecuted())
                    + ", patchVerified=" + e.patchVerified() + "]: "
                    + e.verdict() + " (" + e.buildOutcome().status() + ", exit " + e.buildOutcome().exitCode() + ").");
        }
        for (ExclusionExperimentResult ex : exclusionExperiments) {
            String note = ex.verdict() == ExclusionExperimentResult.ExclusionVerdict.TRIGGER_LOCATED
                    ? " — trigger located, NOT a safe fix" : "";
            out.add("Exclusion experiment [exclude " + ex.excludedGa() + " from " + ex.introducingDirectGa()
                    + ", goals=" + String.join(" ", ex.goalsExecuted())
                    + ", patchVerified=" + ex.patchVerified() + "]: "
                    + ex.verdict() + " (" + ex.buildOutcome().status() + ", exit " + ex.buildOutcome().exitCode() + ")"
                    + note + ".");
        }
        return out;
    }

    private static List<String> buildLimitations(EnvironmentStatus env) {
        List<String> lims = new ArrayList<>();
        if (!env.dockerDaemonAccessible()) {
            lims.add("Docker daemon is not accessible on this host; builds ran via local temporary-copy execution sharing ~/.m2/repository (not containerized isolation).");
        }
        lims.add("Single-change reversion experiments test one VERSION_CHANGED dependency at a time; delta debugging for coupled updates is not implemented.");
        lims.add("Added transitive exclusion experiments locate build-failure triggers only; a TRIGGER_LOCATED pass does NOT mean excluding the dependency is a safe fix (separate resolvers such as OSGi bnd-resolver or runtime callers may still need it).");
        lims.add("ASM bytecode findings report unmatched signatures where descriptor, visibility, or external-superclass changes may not represent definitive breaking API removals.");
        lims.add("Relocation detection checks newly added post-update companion JARs; renamed classes or classes moved into unchanged JARs may remain unmatched.");
        lims.add("Only one BUMP benchmark case has been experimentally validated end-to-end; Maven dependency tree resolution uses maven-dependency-plugin:tree.");
        return lims;
    }
}
