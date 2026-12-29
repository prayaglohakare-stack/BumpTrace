package dev.bumptrace.experiment;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExclusionExperimentResult;
import dev.bumptrace.model.ExclusionExperimentResult.ExclusionVerdict;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.Verdict;
import dev.bumptrace.model.PatchPlan;
import dev.bumptrace.model.PatchPlan.PatchTarget;
import dev.bumptrace.model.PatchPlan.SourceKind;
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleTreeResult;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.runner.BuildRunner;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Performs controlled single-change reversion experiments on copied workspaces.
 *
 * Evidence rule: A dependency is ONLY labeled CONFIRMED_CAUSE when:
 *   1. The baseline pre-update build passed,
 *   2. The breaking build failed with a non-environment REPRODUCED_FAILURE,
 *   3. Post-patch dependency tree verification confirmed the pinned version took effect, AND
 *   4. Reverting that single dependency version in a fresh copy restored PASS.
 */
public final class CounterfactualInvestigator {

    private static final Pattern TEMP_EXP_PREFIX = Pattern.compile(
            "(?:[A-Za-z]:)?[/\\\\](?:private[/\\\\])?(?:tmp|var[/\\\\]folders[/\\\\][^/\\\\]+[/\\\\][^/\\\\]+[/\\\\]T|Users[/\\\\][^/\\\\]+[/\\\\]AppData[/\\\\]Local[/\\\\]Temp)[/\\\\]bumptrace-exp-[^/\\\\]+[/\\\\]"
    );
    private static final Pattern ELAPSED_TIME = Pattern.compile("(?i)\\bTime elapsed:\\s*\\d+(?:\\.\\d+)?\\s*(?:ms|sec|s)\\b");

    @FunctionalInterface
    public interface TreeVerifier {
        DependencyNode resolveTree(Path projectDir) throws Exception;
    }

    @FunctionalInterface
    public interface ReactorTreeVerifier {
        ReactorTreeResult resolveReactorTrees(Path projectDir) throws Exception;
    }

    private final BuildRunner buildRunner;
    private final PomPatcher pomPatcher;
    private final DeclarationOwnershipResolver ownershipResolver = new DeclarationOwnershipResolver();
    private final int maxExperiments;
    private final TreeVerifier treeVerifier;
    private final ReactorTreeVerifier reactorTreeVerifier;
    private final Consumer<String> logListener;
    private final int repeatCount;

    public CounterfactualInvestigator(BuildRunner buildRunner, PomPatcher pomPatcher, int maxExperiments) {
        this(buildRunner, pomPatcher, maxExperiments, null, null, null, 1);
    }

    public CounterfactualInvestigator(BuildRunner buildRunner,
                                      PomPatcher pomPatcher,
                                      int maxExperiments,
                                      TreeVerifier treeVerifier) {
        this(buildRunner, pomPatcher, maxExperiments, treeVerifier, null, null, 1);
    }

    public CounterfactualInvestigator(BuildRunner buildRunner,
                                      PomPatcher pomPatcher,
                                      int maxExperiments,
                                      TreeVerifier treeVerifier,
                                      Consumer<String> logListener) {
        this(buildRunner, pomPatcher, maxExperiments, treeVerifier, null, logListener, 1);
    }

    public CounterfactualInvestigator(BuildRunner buildRunner,
                                      PomPatcher pomPatcher,
                                      int maxExperiments,
                                      TreeVerifier treeVerifier,
                                      Consumer<String> logListener,
                                      int repeatCount) {
        this(buildRunner, pomPatcher, maxExperiments, treeVerifier, null, logListener, repeatCount);
    }

    public CounterfactualInvestigator(BuildRunner buildRunner,
                                      PomPatcher pomPatcher,
                                      int maxExperiments,
                                      TreeVerifier treeVerifier,
                                      ReactorTreeVerifier reactorTreeVerifier,
                                      Consumer<String> logListener,
                                      int repeatCount) {
        this.buildRunner = buildRunner;
        this.pomPatcher = pomPatcher;
        this.maxExperiments = Math.max(1, maxExperiments);
        this.treeVerifier = treeVerifier;
        this.reactorTreeVerifier = reactorTreeVerifier;
        this.logListener = logListener;
        this.repeatCount = Math.max(1, repeatCount);
    }

    private void emitLog(String message) {
        if (logListener != null) {
            logListener.accept(message);
        }
    }

    public List<ExperimentResult> investigate(Path breakingProjectDir,
                                              BuildOutcome preOutcome,
                                              BuildOutcome breakingOutcome,
                                              DependencyDiff diff,
                                              List<String> mavenGoals) {
        return investigate(breakingProjectDir, preOutcome, breakingOutcome, diff, null, null, mavenGoals);
    }

