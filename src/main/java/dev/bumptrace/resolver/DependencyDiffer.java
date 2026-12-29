package dev.bumptrace.resolver;

import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
import dev.bumptrace.model.ReactorDependencySummary.ModuleTreeResult;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compares two resolved Maven dependency trees (pre-update vs breaking-update),
 * distinguishing direct vs transitive changes, additions, and removals while keeping provenance paths.
 */
public final class DependencyDiffer {

    public DependencyDiff diff(DependencyNode preRoot, DependencyNode postRoot, String resolverUsed) {
        Map<String, DependencyNode> preMap = indexByGa(preRoot);
        Map<String, DependencyNode> postMap = indexByGa(postRoot);

        Set<String> allKeys = new LinkedHashSet<>();
        allKeys.addAll(preMap.keySet());
        allKeys.addAll(postMap.keySet());

        List<DependencyChange> changed = new ArrayList<>();
        List<DependencyEntry> added = new ArrayList<>();
        List<DependencyEntry> removed = new ArrayList<>();

        for (String key : allKeys) {
            DependencyNode pre = preMap.get(key);
            DependencyNode post = postMap.get(key);

            if (pre == null && post != null) {
                added.add(new DependencyEntry(post.coord(), post.isDirect(), post.depth(), post.path()));
            } else if (pre != null && post == null) {
                removed.add(new DependencyEntry(pre.coord(), pre.isDirect(), pre.depth(), pre.path()));
            } else if (pre != null && post != null) {
                boolean versionChanged = !pre.coord().version().equals(post.coord().version());
                boolean scopeChanged = !pre.coord().scope().equals(post.coord().scope());
                if (versionChanged || scopeChanged) {
                    ChangeKind kind = versionChanged ? ChangeKind.VERSION_CHANGED : ChangeKind.SCOPE_CHANGED;
                    boolean direct = pre.isDirect() || post.isDirect();
                    changed.add(new DependencyChange(
                            post.coord().gaKey(),
                            post.coord().groupId(),
                            post.coord().artifactId(),
                            post.coord().classifier(),
                            post.coord().type(),
                            pre.coord().version(),
                            post.coord().version(),
                            pre.coord().scope(),
                            post.coord().scope(),
                            direct,
                            pre.depth(),
                            post.depth(),
                            pre.path(),
                            post.path(),
                            kind
                    ));
                }
            }
        }

        // Direct changes first, then shallowest transitive changes, deterministic order by GA key.
        changed.sort(Comparator
                .comparing((DependencyChange c) -> !c.direct())
                .thenComparingInt(DependencyChange::newDepth)
                .thenComparing(DependencyChange::gaKey));
        added.sort(Comparator.comparing((DependencyEntry e) -> !e.direct()).thenComparing(e -> e.coord().gaKey()));
        removed.sort(Comparator.comparing((DependencyEntry e) -> !e.direct()).thenComparing(e -> e.coord().gaKey()));

        return new DependencyDiff(resolverUsed, preMap.size(), postMap.size(), changed, added, removed);
    }

