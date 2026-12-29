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
     * Kept stable for backward compatibility with existing reports and CLI output.
     */
    public String gaKey() {
        if (classifier.isEmpty()) {
            return groupId + ":" + artifactId;
        }
        return groupId + ":" + artifactId + ":" + classifier;
    }

    /**
     * Unversioned identity key distinguishing non-jar types (e.g. test-jar, pom) and classifiers.
     */
    public String identityKey() {
        if ("jar".equals(type)) {
            return gaKey();
        }
        return gaKey() + ":" + type;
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