    public List<ExperimentResult> investigate(Path breakingProjectDir,
                                              BuildOutcome preOutcome,
                                              BuildOutcome breakingOutcome,
                                              DependencyDiff diff,
                                              ReactorDependencySummary reactorSummary,
                                              ReactorTreeResult postReactorTrees,
                                              List<String> mavenGoals) {
        List<ExperimentResult> results = new ArrayList<>();

        // Guard: do not run misleading counterfactuals if baseline or breaking status is not clean.
        if (preOutcome.status() != Status.PASS || breakingOutcome.status() != Status.REPRODUCED_FAILURE) {
            return results;
        }

        boolean useModuleOwnership = reactorSummary != null && reactorSummary.modulesDiscovered() > 1;

        List<DependencyChange> eligible = new ArrayList<>();
        Set<String> seenIdentityKeys = new HashSet<>();
        for (DependencyChange c : diff.changed()) {
            if (c.kind() != ChangeKind.VERSION_CHANGED) {
                continue;
            }
            if (!seenIdentityKeys.add(c.identityKey())) {
                emitLog("Skipping duplicate counterfactual candidate " + c.identityKey()
                        + " (" + c.previousVersion() + " -> " + c.newVersion() + ") to avoid conflicting POM patches.");
                continue;
            }
            eligible.add(c);
        }
        List<DependencyChange> candidates = eligible.stream()
                .limit(maxExperiments)
                .toList();
        if (eligible.size() > candidates.size()) {
            emitLog("Reversion experiment limit reached: testing " + candidates.size()
                    + " of " + eligible.size() + " eligible VERSION_CHANGED candidate(s); "
                    + (eligible.size() - candidates.size()) + " skipped (maxExperiments=" + maxExperiments + ").");
        }

        for (DependencyChange candidate : candidates) {
            Path tempWorkspace = null;
            try {
                tempWorkspace = copyWorkspace(breakingProjectDir, candidate.artifactId());
                String intervention;
                PatchPlan plan = null;
                if (useModuleOwnership) {
                    plan = ownershipResolver.plan(tempWorkspace, candidate, reactorSummary);
                    if (!plan.isPatchable()) {
                        BuildOutcome skipped = new BuildOutcome(
                                "revert-" + candidate.artifactId() + "-to-" + candidate.previousVersion(),
                                Status.INCONCLUSIVE,
                                BuildOutcome.FailureCategory.NONE,
                                -1, 0, "", buildRunner.isolationMode(), "",
                                List.of("OWNERSHIP_" + plan.confidence()),
                                "", plan.rationale()
                        );
                        results.add(new ExperimentResult(
                                candidate.gaKey(),
                                candidate.previousVersion(),
                                candidate.newVersion(),
                                candidate.direct(),
                                "Skipped: " + plan.rationale(),
                                mavenGoals,
                                false,
                                plan.rationale(),
                                skipped,
                                Verdict.INCONCLUSIVE,
                                "Counterfactual skipped without guessing declaration ownership. " + plan.rationale()
                        ));
                        continue;
                    }
                    List<String> patchDescs = new ArrayList<>();
                    for (PatchTarget target : plan.targets()) {
                        Path targetPom = DeclarationOwnershipResolver.ensureContained(
                                tempWorkspace, tempWorkspace.resolve(target.pomRelativePath()));
                        PomPatcher.PatchResult pr;
                        if (target.sourceKind() == SourceKind.PROPERTY_VERSION && !target.propertyName().isBlank()) {
                            pr = pomPatcher.pinPropertyValue(targetPom, target.propertyName(), target.targetVersion());
                        } else {
                            pr = pomPatcher.pinDependencyVersion(
                                    targetPom,
                                    target.groupId(),
                                    target.artifactId(),
                                    target.classifier(),
                                    target.type(),
                                    target.targetVersion(),
                                    target.preferDirect()
                            );
                        }
                        patchDescs.add("[" + target.pomRelativePath() + "] " + pr.description());
                    }
                    String sharedNote = plan.sharedPropertyUsers().size() > 1
                            ? " (shared property refs: " + String.join(", ", plan.sharedPropertyUsers()) + ")"
                            : "";
                    intervention = String.join("; ", patchDescs) + sharedNote;
                } else {
                    Path pomPath = DeclarationOwnershipResolver.ensureContained(tempWorkspace, tempWorkspace.resolve("pom.xml"));
                    PomPatcher.PatchResult patch = pomPatcher.pinDependencyVersion(
                            pomPath,
                            candidate.groupId(),
                            candidate.artifactId(),
                            candidate.classifier(),
                            candidate.type(),
                            candidate.previousVersion(),
                            candidate.direct()
                    );
                    intervention = patch.description();
                }

                VerificationCheck verification = verifyPatchedTree(tempWorkspace, candidate, plan, postReactorTrees);
                if (verification.state == VerificationState.NOT_EFFECTIVE) {
                    BuildOutcome skipped = new BuildOutcome(
                            "revert-" + candidate.artifactId() + "-to-" + candidate.previousVersion(),
                            Status.INCONCLUSIVE,
                            BuildOutcome.FailureCategory.NONE,
                            -1, 0, "", buildRunner.isolationMode(), "",
                            List.of("PATCH_NOT_EFFECTIVE"),
                            "", verification.note
                    );
                    results.add(new ExperimentResult(
                            candidate.gaKey(),
                            candidate.previousVersion(),
                            candidate.newVersion(),
                            candidate.direct(),
                            intervention,
                            mavenGoals,
                            false,
                            verification.note,
                            skipped,
                            Verdict.PATCH_NOT_EFFECTIVE,
                            "Patched pom.xml did not change resolved version in Maven tree; skipped attributing causation. " + verification.note
                    ));
                    continue;
                }

                String label = "revert-" + candidate.artifactId() + "-to-" + candidate.previousVersion();
                BuildOutcome expOutcome = buildRunner.runBuild(label, tempWorkspace, mavenGoals, logListener);
                int passCount = expOutcome.status() == Status.PASS ? 1 : 0;
                int totalAttempts = 1;
                boolean consistentPass = (expOutcome.status() == Status.PASS);

                // Phase 10A: isolate every repeat confirmation attempt in its own fresh workspace copy
                // so target/, generated sources, or test-created state files cannot leak between attempts.
                if (expOutcome.status() == Status.PASS && repeatCount > 1) {
                    for (int attempt = 2; attempt <= repeatCount; attempt++) {
                        String repeatLabel = label + "-attempt-" + attempt;
                        emitLog("Repeat confirmation " + attempt + "/" + repeatCount + " for " + candidate.gaKey() + " (fresh workspace)...");
                        Path repeatWorkspace = null;
                        BuildOutcome repeatOutcome;
                        try {
                            repeatWorkspace = copyWorkspace(breakingProjectDir, candidate.artifactId() + "-a" + attempt);
                            applyPatch(repeatWorkspace, candidate, useModuleOwnership, reactorSummary);
                            repeatOutcome = buildRunner.runBuild(repeatLabel, repeatWorkspace, mavenGoals, logListener);
                        } finally {
                            deleteQuietly(repeatWorkspace);
                        }
                        totalAttempts++;
                        if (repeatOutcome.status() == Status.PASS) {
                            passCount++;
                        } else {
                            consistentPass = false;
                            expOutcome = repeatOutcome;
                            break;
                        }
                    }
                }
                int failCount = totalAttempts - passCount;
                String repeatNote = repeatCount > 1
                        ? " [attempts: " + passCount + "/" + totalAttempts + " passed]"
                        : " [attempts: 1/1 passed — single-run confirmation]";

                Verdict verdict;
                String evidence;
                boolean verified = verification.state == VerificationState.VERIFIED;
                if (consistentPass && expOutcome.status() == Status.PASS) {
                    if (verified) {
                        verdict = Verdict.CONFIRMED_CAUSE;
                        evidence = "Baseline pre-update passed, breaking build failed ("
                                + breakingOutcome.failureCategory() + "), resolved tree verified "
                                + candidate.gaKey() + "=" + candidate.previousVersion()
                                + ", and executing " + String.join(" ", mavenGoals) + " restored PASS (exit 0)"
                                + repeatNote + ".";
                    } else {
                        verdict = Verdict.INCONCLUSIVE;
                        evidence = "Reverting " + candidate.gaKey() + " restored PASS (exit 0)" + repeatNote
                                + ", but the patched dependency tree could not be verified ("
                                + verification.note + "); downgraded from CONFIRMED_CAUSE to INCONCLUSIVE.";
                    }
                } else if (passCount > 0 && !consistentPass) {
                    verdict = Verdict.INCONCLUSIVE;
                    evidence = "Reverting " + candidate.gaKey() + " was inconsistent across repeat confirmations"
                            + repeatNote + " (latest status: " + expOutcome.status()
                            + ", category: " + expOutcome.failureCategory() + "); not labeled CONFIRMED_CAUSE.";
                } else if (expOutcome.status() == Status.ENVIRONMENT_ERROR) {
                    verdict = Verdict.ENVIRONMENT_ERROR;
                    evidence = "Experiment could not run reliably due to environment error: "
                            + String.join("; ", expOutcome.signatures()) + repeatNote;
                } else if (expOutcome.status() == Status.REPRODUCED_FAILURE) {
                    if (expOutcome.failureCategory() != breakingOutcome.failureCategory()
                            || !sameSignatures(breakingOutcome.signatures(), expOutcome.signatures(), tempWorkspace)) {
                        verdict = Verdict.FAILURE_SIGNATURE_CHANGED;
                        evidence = "Reverting " + candidate.gaKey() + " changed the failure ("
                                + breakingOutcome.failureCategory() + " -> " + expOutcome.failureCategory()
                                + "), indicating partial or interacting responsibility, but did not restore a green build."
                                + repeatNote;
                    } else {
                        verdict = Verdict.NO_EFFECT;
                        evidence = "Reverting " + candidate.gaKey() + " alone reproduced the same normalized "
                                + expOutcome.failureCategory() + " signature; insufficient evidence to blame it alone."
                                + repeatNote;
                    }
                } else {
                    verdict = Verdict.INCONCLUSIVE;
                    evidence = "Experiment ended with inconclusive status: " + expOutcome.notes() + repeatNote;
                }

                results.add(new ExperimentResult(
                        candidate.gaKey(),
                        candidate.previousVersion(),
                        candidate.newVersion(),
                        candidate.direct(),
                        intervention,
                        mavenGoals,
                        verified,
                        verification.note,
                        expOutcome,
                        verdict,
                        evidence,
                        totalAttempts,
                        passCount,
                        failCount,
                        consistentPass || failCount == totalAttempts
                ));
            } catch (IOException e) {
                BuildOutcome err = new BuildOutcome(
                        "revert-" + candidate.artifactId(),
                        Status.INCONCLUSIVE,
                        BuildOutcome.FailureCategory.NONE,
                        -1, 0, "", buildRunner.isolationMode(), "",
                        List.of(e.getClass().getSimpleName() + ": " + e.getMessage()),
                        "", "Failed to prepare temporary-copy experiment workspace."
                );
                results.add(new ExperimentResult(
                        candidate.gaKey(),
                        candidate.previousVersion(),
                        candidate.newVersion(),
                        candidate.direct(),
                        "Failed before build execution",
                        mavenGoals,
                        false,
                        "Tree verification not reached because workspace preparation failed.",
                        err,
                        Verdict.INCONCLUSIVE,
                        "Could not isolate or patch pom.xml: " + e.getMessage()
                ));
            } finally {
                deleteQuietly(tempWorkspace);
            }
        }
        return results;
    }