    /**
     * Compares corresponding modules across two Maven reactors.
     *
     * Matching prefers unique Maven coordinates ({@code groupId:artifactId}) when available,
     * falling back to normalized {@code relativeModulePath} as supporting identity.
     * Unmatched, ambiguous, or failed modules are explicitly preserved and set {@code partialCoverage=true}.
     */
    public ReactorDependencySummary diffReactor(ReactorTreeResult pre,
                                                ReactorTreeResult post,
                                                String resolverUsed) {
        List<ModuleTreeResult> preMods = pre == null ? List.of() : pre.modules();
        List<ModuleTreeResult> postMods = post == null ? List.of() : post.modules();

        Map<String, List<ModuleTreeResult>> preByCoord = groupByCoord(preMods);
        Map<String, List<ModuleTreeResult>> postByCoord = groupByCoord(postMods);
        Map<String, ModuleTreeResult> preByPath = indexByPath(preMods);
        Map<String, ModuleTreeResult> postByPath = indexByPath(postMods);

        Set<ModuleTreeResult> matchedPre = new LinkedHashSet<>();
        Set<ModuleTreeResult> matchedPost = new LinkedHashSet<>();
        List<ModuleDependencyDiff> diffs = new ArrayList<>();
        boolean partial = false;

        // 1. Primary pass: match by unique Maven artifact coordinate when unambiguous on both sides.
        for (ModuleTreeResult postMod : postMods) {
            String key = postMod.artifactKey();
            if (isUsableCoord(key)) {
                List<ModuleTreeResult> preCandidates = preByCoord.getOrDefault(key, List.of());
                List<ModuleTreeResult> postCandidates = postByCoord.getOrDefault(key, List.of());
                if (preCandidates.size() == 1 && postCandidates.size() == 1) {
                    ModuleTreeResult preMod = preCandidates.get(0);
                    matchedPre.add(preMod);
                    matchedPost.add(postMod);
                    ModuleDependencyDiff md = compareModulePair(preMod, postMod, resolverUsed);
                    if (md.status() != ModuleStatus.ANALYZED) {
                        partial = true;
                    }
                    diffs.add(md);
                } else if (preCandidates.size() > 1 || postCandidates.size() > 1) {
                    // Ambiguous coordinate — fall back to relative path if unique, otherwise flag explicitly.
                    ModuleTreeResult pathMatch = preByPath.get(postMod.relativeModulePath());
                    if (pathMatch != null && !matchedPre.contains(pathMatch)) {
                        matchedPre.add(pathMatch);
                        matchedPost.add(postMod);
                        ModuleDependencyDiff md = compareModulePair(pathMatch, postMod, resolverUsed);
                        if (md.status() != ModuleStatus.ANALYZED) {
                            partial = true;
                        }
                        diffs.add(md);
                    } else {
                        matchedPost.add(postMod);
                        partial = true;
                        diffs.add(new ModuleDependencyDiff(
                                postMod.moduleId(), postMod.artifactKey(), postMod.relativeModulePath(),
                                postMod.pomPath(), ModuleStatus.FAILED, null,
                                "Ambiguous module coordinate '" + key + "' could not be uniquely matched across revisions."
                        ));
                    }
                }
            }
        }

        // 2. Supporting pass: match remaining modules by relativeModulePath.
        for (ModuleTreeResult postMod : postMods) {
            if (matchedPost.contains(postMod)) {
                continue;
            }
            ModuleTreeResult preMod = preByPath.get(postMod.relativeModulePath());
            if (preMod != null && !matchedPre.contains(preMod)) {
                matchedPre.add(preMod);
                matchedPost.add(postMod);
                ModuleDependencyDiff md = compareModulePair(preMod, postMod, resolverUsed);
                if (md.status() != ModuleStatus.ANALYZED) {
                    partial = true;
                }
                diffs.add(md);
            } else {
                partial = true;
                diffs.add(new ModuleDependencyDiff(
                        postMod.moduleId(), postMod.artifactKey(), postMod.relativeModulePath(),
                        postMod.pomPath(), ModuleStatus.PARTIAL, null,
                        "Module present in breaking revision but unmatched in pre-update revision (path: "
                                + postMod.relativeModulePath() + ")."
                ));
            }
        }

        // 3. Report any pre-update modules absent or unmatched in the breaking revision.
        for (ModuleTreeResult preMod : preMods) {
            if (matchedPre.contains(preMod)) {
                continue;
            }
            partial = true;
            diffs.add(new ModuleDependencyDiff(
                    preMod.moduleId(), preMod.artifactKey(), preMod.relativeModulePath(),
                    preMod.pomPath(), ModuleStatus.PARTIAL, null,
                    "Module present in pre-update revision but unmatched in breaking revision (path: "
                            + preMod.relativeModulePath() + ")."
            ));
        }

        int analyzed = (int) diffs.stream().filter(m -> m.status() == ModuleStatus.ANALYZED).count();
        int failed = (int) diffs.stream().filter(m -> m.status() != ModuleStatus.ANALYZED).count();
        int affected = (int) diffs.stream().filter(ModuleDependencyDiff::hasChanges).count();
        String rootId = (post != null && !post.reactorRootId().isBlank())
                ? post.reactorRootId()
                : (pre != null ? pre.reactorRootId() : "");

        return new ReactorDependencySummary(rootId, diffs.size(), analyzed, failed, affected, partial, diffs);
    }

