package dev.bumptrace.model;

import java.util.List;

/**
 * Bytecode-level API compatibility difference discovered between two JAR versions using OW2 ASM.
 * Separates genuine unmatched public/protected API removals from classes matched as relocated/unshaded
 * inside companion JARs on the post-update classpath.
 */
public record BytecodeDiffResult(
        String artifactGa,
        String previousVersion,
        String newVersion,
        String status,
        String note,
        int prePublicClasses,
        int postPublicClasses,
        int totalChangesCount,
        List<ApiChange> changes,
        int totalRelocatedClasses,
        List<RelocatedClass> relocatedClasses
) {
    /**
     * Backwards-compatible constructor for callers with no relocation findings.
     */
    public BytecodeDiffResult(
            String artifactGa,
            String previousVersion,
            String newVersion,
            String status,
            String note,
            int prePublicClasses,
            int postPublicClasses,
            int totalChangesCount,
            List<ApiChange> changes
    ) {
        this(artifactGa, previousVersion, newVersion, status, note,
                prePublicClasses, postPublicClasses, totalChangesCount, changes, 0, List.of());
    }

    public enum ChangeType {
        REMOVED_CLASS,
        REMOVED_CONSTRUCTOR,
        REMOVED_METHOD,
        REMOVED_FIELD
    }

    public record ApiChange(
            ChangeType type,
            String ownerClass,
            String memberName,
            String descriptor,
            String signatureDisplay
    ) {}

    /**
     * A class removed from the updated JAR whose matching class name/suffix was located
     * inside a post-update companion JAR (e.g., shaded/internal package unshaded into a transitive dependency).
     */
    public record RelocatedClass(
            String originalClass,
            String relocatedClass,
            String targetArtifactGa,
            String targetVersion,
            boolean exactMemberMatch
    ) {}
}