    /**
     * For each added transitive dependency, excludes it from the direct dependency
     * that introduces it in a fresh temporary copy, verifies via dependency:tree that it
     * is absent, and executes the same Maven goals.
     *
     * Reported separately from version reversion: a TRIGGER_LOCATED pass means the
     * exclusion removed the build failure trigger — NOT that excluding it is a safe fix.
     */
    public List<ExclusionExperimentResult> investigateExclusions(Path breakingProjectDir,
                                                                   BuildOutcome preOutcome,
                                                                   BuildOutcome breakingOutcome,
                                                                   DependencyDiff diff,
                                                                   List<String> mavenGoals) {
        List<ExclusionExperimentResult> results = new ArrayList<>();
        if (preOutcome.status() != Status.PASS || breakingOutcome.status() != Status.REPRODUCED_FAILURE) {
            return results;
        }

        List<DependencyEntry> eligible = diff.added().stream()
                .filter(e -> !e.direct() && e.path().size() >= 3)
                .toList();
        List<DependencyEntry> candidates = eligible.stream()
                .limit(maxExperiments)
                .toList();
        if (eligible.size() > candidates.size()) {
            emitLog("Exclusion experiment limit reached: testing " + candidates.size()
                    + " of " + eligible.size() + " added transitive candidate(s); "
                    + (eligible.size() - candidates.size()) + " skipped (maxExperiments=" + maxExperiments + ").");
        }

        for (DependencyEntry candidate : candidates) {
            String excludedGa = candidate.coord().gaKey();
            String excludedVersion = candidate.coord().version();
            String directGa = candidate.path().get(1);
            String[] directParts = directGa.split(":");
            if (directParts.length < 2) {
                BuildOutcome skipped = new BuildOutcome(
                        "exclude-" + candidate.coord().artifactId(),
                        Status.INCONCLUSIVE,
                        BuildOutcome.FailureCategory.NONE,
                        -1, 0, "", buildRunner.isolationMode(), "",
                        List.of("INVALID_INTRODUCING_DIRECT_GA"),
                        "", "Could not parse introducing direct dependency coordinate: " + directGa
                );
                results.add(new ExclusionExperimentResult(
                        excludedGa, excludedVersion, directGa, candidate.path(),
                        "Skipped: malformed introducing direct coordinate",
                        mavenGoals, false, "Tree verification not reached.", skipped,
                        ExclusionVerdict.INCONCLUSIVE,
                        "Could not identify direct dependency from provenance path: " + String.join(" -> ", candidate.path())
                ));
                continue;
            }

            Path tempWorkspace = null;
            try {
                tempWorkspace = copyWorkspace(breakingProjectDir, "excl-" + candidate.coord().artifactId());
                Path pomPath = tempWorkspace.resolve("pom.xml");
                PomPatcher.PatchResult patch = pomPatcher.addExclusion(
                        pomPath,
                        directParts[0],
                        directParts[1],
                        candidate.coord().groupId(),
                        candidate.coord().artifactId()
                );

                VerificationCheck verification = verifyExclusionTree(tempWorkspace, candidate);
                if (verification.state == VerificationState.NOT_EFFECTIVE) {
                    BuildOutcome skipped = new BuildOutcome(
                            "exclude-" + candidate.coord().artifactId() + "-from-" + directParts[1],
                            Status.INCONCLUSIVE,
                            BuildOutcome.FailureCategory.NONE,
                            -1, 0, "", buildRunner.isolationMode(), "",
                            List.of("PATCH_NOT_EFFECTIVE"),
                            "", verification.note
                    );
                    results.add(new ExclusionExperimentResult(
                            excludedGa, excludedVersion, directGa, candidate.path(),
                            patch.description(),
                            mavenGoals, false, verification.note, skipped,
                            ExclusionVerdict.PATCH_NOT_EFFECTIVE,
                            "Exclusion patch did not remove " + excludedGa + " from resolved Maven tree; skipped build. " + verification.note
                    ));
                    continue;
                }

                String label = "exclude-" + candidate.coord().artifactId() + "-from-" + directParts[1];
                BuildOutcome expOutcome = buildRunner.runBuild(label, tempWorkspace, mavenGoals, logListener);
                boolean verified = verification.state == VerificationState.VERIFIED;

                ExclusionVerdict verdict;
                String evidence;
                if (expOutcome.status() == Status.PASS) {
                    if (verified) {
                        verdict = ExclusionVerdict.TRIGGER_LOCATED;
                        evidence = "Trigger located (not a safe fix): excluding " + excludedGa + " from " + directGa
                                + " removed it from the resolved Maven tree and " + String.join(" ", mavenGoals)
                                + " passed (exit 0). Separate resolvers (e.g., OSGi bnd-resolver) or runtime callers"
                                + " may still require this artifact.";
                    } else {
                        verdict = ExclusionVerdict.INCONCLUSIVE;
                        evidence = "Excluding " + excludedGa + " from " + directGa + " passed (exit 0), but the patched"
                                + " dependency tree could not be verified (" + verification.note
                                + "); downgraded from TRIGGER_LOCATED to INCONCLUSIVE.";
                    }
                } else if (expOutcome.status() == Status.ENVIRONMENT_ERROR) {
                    verdict = ExclusionVerdict.ENVIRONMENT_ERROR;
                    evidence = "Exclusion experiment hit an environment error: "
                            + String.join("; ", expOutcome.signatures());
                } else if (expOutcome.status() == Status.REPRODUCED_FAILURE) {
                    verdict = ExclusionVerdict.STILL_FAILING;
                    boolean sameSig = expOutcome.failureCategory() == breakingOutcome.failureCategory()
                            && sameSignatures(breakingOutcome.signatures(), expOutcome.signatures());
                    evidence = "Excluding " + excludedGa + " from " + directGa
                            + " removed it from the resolved Maven tree, but the build still failed ("
                            + expOutcome.failureCategory() + ", "
                            + (sameSig ? "same normalized signature" : "changed from " + breakingOutcome.failureCategory() + " or different signature")
                            + ").";
                } else {
                    verdict = ExclusionVerdict.INCONCLUSIVE;
                    evidence = "Exclusion experiment ended with inconclusive status: " + expOutcome.notes();
                }

                results.add(new ExclusionExperimentResult(
                        excludedGa, excludedVersion, directGa, candidate.path(),
                        patch.description(), mavenGoals, verified, verification.note,
                        expOutcome, verdict, evidence
                ));
            } catch (IOException e) {
                BuildOutcome err = new BuildOutcome(
                        "exclude-" + candidate.coord().artifactId(),
                        Status.INCONCLUSIVE,
                        BuildOutcome.FailureCategory.NONE,
                        -1, 0, "", buildRunner.isolationMode(), "",
                        List.of(e.getClass().getSimpleName() + ": " + e.getMessage()),
                        "", "Failed to prepare or patch temporary-copy exclusion workspace."
                );
                results.add(new ExclusionExperimentResult(
                        excludedGa, excludedVersion, directGa, candidate.path(),
                        "Failed before build execution",
                        mavenGoals, false, "Tree verification not reached because workspace patching failed.",
                        err, ExclusionVerdict.INCONCLUSIVE,
                        "Could not isolate or patch pom.xml for exclusion: " + e.getMessage()
                ));
            } finally {
                deleteQuietly(tempWorkspace);
            }
        }
        return results;
    }

