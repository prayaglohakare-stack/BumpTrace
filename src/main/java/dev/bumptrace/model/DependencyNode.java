package dev.bumptrace.model;

import java.util.ArrayList;
import java.util.List;

/**
 * A resolved dependency node inside a Maven dependency tree.
 */
public record DependencyNode(
        ArtifactCoord coord,
        int depth,
        List<String> path,
        List<DependencyNode> children
) {
    public DependencyNode {
        path = List.copyOf(path);
        children = List.copyOf(children);
    }

    public boolean isDirect() {
        return depth == 1;
    }

    public List<DependencyNode> flatten() {
        List<DependencyNode> out = new ArrayList<>();
        collect(this, out);
        return out;
    }

    private static void collect(DependencyNode node, List<DependencyNode> out) {
        if (node.depth() > 0) {
            out.add(node);
        }
        for (DependencyNode child : node.children()) {
            collect(child, out);
        }
    }
}
