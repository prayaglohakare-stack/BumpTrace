package dev.bumptrace.resolver;

import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyDiff.DependencyEntry;
import dev.bumptrace.model.DependencyNode;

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
                            key,
                            post.coord().groupId(),
                            post.coord().artifactId(),
                            post.coord().classifier(),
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
     * Retains the shallowest occurrence for each groupId:artifactId[:classifier] slot,
     * matching Maven's nearest-definition mediation semantics.
     */
    private Map<String, DependencyNode> indexByGa(DependencyNode root) {
        Map<String, DependencyNode> map = new LinkedHashMap<>();
        if (root == null) {
            return map;
        }
        for (DependencyNode node : root.flatten()) {
            String key = node.coord().gaKey();
            DependencyNode existing = map.get(key);
            if (existing == null || node.depth() < existing.depth()) {
                map.put(key, node);
            }
        }
        return map;
    }
}