    private enum VerificationState { VERIFIED, NOT_EFFECTIVE, UNAVAILABLE }

    private record VerificationCheck(VerificationState state, String note) {}

    private VerificationCheck verifyExclusionTree(Path tempWorkspace, DependencyEntry candidate) {
        String excludedGa = candidate.coord().gaKey();
        if (reactorTreeVerifier != null) {
            try {
                ReactorTreeResult reactor = reactorTreeVerifier.resolveReactorTrees(tempWorkspace);
                if (reactor == null || reactor.modules().isEmpty()) {
                    return new VerificationCheck(VerificationState.UNAVAILABLE, "Reactor dependency tree verification returned no modules.");
                }
                List<String> failedModules = new ArrayList<>();
                List<String> stillPresentIn = new ArrayList<>();
                int analyzed = 0;
                for (ModuleTreeResult mod : reactor.modules()) {
                    if (!mod.isAnalyzed()) {
                        failedModules.add(mod.moduleId() + " (" + mod.relativeModulePath() + ")");
                        continue;
                    }
                    analyzed++;
                    Optional<DependencyNode> found = mod.tree().flatten().stream()
                            .filter(n -> n.coord().gaKey().equals(excludedGa))
                            .findFirst();
                    if (found.isPresent()) {
                        stillPresentIn.add(mod.moduleId() + "=" + found.get().coord().version());
                    }
                }
                if (!stillPresentIn.isEmpty()) {
                    return new VerificationCheck(
                            VerificationState.NOT_EFFECTIVE,
                            "Excluded dependency " + excludedGa + " still resolved in module(s): "
                                    + String.join(", ", stillPresentIn) + "."
                    );
                }
                if (!failedModules.isEmpty()) {
                    return new VerificationCheck(
                            VerificationState.UNAVAILABLE,
                            "Incomplete reactor verification: failed to verify module(s) "
                                    + String.join(", ", failedModules) + "."
                    );
                }
                return new VerificationCheck(
                        VerificationState.VERIFIED,
                        "Verified resolved reactor tree across " + analyzed + " module(s): "
                                + excludedGa + " is absent after exclusion."
                );
            } catch (Exception e) {
                return new VerificationCheck(
                        VerificationState.UNAVAILABLE,
                        "Failed to resolve patched reactor dependency trees: " + e.getMessage()
                );
            }
        }
        if (treeVerifier == null) {
            return new VerificationCheck(VerificationState.UNAVAILABLE, "No post-patch tree verifier configured.");
        }
        try {
            DependencyNode patchedTree = treeVerifier.resolveTree(tempWorkspace);
            Optional<DependencyNode> stillPresent = patchedTree.flatten().stream()
                    .filter(n -> n.coord().gaKey().equals(excludedGa))
                    .findFirst();
            if (stillPresent.isPresent()) {
                return new VerificationCheck(
                        VerificationState.NOT_EFFECTIVE,
                        "Excluded dependency " + excludedGa + " still resolved to "
                                + stillPresent.get().coord().version() + " via "
                                + String.join(" -> ", stillPresent.get().path()) + "."
                );
            }
            return new VerificationCheck(
                    VerificationState.VERIFIED,
                    "Verified resolved tree: " + excludedGa + " is absent after exclusion."
            );
        } catch (Exception e) {
            return new VerificationCheck(
                    VerificationState.UNAVAILABLE,
                    "Failed to resolve patched dependency tree: " + e.getMessage()
            );
        }
    }

