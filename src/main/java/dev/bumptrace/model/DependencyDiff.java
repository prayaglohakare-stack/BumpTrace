package dev.bumptrace.model;

import java.util.List;

/**
 * Structured comparison between a pre-update and post-update Maven dependency tree.
 */
public record DependencyDiff(
        String resolverUsed,
        int preTotalCount,
        int postTotalCount,
        List<DependencyChange> changed,
        List<DependencyEntry> added,
        List<DependencyEntry> removed
) {
    public enum ChangeKind {
        VERSION_CHANGED,
        SCOPE_CHANGED,
        ADDED,
        REMOVED
    }

    public record DependencyEntry(
            ArtifactCoord coord,
            boolean direct,
            int depth,
            List<String> path
    ) {}

    public record DependencyChange(
            String gaKey,
            String groupId,
            String artifactId,
            String classifier,
            String previousVersion,
            String newVersion,
            String previousScope,
            String newScope,
            boolean direct,
            int previousDepth,
            int newDepth,
            List<String> prePath,
            List<String> postPath,
            ChangeKind kind
    ) {}

    public int directChangedCount() {
        return (int) changed.stream().filter(DependencyChange::direct).count();
    }

    public int transitiveChangedCount() {
        return (int) changed.stream().filter(c -> !c.direct()).count();
    }
}
