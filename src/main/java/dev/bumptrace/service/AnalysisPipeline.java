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
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.DockerBuildRunner;
import dev.bumptrace.runner.LocalIsolatedBuildRunner;
import dev.bumptrace.runner.ReproducibilityInspector;
import dev.bumptrace.runner.ReproducibilityInspector.RepositoryMode;
import dev.bumptrace.runner.ReproducibilityInspector.ReproducibilityInfo;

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
    private final int repeatConfirmations;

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
        this(treeResolver, differ, bytecodeDiffer, buildRunner, maxExperiments, logListener, 1);
    }

    public AnalysisPipeline(MavenTreeResolver treeResolver,
                            DependencyDiffer differ,
                            BytecodeApiDiffer bytecodeDiffer,
                            BuildRunner buildRunner,
                            int maxExperiments,
                            Consumer<String> logListener,
                            int repeatConfirmations) {
        this.treeResolver = treeResolver;
        this.differ = differ;
        this.bytecodeDiffer = bytecodeDiffer;
        this.buildRunner = buildRunner;
        this.logListener = logListener;
        this.repeatConfirmations = Math.max(1, repeatConfirmations);
        this.investigator = new CounterfactualInvestigator(
                buildRunner, new PomPatcher(), maxExperiments,
                treeResolver::resolveProjectTree,
                treeResolver::resolveReactorTrees,
                logListener, this.repeatConfirmations);
    }

    public int repeatConfirmations() {
        return repeatConfirmations;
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
        Path configuredRepo = null;
        if (buildRunner instanceof LocalIsolatedBuildRunner lr && lr.localRepoPath() != null) {
            configuredRepo = lr.localRepoPath();
        } else if (buildRunner instanceof DockerBuildRunner dr && dr.localRepoPath() != null) {
            configuredRepo = dr.localRepoPath();
        } else if (treeResolver.explicitLocalRepo() != null) {
            configuredRepo = treeResolver.explicitLocalRepo();
        }
        RepositoryMode repoMode = configuredRepo == null
                ? RepositoryMode.SHARED_HOST
                : (configuredRepo.getFileName() != null && configuredRepo.getFileName().toString().startsWith("bumptrace-m2-session-")
                ? RepositoryMode.SESSION_ISOLATED
                : RepositoryMode.USER_LOCAL_REPO);
        ReproducibilityInfo reproducibility = ReproducibilityInspector.inspect(
                preDir, breakingDir, mavenGoals, repoMode, configuredRepo);

        // 1. Resolve Maven dependency trees per module (gracefully preserving evidence on failure!)
        emitLog("Resolving pre-update and breaking dependency trees...");
        ReactorTreeResult preReactor = null;
        ReactorTreeResult postReactor = null;
        DependencyNode preTree = null;
        DependencyNode postTree = null;
        String preTreeError = null;
        String postTreeError = null;
        try {
            preReactor = treeResolver.resolveReactorTrees(preDir);
            if (preReactor.analyzedCount() == 0) {
                preTreeError = firstModuleError(preReactor);
                emitLog("Pre-update dependency tree resolution failed: " + preTreeError);
            } else {
                preTree = preReactor.firstAnalyzedTree();
            }
        } catch (IOException e) {
            preTreeError = e.getMessage();
            emitLog("Pre-update dependency tree resolution failed: " + preTreeError);
        }
        try {
            postReactor = treeResolver.resolveReactorTrees(breakingDir);
            if (postReactor.analyzedCount() == 0) {
                postTreeError = firstModuleError(postReactor);
                emitLog("Breaking dependency tree resolution failed: " + postTreeError);
            } else {
                postTree = postReactor.firstAnalyzedTree();
            }
        } catch (IOException e) {
            postTreeError = e.getMessage();
            emitLog("Breaking dependency tree resolution failed: " + postTreeError);
        }

        DependencyDiff depDiff;
        ReactorDependencySummary reactorSummary = null;
        List<BytecodeDiffResult> bytecodeDiffs = new ArrayList<>();
        int eligibleBytecodeDiffCount = 0;
        boolean bothTreesResolved = (preTree != null && postTree != null);
        boolean isMultiModule = (preReactor != null && preReactor.isMultiModule())
                || (postReactor != null && postReactor.isMultiModule());
        if (bothTreesResolved) {
            if (isMultiModule) {
                reactorSummary = differ.diffReactor(preReactor, postReactor, "maven-dependency-plugin:3.8.1:tree + aether-jar-resolver");
                depDiff = differ.aggregate(reactorSummary, "maven-dependency-plugin:3.8.1:tree (multi-module) + aether-jar-resolver");
                emitLog("Multi-module tree diff complete: " + reactorSummary.modulesAnalyzed() + "/" + reactorSummary.modulesDiscovered()
                        + " module(s) analyzed, " + reactorSummary.affectedModules() + " affected, "
                        + depDiff.changed().size() + " aggregated changed, " + depDiff.added().size() + " added, " + depDiff.removed().size() + " removed.");
            } else {
                depDiff = differ.diff(preTree, postTree, "maven-dependency-plugin:3.8.1:tree + aether-jar-resolver");
                emitLog("Tree diff complete: " + depDiff.changed().size() + " changed, " + depDiff.added().size() + " added, " + depDiff.removed().size() + " removed.");
            }

            // 2. Resolve newly added post-update JARs as relocation companions
            List<CompanionJar> companionJars = resolveAddedCompanionJars(depDiff);

            // 3. Inspect bytecode API changes for changed dependency JARs via Maven Resolver + OW2 ASM
            List<DependencyChange> eligibleVersionChanges = depDiff.changed().stream()
                    .filter(c -> c.kind() == ChangeKind.VERSION_CHANGED)
                    .toList();
            eligibleBytecodeDiffCount = eligibleVersionChanges.size();
            int limit = Math.max(0, maxBytecodeDiffs);
            List<DependencyChange> versionChanges = eligibleVersionChanges.stream().limit(limit).toList();
            if (eligibleBytecodeDiffCount > versionChanges.size()) {
                emitLog("Bytecode diff limit reached: inspecting " + versionChanges.size()
                        + " of " + eligibleBytecodeDiffCount + " version-changed dependency(ies).");
            }
            for (DependencyChange c : versionChanges) {
                emitLog("Inspecting bytecode for " + c.gaKey() + " (" + c.previousVersion() + " -> " + c.newVersion() + ")...");
                Optional<Path> preJar = treeResolver.resolveJar(c.groupId(), c.artifactId(), c.classifier(), c.previousVersion());
                Optional<Path> postJar = treeResolver.resolveJar(c.groupId(), c.artifactId(), c.classifier(), c.newVersion());
                bytecodeDiffs.add(bytecodeDiffer.diffJars(
                        c.gaKey(), c.previousVersion(), c.newVersion(),
                        preJar.orElse(null), postJar.orElse(null), companionJars
                ));
            }
        } else {
            int preCount = preTree != null ? preTree.flatten().size() : 0;
            int postCount = postTree != null ? postTree.flatten().size() : 0;
            depDiff = new DependencyDiff(
                    "PARTIAL_RESOLUTION_FAILURE",
                    preCount, postCount,
                    List.of(), List.of(), List.of()
            );
        }

        // 4. Reproduce baseline pre-update and breaking-update builds in fresh isolated workspace copies
        // (repeated according to repeatConfirmations to catch flaky baseline/breaking tests before blaming any dep).
        BuildOutcome preOutcome = runRepeatedBuild("pre-update", preDir, mavenGoals, BuildOutcome.Status.PASS);
        BuildOutcome breakingOutcome = runRepeatedBuild("breaking-update", breakingDir, mavenGoals, BuildOutcome.Status.REPRODUCED_FAILURE);

        // 5. Run controlled counterfactual experiments only when both trees resolved cleanly
        List<ExperimentResult> experiments = bothTreesResolved
                ? investigator.investigate(breakingDir, preOutcome, breakingOutcome, depDiff, reactorSummary, postReactor, mavenGoals)
                : List.of();
        List<ExclusionExperimentResult> exclusionExperiments = bothTreesResolved
                ? investigator.investigateExclusions(breakingDir, preOutcome, breakingOutcome, depDiff, mavenGoals)
                : List.of();

        // 6. Summarize findings strictly supported by collected evidence
        List<String> findings = new ArrayList<>();
        if (preTreeError != null) {
            findings.add("Pre-update dependency tree resolution failed: " + preTreeError);
        }
        if (postTreeError != null) {
            findings.add("Breaking dependency tree resolution failed: " + postTreeError);
        }
        if (!bothTreesResolved) {
            findings.add("Counterfactual experiments skipped because a complete before/after dependency diff could not be constructed.");
        }
        if (eligibleBytecodeDiffCount > bytecodeDiffs.size()) {
            findings.add("Bytecode diff coverage capped: inspected " + bytecodeDiffs.size()
                    + " of " + eligibleBytecodeDiffCount + " version-changed dependency(ies); "
                    + (eligibleBytecodeDiffCount - bytecodeDiffs.size()) + " skipped (maxBytecodeDiffs=" + Math.max(0, maxBytecodeDiffs) + ").");
        }
        long eligibleReversions = depDiff.changed().stream()
                .filter(c -> c.kind() == ChangeKind.VERSION_CHANGED)
                .map(DependencyChange::identityKey)
                .distinct()
                .count();
        if (bothTreesResolved && !experiments.isEmpty() && eligibleReversions > experiments.size()) {
            findings.add("Reversion experiment coverage capped: tested " + experiments.size()
                    + " of " + eligibleReversions + " VERSION_CHANGED candidate(s); "
                    + (eligibleReversions - experiments.size()) + " skipped.");
        }
        long eligibleExclusions = depDiff.added().stream().filter(e -> !e.direct() && e.path().size() >= 3).count();
        if (bothTreesResolved && !exclusionExperiments.isEmpty() && eligibleExclusions > exclusionExperiments.size()) {
            findings.add("Exclusion experiment coverage capped: tested " + exclusionExperiments.size()
                    + " of " + eligibleExclusions + " added transitive candidate(s); "
                    + (eligibleExclusions - exclusionExperiments.size()) + " skipped.");
        }
        if (reactorSummary != null) {
            findings.add("Multi-module reactor analysis: " + reactorSummary.modulesDiscovered() + " discovered, "
                    + reactorSummary.modulesAnalyzed() + " analyzed, " + reactorSummary.modulesFailed() + " failed, "
                    + reactorSummary.affectedModules() + " affected"
                    + (reactorSummary.partialCoverage() ? " [PARTIAL COVERAGE]." : "."));
            for (ModuleDependencyDiff md : reactorSummary.modules()) {
                if (md.status() != ModuleStatus.ANALYZED) {
                    findings.add("Module " + md.moduleId() + " (" + md.relativeModulePath() + ") [" + md.status() + "]: " + md.error());
                }
            }
        }
        if (repeatConfirmations < 2) {
            findings.add("Warning: repeatConfirmations=" + repeatConfirmations
                    + " (< 2); single-run confirmations provide weaker protection against flaky tests.");
        }
        if (mavenGoals.stream().anyMatch(g -> "install".equals(g) || g.endsWith(":install"))) {
            if (RepositoryMode.SHARED_HOST.name().equals(reproducibility.repositoryMode())) {
                findings.add("Warning: Maven goal includes 'install', which writes into the shared ~/.m2/repository and may affect subsequent runs.");
            } else {
                findings.add("Note: Maven goal includes 'install', which writes into the configured "
                        + reproducibility.repositoryMode() + " repository for this session.");
            }
        }
        boolean hasSnapshot = depDiff.changed().stream().anyMatch(c -> c.newVersion().contains("SNAPSHOT") || c.previousVersion().contains("SNAPSHOT"))
                || depDiff.added().stream().anyMatch(e -> e.coord().version().contains("SNAPSHOT"));
        if (hasSnapshot) {
            String repoDesc = RepositoryMode.SHARED_HOST.name().equals(reproducibility.repositoryMode())
                    ? "shared ~/.m2/repository"
                    : reproducibility.repositoryMode() + " repository";
            findings.add("Warning: SNAPSHOT dependency version(s) detected; resolution in " + repoDesc + " may vary across runs.");
        }
        if (buildRunner instanceof DockerBuildRunner) {
            findings.add("Warning: Docker mode does NOT sandbox the full analysis pipeline — MavenTreeResolver still executes on the host before containerized builds.");
            if (reproducibility.projectExtensionsPresent()) {
                findings.add("Warning: Project contains .mvn/extensions.xml while running with Docker; host-side dependency-tree resolution may execute project-controlled extension code.");
            }
            if (!reproducibility.repositoryMode().equals(RepositoryMode.SHARED_HOST.name()) && buildRunner instanceof DockerBuildRunner dr && dr.localRepoPath() == null) {
                findings.add("Warning: Docker runner did not receive the configured repository path.");
            }
        }
        if (reproducibility.projectMavenConfigPresent()) {
            findings.add("Project-level .mvn/maven.config detected (SHA-256: " + shortHash(reproducibility.projectMavenConfigSha256()) + "); it may alter Maven flags or profiles.");
        }
        if (reproducibility.projectExtensionsPresent()) {
            findings.add("Project-level .mvn/extensions.xml detected (SHA-256: " + shortHash(reproducibility.projectExtensionsSha256()) + "); it may alter Maven resolution or lifecycle behavior.");
        }
        if (!reproducibility.dynamicVersionRanges().isEmpty()) {
            findings.add("Dynamic dependency version range(s) detected: " + String.join(", ", reproducibility.dynamicVersionRanges()) + "; resolution may vary across runs.");
        }
        if (reproducibility.hostSettingsPresent()) {
            findings.add("Host ~/.m2/settings.xml detected (SHA-256: " + shortHash(reproducibility.hostSettingsSha256()) + "); host mirrors, profiles, or repositories may influence resolution.");
        }
        if (RepositoryMode.SHARED_HOST.name().equals(reproducibility.repositoryMode())) {
            findings.add("Repository mode: SHARED_HOST (~/.m2/repository) — does not isolate repository state between analyses.");
        } else {
            findings.add("Repository mode: " + reproducibility.repositoryMode() + ".");
        }
        findings.addAll(buildFindings(preOutcome, breakingOutcome, depDiff, bytecodeDiffs, experiments, exclusionExperiments));
        String summaryVerdict = !bothTreesResolved
                ? summarizePartialVerdict(preTreeError, postTreeError, preOutcome, breakingOutcome)
                : summarizeVerdict(preOutcome, breakingOutcome, experiments);
        List<String> limitations = buildLimitations(env, reproducibility.repositoryMode());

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
                reactorSummary,
                reproducibility,
                bytecodeDiffs,
                experiments,
                exclusionExperiments,
                summaryVerdict,
                findings,
                limitations
        );
    }

    private static String shortHash(String sha256) {
        if (sha256 == null || sha256.length() <= 12) {
            return sha256 == null ? "" : sha256;
        }
        return sha256.substring(0, 12);
    }

    private BuildOutcome runRepeatedBuild(String label,
                                          Path sourceDir,
                                          List<String> mavenGoals,
                                          BuildOutcome.Status expectedStatus) throws IOException {
        BuildOutcome outcome = null;
        for (int attempt = 1; attempt <= repeatConfirmations; attempt++) {
            String attemptLabel = attempt == 1 ? label : label + "-attempt-" + attempt;
            Path copy = CounterfactualInvestigator.copyWorkspace(sourceDir, attemptLabel);
            BuildOutcome current;
            try {
                current = buildRunner.runBuild(attemptLabel, copy, mavenGoals, logListener);
            } finally {
                CounterfactualInvestigator.deleteQuietly(copy);
            }
            if (attempt == 1) {
                outcome = current;
                if (current.status() != expectedStatus) {
                    return outcome;
                }
            } else if (current.status() != expectedStatus) {
                String msg = "Inconsistent " + label + " outcome across " + attempt + "/" + repeatConfirmations
                        + " fresh attempts (attempt 1: " + outcome.status()
                        + ", attempt " + attempt + ": " + current.status() + "); downgraded to INCONCLUSIVE.";
                emitLog(msg);
                return new BuildOutcome(
                        label,
                        BuildOutcome.Status.INCONCLUSIVE,
                        current.failureCategory(),
                        current.exitCode(),
                        outcome.durationMs() + current.durationMs(),
                        current.command(),
                        current.isolationMode(),
                        current.javaVersionUsed(),
                        current.signatures(),
                        current.logExcerpt(),
                        msg
                );
            }
        }
        return outcome;
    }

    private static String firstModuleError(ReactorTreeResult reactor) {
        return reactor.modules().stream()
                .filter(m -> !m.isAnalyzed() && !m.error().isBlank())
                .map(m -> m.moduleId() + ": " + m.error())
                .findFirst()
                .orElse("No module dependency trees could be resolved.");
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

    private static String summarizePartialVerdict(String preTreeError,
                                                  String postTreeError,
                                                  BuildOutcome pre,
                                                  BuildOutcome breaking) {
        if (preTreeError != null && postTreeError != null) {
            return "INCONCLUSIVE — Dependency tree resolution failed for both pre-update and breaking snapshots ("
                    + breaking.failureCategory() + ").";
        }
        if (postTreeError != null) {
            return "PARTIAL_RESOLUTION_FAILURE — Pre-update tree resolved, but breaking tree failed ("
                    + breaking.failureCategory() + "); counterfactual experiments were skipped.";
        }
        return "PARTIAL_RESOLUTION_FAILURE — Breaking tree resolved, but pre-update tree failed ("
                + pre.failureCategory() + "); counterfactual experiments were skipped.";
    }

    private List<String> buildLimitations(EnvironmentStatus env, String repositoryMode) {
        List<String> lims = new ArrayList<>();
        if (!(buildRunner instanceof DockerBuildRunner)) {
            if (RepositoryMode.SHARED_HOST.name().equals(repositoryMode)) {
                lims.add("Builds ran via local temporary-copy execution sharing ~/.m2/repository (not containerized isolation).");
            } else {
                lims.add("Builds ran via local temporary-copy execution using " + repositoryMode + " repository mode (not containerized isolation).");
            }
        }
        if (buildRunner instanceof DockerBuildRunner dr) {
            lims.add("Docker mode executes MavenTreeResolver on the host before containerized builds; it is not a full-pipeline sandbox. "
                    + (dr.isOffline()
                    ? "Container networking is disabled (--network=none)."
                    : "Online Docker mode allows outbound network access."));
        }
        if (RepositoryMode.SHARED_HOST.name().equals(repositoryMode)) {
            lims.add("Builds share the host ~/.m2/repository cache; SNAPSHOT dependencies or 'install' goals can introduce cross-run state.");
        }
        lims.add("Single-change reversion experiments test one VERSION_CHANGED dependency at a time; delta debugging for coupled updates is not implemented.");
        lims.add("Added transitive exclusion experiments locate build-failure triggers only; a TRIGGER_LOCATED pass does NOT mean excluding the dependency is a safe fix (separate resolvers such as OSGi bnd-resolver or runtime callers may still need it).");
        lims.add("ASM bytecode findings report unmatched signatures where descriptor, visibility, or external-superclass changes may not represent definitive breaking API removals.");
        lims.add("Relocation detection checks newly added post-update companion JARs; renamed classes or classes moved into unchanged JARs may remain unmatched.");
        return lims;
    }
}