    private VerificationCheck verifyPatchedTree(Path tempWorkspace,
                                                DependencyChange candidate,
                                                PatchPlan plan,
                                                ReactorTreeResult prePatchReactorTrees) {
        if (reactorTreeVerifier != null) {
            try {
                ReactorTreeResult reactor = reactorTreeVerifier.resolveReactorTrees(tempWorkspace);
                if (reactor == null || reactor.modules().isEmpty()) {
                    return new VerificationCheck(VerificationState.UNAVAILABLE, "Reactor dependency tree verification returned no modules.");
                }
                Set<String> expectedIds = (plan != null && !plan.expectedModuleIds().isEmpty())
                        ? plan.expectedModuleIds()
                        : Set.of();
                List<String> failedModules = new ArrayList<>();
                List<String> verifiedModules = new ArrayList<>();
                List<String> mismatchedModules = new ArrayList<>();
                List<String> sideEffects = new ArrayList<>();
                List<String> unverifiedPreCoverage = new ArrayList<>();
                java.util.Map<String, ModuleTreeResult> preById = new java.util.LinkedHashMap<>();
                if (prePatchReactorTrees != null) {
                    for (ModuleTreeResult pm : prePatchReactorTrees.modules()) {
                        preById.put(pm.moduleId(), pm);
                    }
                }
                Set<String> seenExpected = new HashSet<>();

                for (ModuleTreeResult mod : reactor.modules()) {
                    if (!mod.isAnalyzed()) {
                        failedModules.add(mod.moduleId() + " (" + mod.relativeModulePath() + ")");
                        continue;
                    }
                    boolean isExpected = expectedIds.contains(mod.moduleId());
                    if (isExpected) {
                        seenExpected.add(mod.moduleId());
                    }
                    Optional<DependencyNode> resolved = mod.tree().flatten().stream()
                            .filter(n -> n.coord().identityKey().equals(candidate.identityKey()))
                            .findFirst();
                    if (resolved.isPresent()) {
                        String actualVersion = resolved.get().coord().version();
                        if (candidate.previousVersion().equals(actualVersion)) {
                            verifiedModules.add(mod.moduleId());
                        } else if (isExpected || expectedIds.isEmpty()) {
                            mismatchedModules.add(mod.moduleId() + "=" + actualVersion);
                        }
                    } else if (isExpected) {
                        mismatchedModules.add(mod.moduleId() + "=ABSENT");
                    }

                    // Safeguard B (Phase 9D/10A): symmetric comparison of added, removed, version-changed, and scope-changed
                    // dependencies across every analyzed reactor module, excluding only the intended candidate identity.
                    // Never silently skip a module whose pre-patch tree was missing or unanalyzed when prePatchReactorTrees is supplied.
                    if (prePatchReactorTrees != null) {
                        ModuleTreeResult preMod = preById.get(mod.moduleId());
                        if (preMod == null || !preMod.isAnalyzed()) {
                            unverifiedPreCoverage.add(mod.moduleId() + " (" + mod.relativeModulePath() + ")");
                        } else {
                            java.util.Map<String, DependencyNode> preCoords = new java.util.LinkedHashMap<>();
                            for (DependencyNode n : preMod.tree().flatten()) {
                                preCoords.putIfAbsent(n.coord().identityKey(), n);
                            }
                            java.util.Map<String, DependencyNode> postCoords = new java.util.LinkedHashMap<>();
                            for (DependencyNode n : mod.tree().flatten()) {
                                postCoords.putIfAbsent(n.coord().identityKey(), n);
                            }
                            Set<String> allKeys = new java.util.LinkedHashSet<>();
                            allKeys.addAll(preCoords.keySet());
                            allKeys.addAll(postCoords.keySet());
                            for (String key : allKeys) {
                                if (key.equals(candidate.identityKey())) {
                                    continue;
                                }
                                DependencyNode preNode = preCoords.get(key);
                                DependencyNode postNode = postCoords.get(key);
                                String entry = null;
                                if (preNode == null && postNode != null) {
                                    entry = "ADDED " + mod.moduleId() + ":" + key + "=" + postNode.coord().version()
                                            + " (" + postNode.coord().scope() + ")";
                                } else if (preNode != null && postNode == null) {
                                    entry = "REMOVED " + mod.moduleId() + ":" + key + "=" + preNode.coord().version()
                                            + " (" + preNode.coord().scope() + ")";
                                } else if (preNode != null && postNode != null) {
                                    if (!preNode.coord().version().equals(postNode.coord().version())) {
                                        entry = "CHANGED " + mod.moduleId() + ":" + key + " "
                                                + preNode.coord().version() + "->" + postNode.coord().version();
                                    } else if (!preNode.coord().scope().equals(postNode.coord().scope())) {
                                        entry = "SCOPE " + mod.moduleId() + ":" + key + " "
                                                + preNode.coord().scope() + "->" + postNode.coord().scope();
                                    }
                                }
                                if (entry != null && !sideEffects.contains(entry)) {
                                    sideEffects.add(entry);
                                }
                            }
                        }
                    }
                }
                for (String exp : expectedIds) {
                    if (!seenExpected.contains(exp) && failedModules.stream().noneMatch(f -> f.startsWith(exp + " "))) {
                        failedModules.add(exp + " (missing in verification tree)");
                    }
                }
                if (!mismatchedModules.isEmpty()) {
                    return new VerificationCheck(
                            VerificationState.NOT_EFFECTIVE,
                            "Expected " + candidate.gaKey() + " to resolve to " + candidate.previousVersion()
                                    + ", but module(s) resolved: " + String.join(", ", mismatchedModules) + "."
                    );
                }
                if (!failedModules.isEmpty()) {
                    return new VerificationCheck(
                            VerificationState.UNAVAILABLE,
                            "Incomplete reactor verification: could not verify module(s) "
                                    + String.join(", ", failedModules) + " (verified "
                                    + verifiedModules.size() + " module(s) so far)."
                    );
                }
                if (verifiedModules.isEmpty()) {
                    return new VerificationCheck(
                            VerificationState.NOT_EFFECTIVE,
                            "Candidate " + candidate.gaKey() + " was absent from all analyzed reactor modules."
                    );
                }
                if (!sideEffects.isEmpty()) {
                    return new VerificationCheck(
                            VerificationState.UNAVAILABLE,
                            "Ambiguous patch effect: unrelated dependency change(s) detected after patching ["
                                    + String.join(", ", sideEffects) + "]; cannot attribute cause exclusively to "
                                    + candidate.identityKey() + "."
                    );
                }
                if (!unverifiedPreCoverage.isEmpty()) {
                    return new VerificationCheck(
                            VerificationState.UNAVAILABLE,
                            "Incomplete pre-patch side-effect coverage: pre-patch tree unavailable for module(s) ["
                                    + String.join(", ", unverifiedPreCoverage) + "]; cannot rule out unrelated changes."
                    );
                }
                return new VerificationCheck(
                        VerificationState.VERIFIED,
                        "Verified resolved reactor tree across " + verifiedModules.size() + " module(s) ["
                                + String.join(", ", verifiedModules) + "]: " + candidate.gaKey()
                                + " resolved to " + candidate.previousVersion()
                                + " (was " + candidate.newVersion() + ")."
                );
            } catch (Exception e) {
                return new VerificationCheck(
                        VerificationState.UNAVAILABLE,
                        "Failed to resolve patched reactor dependency trees: " + e.getMessage()
                );
            }
        }
        if (treeVerifier == null) {
            return new VerificationCheck(VerificationState.UNAVAILABLE, "No post-patch tree verifier configured.");
        }
        try {
            DependencyNode patchedTree = treeVerifier.resolveTree(tempWorkspace);
            Optional<DependencyNode> resolved = patchedTree.flatten().stream()
                    .filter(n -> n.coord().gaKey().equals(candidate.gaKey()))
                    .findFirst();
            if (resolved.isEmpty()) {
                return new VerificationCheck(
                        VerificationState.NOT_EFFECTIVE,
                        "Candidate " + candidate.gaKey() + " was absent from the resolved patched tree."
                );
            }
            String actualVersion = resolved.get().coord().version();
            if (candidate.previousVersion().equals(actualVersion)) {
                return new VerificationCheck(
                        VerificationState.VERIFIED,
                        "Verified resolved tree: " + candidate.gaKey() + " resolved to " + actualVersion
                                + " (was " + candidate.newVersion() + ")."
                );
            }
            return new VerificationCheck(
                    VerificationState.NOT_EFFECTIVE,
                    "Expected " + candidate.gaKey() + " to resolve to " + candidate.previousVersion()
                            + ", but Maven resolved " + actualVersion + "."
            );
        } catch (Exception e) {
            return new VerificationCheck(
                    VerificationState.UNAVAILABLE,
                    "Failed to resolve patched dependency tree: " + e.getMessage()
            );
        }
    }

