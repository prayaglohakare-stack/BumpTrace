package dev.bumptrace.model;

/**
 * Immutable Maven coordinate identifier.
 */
public record ArtifactCoord(
        String groupId,
        String artifactId,
        String version,
        String scope,
        String type,
        String classifier
) {
    public ArtifactCoord {
        type = (type == null || type.isBlank()) ? "jar" : type;
        classifier = (classifier == null) ? "" : classifier;
        scope = (scope == null || scope.isBlank()) ? "compile" : scope;
    }

    /**
     * Unversioned key uniquely identifying an artifact slot (groupId:artifactId[:classifier]).
     */
    public String gaKey() {
        if (classifier.isEmpty()) {
            return groupId + ":" + artifactId;
        }
        return groupId + ":" + artifactId + ":" + classifier;
    }

    public String gav() {
        if (classifier.isEmpty()) {
            return groupId + ":" + artifactId + ":" + version;
        }
        return groupId + ":" + artifactId + ":" + classifier + ":" + version;
    }

    @Override
    public String toString() {
        return gav() + " (" + scope + ")";
    }
}
