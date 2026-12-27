package dev.bumptrace.experiment;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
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
import java.util.Set;

/**
 * Performs controlled single-change reversion experiments on copied workspaces.
 *
 * Evidence rule: A dependency is ONLY labeled CONFIRMED_CAUSE when:
 *   1. The baseline pre-update build passed,
 *   2. The breaking build failed with a non-environment REPRODUCED_FAILURE, AND
 *   3. Reverting that single dependency version in a fresh copy restores PASS.
 */
public final class CounterfactualInvestigator {

    private final BuildRunner buildRunner;
    private final PomPatcher pomPatcher;
    private final int maxExperiments;

    public CounterfactualInvestigator(BuildRunner buildRunner, PomPatcher pomPatcher, int maxExperiments) {
        this.buildRunner = buildRunner;
        this.pomPatcher = pomPatcher;
        this.maxExperiments = Math.max(1, maxExperiments);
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

                String label = "revert-" + candidate.artifactId() + "-to-" + candidate.previousVersion();
                BuildOutcome expOutcome = buildRunner.runBuild(label, tempWorkspace, mavenGoals);

                Verdict verdict;
                String evidence;
                if (expOutcome.status() == Status.PASS) {
                    verdict = Verdict.CONFIRMED_CAUSE;
                    evidence = "Baseline pre-update passed, breaking build failed ("
                            + breakingOutcome.failureCategory() + "), and reverting only "
                            + candidate.gaKey() + " from " + candidate.newVersion() + " to "
                            + candidate.previousVersion() + " restored a passing build (exit 0).";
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
                        evidence = "Reverting " + candidate.gaKey() + " alone reproduced the same "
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
                        "", "Failed to prepare isolated experiment workspace."
                );
                results.add(new ExperimentResult(
                        candidate.gaKey(),
                        candidate.previousVersion(),
                        candidate.newVersion(),
                        candidate.direct(),
                        "Failed before build execution",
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

    private static boolean sameSignatures(List<String> a, List<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return true;
        }
        Set<String> sa = new HashSet<>(a);
        Set<String> sb = new HashSet<>(b);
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