    private void applyPatch(Path workspace,
                            DependencyChange candidate,
                            boolean useModuleOwnership,
                            ReactorDependencySummary reactorSummary) throws IOException {
        if (useModuleOwnership) {
            PatchPlan plan = ownershipResolver.plan(workspace, candidate, reactorSummary);
            if (!plan.isPatchable()) {
                throw new IOException("Repeat workspace patch plan became unpatchable: " + plan.rationale());
            }
            for (PatchTarget target : plan.targets()) {
                Path targetPom = DeclarationOwnershipResolver.ensureContained(
                        workspace, workspace.resolve(target.pomRelativePath()));
                if (target.sourceKind() == SourceKind.PROPERTY_VERSION && !target.propertyName().isBlank()) {
                    pomPatcher.pinPropertyValue(targetPom, target.propertyName(), target.targetVersion());
                } else {
                    pomPatcher.pinDependencyVersion(
                            targetPom,
                            target.groupId(),
                            target.artifactId(),
                            target.classifier(),
                            target.type(),
                            target.targetVersion(),
                            target.preferDirect()
                    );
                }
            }
        } else {
            Path pomPath = DeclarationOwnershipResolver.ensureContained(workspace, workspace.resolve("pom.xml"));
            pomPatcher.pinDependencyVersion(
                    pomPath,
                    candidate.groupId(),
                    candidate.artifactId(),
                    candidate.classifier(),
                    candidate.type(),
                    candidate.previousVersion(),
                    candidate.direct()
            );
        }
    }