    /**
     * Produces a deterministic, deduplicated reactor-wide {@link DependencyDiff} from module diffs.
     * Prevents duplicate counterfactual patches when the same dependency changes in multiple modules.
     */
    public DependencyDiff aggregate(ReactorDependencySummary summary, String resolverUsed) {
        if (summary == null || summary.modules().isEmpty()) {
            return new DependencyDiff(resolverUsed, 0, 0, List.of(), List.of(), List.of());
        }
        Map<String, DependencyChange> changedMap = new LinkedHashMap<>();
        Map<String, DependencyEntry> addedMap = new LinkedHashMap<>();
        Map<String, DependencyEntry> removedMap = new LinkedHashMap<>();
        int preTotal = 0;
        int postTotal = 0;

        for (ModuleDependencyDiff mod : summary.modules()) {
            DependencyDiff d = mod.diff();
            if (d == null) {
                continue;
            }
            preTotal += d.preTotalCount();
            postTotal += d.postTotalCount();
            for (DependencyChange c : d.changed()) {
                // Distinct key includes type, classifier, and version transition so distinct identities never collapse.
                String key = c.identityKey() + "|" + c.previousVersion() + "->" + c.newVersion();
                DependencyChange existing = changedMap.get(key);
                if (existing == null
                        || (c.direct() && !existing.direct())
                        || (c.direct() == existing.direct() && c.newDepth() < existing.newDepth())) {
                    changedMap.put(key, c);
                }
            }
            for (DependencyEntry e : d.added()) {
                String key = e.coord().identityKey();
                DependencyEntry existing = addedMap.get(key);
                if (existing == null
                        || (e.direct() && !existing.direct())
                        || (e.direct() == existing.direct() && e.depth() < existing.depth())) {
                    addedMap.put(key, e);
                }
            }
            for (DependencyEntry e : d.removed()) {
                String key = e.coord().identityKey();
                DependencyEntry existing = removedMap.get(key);
                if (existing == null
                        || (e.direct() && !existing.direct())
                        || (e.direct() == existing.direct() && e.depth() < existing.depth())) {
                    removedMap.put(key, e);
                }
            }
        }

        List<DependencyChange> changed = new ArrayList<>(changedMap.values());
        List<DependencyEntry> added = new ArrayList<>(addedMap.values());
        List<DependencyEntry> removed = new ArrayList<>(removedMap.values());

        changed.sort(Comparator
                .comparing((DependencyChange c) -> !c.direct())
                .thenComparingInt(DependencyChange::newDepth)
                .thenComparing(DependencyChange::gaKey));
        added.sort(Comparator.comparing((DependencyEntry e) -> !e.direct()).thenComparing(e -> e.coord().gaKey()));
        removed.sort(Comparator.comparing((DependencyEntry e) -> !e.direct()).thenComparing(e -> e.coord().gaKey()));

        return new DependencyDiff(resolverUsed, preTotal, postTotal, changed, added, removed);
    }

    private ModuleDependencyDiff compareModulePair(ModuleTreeResult preMod,
                                                   ModuleTreeResult postMod,
                                                   String resolverUsed) {
        if (!preMod.isAnalyzed() || !postMod.isAnalyzed()) {
            StringBuilder reason = new StringBuilder();
            if (!preMod.isAnalyzed()) {
                reason.append("pre-update tree failed: ").append(preMod.error());
            }
            if (!postMod.isAnalyzed()) {
                if (!reason.isEmpty()) {
                    reason.append("; ");
                }
                reason.append("breaking tree failed: ").append(postMod.error());
            }
            return new ModuleDependencyDiff(
                    postMod.moduleId(), postMod.artifactKey(), postMod.relativeModulePath(),
                    postMod.pomPath(), ModuleStatus.FAILED, null, reason.toString());
        }
        DependencyDiff d = diff(preMod.tree(), postMod.tree(), resolverUsed);
        return new ModuleDependencyDiff(
                postMod.moduleId(), postMod.artifactKey(), postMod.relativeModulePath(),
                postMod.pomPath(), ModuleStatus.ANALYZED, d, "");
    }

    private static boolean isUsableCoord(String key) {
        return key != null && !key.isBlank() && key.contains(":") && !key.contains("${");
    }

    private static Map<String, List<ModuleTreeResult>> groupByCoord(List<ModuleTreeResult> mods) {
        Map<String, List<ModuleTreeResult>> map = new LinkedHashMap<>();
        for (ModuleTreeResult m : mods) {
            if (isUsableCoord(m.artifactKey())) {
                map.computeIfAbsent(m.artifactKey(), k -> new ArrayList<>()).add(m);
            }
        }
        return map;
    }

    private static Map<String, ModuleTreeResult> indexByPath(List<ModuleTreeResult> mods) {
        Map<String, ModuleTreeResult> map = new LinkedHashMap<>();
        for (ModuleTreeResult m : mods) {
            map.putIfAbsent(m.relativeModulePath(), m);
        }
        return map;
    }

    /**
     * Retains the shallowest occurrence for each groupId:artifactId[:classifier][:type] slot,
     * matching Maven's nearest-definition mediation semantics while keeping distinct types/classifiers separate.
     */
    private Map<String, DependencyNode> indexByGa(DependencyNode root) {
        Map<String, DependencyNode> map = new LinkedHashMap<>();
        if (root == null) {
            return map;
        }
        for (DependencyNode node : root.flatten()) {
            String key = node.coord().identityKey();
            DependencyNode existing = map.get(key);
            if (existing == null || node.depth() < existing.depth()) {
                map.put(key, node);
            }
        }
        return map;
    }
}
