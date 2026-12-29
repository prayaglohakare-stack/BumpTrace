package dev.bumptrace.model;

import java.util.List;

/**
 * Bytecode-level compatibility difference discovered between two JAR versions using OW2 ASM.
 * Separates unmatched removed signatures from relocated/unshaded classes, methods moved to
 * superclasses inside the post JAR, and covariant overrides backed by JVM bridge methods.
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
        List<RelocatedClass> relocatedClasses,
        int totalMovedToSuperclass,
        int totalBridgeMatched
) {
    /**
     * Backwards-compatible constructor for callers with no relocation/inheritance findings.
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
                prePublicClasses, postPublicClasses, totalChangesCount, changes, 0, List.of(), 0, 0);
    }

    /**
     * Backwards-compatible constructor for callers with relocation findings only.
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
            List<ApiChange> changes,
            int totalRelocatedClasses,
            List<RelocatedClass> relocatedClasses
    ) {
        this(artifactGa, previousVersion, newVersion, status, note,
                prePublicClasses, postPublicClasses, totalChangesCount, changes,
                totalRelocatedClasses, relocatedClasses, 0, 0);
    }

    public enum ChangeType {
        REMOVED_CLASS,
        REMOVED_CONSTRUCTOR,
        REMOVED_METHOD,
        REMOVED_FIELD,
        MODIFIER_CHANGED,
        NEW_ABSTRACT_METHOD,
        SUPERCLASS_CHANGED,
        INTERFACES_CHANGED
    }

    public record ApiChange(
            ChangeType type,
            String ownerClass,
            String memberName,
            String descriptor,
            String signatureDisplay
    ) {}

    /**
     * A class missing from the updated JAR whose matching class name/suffix was located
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