    /**
     * Normalizes ephemeral temp workspace paths (Linux, macOS, Windows) and volatile Surefire/Maven elapsed times
     * so identical compiler, enforcer, or test failure signatures compare as equal across runs.
     */
    public static String normalizeSignature(String signature) {
        return normalizeSignature(signature, null);
    }

    /**
     * Normalizes an exact known workspace root (handling spaces and Windows separators) plus common temp roots.
     */
    public static String normalizeSignature(String signature, Path workspaceRoot) {
        if (signature == null) {
            return "";
        }
        String s = signature;
        if (workspaceRoot != null) {
            String abs = workspaceRoot.toAbsolutePath().normalize().toString();
            String withSlash = abs.replace('\\', '/');
            if (!abs.isEmpty()) {
                s = s.replace(abs + "/", "<WORKSPACE>/")
                        .replace(abs + "\\", "<WORKSPACE>/")
                        .replace(abs, "<WORKSPACE>")
                        .replace(withSlash + "/", "<WORKSPACE>/")
                        .replace(withSlash, "<WORKSPACE>");
            }
        }
        s = TEMP_EXP_PREFIX.matcher(s).replaceAll("<WORKSPACE>/");
        s = ELAPSED_TIME.matcher(s).replaceAll("Time elapsed: <TIME>");
        return s.replaceAll("\\s+", " ").trim();
    }

