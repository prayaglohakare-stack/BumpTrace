package dev.bumptrace.experiment;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.Verdict;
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

    private static final Pattern TEMP_EXP_PREFIX = Pattern.compile("/tmp/bumptrace-exp-[^/]+/");
    private static final Pattern ELAPSED_TIME = Pattern.compile("(?i)\\bTime elapsed:\\s*\\d+(?:\\.\\d+)?\\s*(?:ms|sec|s)\\b");

    @FunctionalInterface
    public interface TreeVerifier {
        DependencyNode resolveTree(Path projectDir) throws Exception;
    }

    private final BuildRunner buildRunner;
    private final PomPatcher pomPatcher;
    private final int maxExperiments;
    private final TreeVerifier treeVerifier;

    public CounterfactualInvestigator(BuildRunner buildRunner, PomPatcher pomPatcher, int maxExperiments) {
        this(buildRunner, pomPatcher, maxExperiments, null);
    }

    public CounterfactualInvestigator(BuildRunner buildRunner,
                                      PomPatcher pomPatcher,
                                      int maxExperiments,
                                      TreeVerifier treeVerifier) {
        this.buildRunner = buildRunner;
        this.pomPatcher = pomPatcher;
        this.maxExperiments = Math.max(1, maxExperiments);
        this.treeVerifier = treeVerifier;
    }

    public List<ExperimentResult> investigate(Path breakingProjectDir,
                                              BuildOutcome preOutcome,
                                              BuildOutcome breakingOutcome,
                                              DependencyDiff diff,
                                              List<String> mavenGoals) {
        List<ExperimentResult> results = new ArrayList<>();

        // Guard: do not run misleading counterfactuals if baseline or breaking status is not clean.
        if (preOutcome.status() != Status.PASS || breakingOutcome.status() != Status.REPRODUCED_FAILURE) {
            return results;
        }

        List<DependencyChange> candidates = diff.changed().stream()
                .filter(c -> c.kind() == ChangeKind.VERSION_CHANGED)
                .limit(maxExperiments)
                .toList();

        for (DependencyChange candidate : candidates) {
            Path tempWorkspace = null;
            try {
                tempWorkspace = copyWorkspace(breakingProjectDir, candidate.artifactId());
                Path pomPath = tempWorkspace.resolve("pom.xml");
                PomPatcher.PatchResult patch = pomPatcher.pinDependencyVersion(
                        pomPath,
                        candidate.groupId(),
                        candidate.artifactId(),
                        candidate.previousVersion(),
                        candidate.direct()
                );

                VerificationCheck verification = verifyPatchedTree(tempWorkspace, candidate);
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
                            patch.description(),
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
                BuildOutcome expOutcome = buildRunner.runBuild(label, tempWorkspace, mavenGoals);

                Verdict verdict;
                String evidence;
                boolean verified = verification.state == VerificationState.VERIFIED;
                if (expOutcome.status() == Status.PASS) {
                    if (verified) {
                        verdict = Verdict.CONFIRMED_CAUSE;
                        evidence = "Baseline pre-update passed, breaking build failed ("
                                + breakingOutcome.failureCategory() + "), resolved tree verified "
                                + candidate.gaKey() + "=" + candidate.previousVersion()
                                + ", and executing " + String.join(" ", mavenGoals) + " restored PASS (exit 0).";
                    } else {
                        verdict = Verdict.INCONCLUSIVE;
                        evidence = "Reverting " + candidate.gaKey() + " restored PASS (exit 0), but the patched dependency tree could not be verified ("
                                + verification.note + "); downgraded from CONFIRMED_CAUSE to INCONCLUSIVE.";
                    }
                } else if (expOutcome.status() == Status.ENVIRONMENT_ERROR) {
                    verdict = Verdict.ENVIRONMENT_ERROR;
                    evidence = "Experiment could not run reliably due to environment error: "
                            + String.join("; ", expOutcome.signatures());
                } else if (expOutcome.status() == Status.REPRODUCED_FAILURE) {
                    if (expOutcome.failureCategory() != breakingOutcome.failureCategory()
                            || !sameSignatures(breakingOutcome.signatures(), expOutcome.signatures())) {
                        verdict = Verdict.FAILURE_SIGNATURE_CHANGED;
                        evidence = "Reverting " + candidate.gaKey() + " changed the failure ("
                                + breakingOutcome.failureCategory() + " -> " + expOutcome.failureCategory()
                                + "), indicating partial or interacting responsibility, but did not restore a green build.";
                    } else {
                        verdict = Verdict.NO_EFFECT;
                        evidence = "Reverting " + candidate.gaKey() + " alone reproduced the same normalized "
                                + expOutcome.failureCategory() + " signature; insufficient evidence to blame it alone.";
                    }
                } else {
                    verdict = Verdict.INCONCLUSIVE;
                    evidence = "Experiment ended with inconclusive status: " + expOutcome.notes();
                }

                results.add(new ExperimentResult(
                        candidate.gaKey(),
                        candidate.previousVersion(),
                        candidate.newVersion(),
                        candidate.direct(),
                        patch.description(),
                        mavenGoals,
                        verified,
                        verification.note,
                        expOutcome,
                        verdict,
                        evidence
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

    private enum VerificationState { VERIFIED, NOT_EFFECTIVE, UNAVAILABLE }

    private record VerificationCheck(VerificationState state, String note) {}

    private VerificationCheck verifyPatchedTree(Path tempWorkspace, DependencyChange candidate) {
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

    /**
     * Normalizes ephemeral temp workspace paths and volatile Surefire/Maven elapsed times
     * so identical compiler, enforcer, or test failure signatures compare as equal across runs.
     */
    public static String normalizeSignature(String signature) {
        if (signature == null) {
            return "";
        }
        String s = TEMP_EXP_PREFIX.matcher(signature).replaceAll("<WORKSPACE>/");
        s = ELAPSED_TIME.matcher(s).replaceAll("Time elapsed: <TIME>");
        return s.replaceAll("\\s+", " ").trim();
    }

    private static boolean sameSignatures(List<String> a, List<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return true;
        }
        Set<String> sa = new HashSet<>();
        for (String item : a) {
            sa.add(normalizeSignature(item));
        }
        Set<String> sb = new HashSet<>();
        for (String item : b) {
            sb.add(normalizeSignature(item));
        }
        return sa.equals(sb);
    }

    public static Path copyWorkspace(Path sourceDir, String tag) throws IOException {
        String safeTag = tag.replaceAll("[^A-Za-z0-9._-]", "_");
        Path dest = Files.createTempDirectory("bumptrace-exp-" + safeTag + "-");
        Files.walkFileTree(sourceDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path rel = sourceDir.relativize(dir);
                String relStr = rel.toString();
                if (relStr.equals(".git") || relStr.startsWith(".git/")
                        || relStr.equals("target") || relStr.startsWith("target/")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(dest.resolve(rel));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path rel = sourceDir.relativize(file);
                Files.copy(file, dest.resolve(rel), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
        return dest;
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