    private static boolean sameSignatures(List<String> a, List<String> b) {
        return sameSignatures(a, b, null);
    }

    private static boolean sameSignatures(List<String> a, List<String> b, Path workspaceRoot) {
        if (a.isEmpty() && b.isEmpty()) {
            return true;
        }
        Set<String> sa = new HashSet<>();
        for (String item : a) {
            sa.add(normalizeSignature(item, workspaceRoot));
        }
        Set<String> sb = new HashSet<>();
        for (String item : b) {
            sb.add(normalizeSignature(item, workspaceRoot));
        }
        return sa.equals(sb);
    }

    /**
     * Returns true when a workspace-relative path belongs to {@code .git} or {@code target}
     * on any operating system (normalizing Windows backslashes to forward slashes).
     */
    public static boolean shouldSkipCopyPath(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return false;
        }
        String norm = relativePath.replace('\\', '/');
        return norm.equals(".git") || norm.startsWith(".git/")
                || norm.equals("target") || norm.startsWith("target/")
                || norm.endsWith("/target") || norm.contains("/target/");
    }

    /**
     * Copies a Maven workspace into an isolated temporary directory without following
     * symbolic links outside {@code sourceDir}.
     *
     * Symlink policy:
     * - Symlinks pointing outside {@code sourceDir} (or dangling symlinks) are rejected with {@link IOException}.
     * - Symlinks pointing strictly inside {@code sourceDir} are copied as regular file contents (not links).
     * - Every destination path is normalized and verified to remain strictly inside {@code dest}.
     */
    public static Path copyWorkspace(Path sourceDir, String tag) throws IOException {
        String safeTag = tag.replaceAll("[^A-Za-z0-9._-]", "_");
        Path sourceReal = sourceDir.toRealPath();
        Path dest = Files.createTempDirectory("bumptrace-exp-" + safeTag + "-");
        Path destReal = dest.toRealPath();
        try {
            Files.walkFileTree(sourceReal, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    Path rel = sourceReal.relativize(dir);
                    if (shouldSkipCopyPath(rel.toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path targetDir = destReal.resolve(rel.toString()).normalize();
                    if (!targetDir.startsWith(destReal)) {
                        throw new IOException("Refusing to create directory outside experiment workspace: " + targetDir);
                    }
                    Files.createDirectories(targetDir);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Path rel = sourceReal.relativize(file);
                    if (shouldSkipCopyPath(rel.toString())) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path copySource = file;
                    if (Files.isSymbolicLink(file)) {
                        Path resolved;
                        try {
                            resolved = file.toRealPath();
                        } catch (IOException e) {
                            throw new IOException("Refusing dangling symlink in workspace: " + rel, e);
                        }
                        if (!resolved.startsWith(sourceReal)) {
                            throw new IOException("Refusing symlink escaping source workspace: " + rel + " -> " + resolved);
                        }
                        if (Files.isDirectory(resolved)) {
                            return FileVisitResult.CONTINUE; // Avoid recursive symlink directory loops
                        }
                        copySource = resolved;
                    }
                    Path targetFile = destReal.resolve(rel.toString()).normalize();
                    if (!targetFile.startsWith(destReal)) {
                        throw new IOException("Refusing to copy file outside experiment workspace: " + targetFile);
                    }
                    Files.copy(copySource, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    return FileVisitResult.CONTINUE;
                }
            });
            return dest;
        } catch (IOException e) {
            deleteQuietly(dest);
            throw e;
        }
    }

    public static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup of temp directory
        }
    }
}
