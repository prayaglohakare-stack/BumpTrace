package dev.bumptrace.model;

import java.util.List;

/**
 * Bytecode-level API compatibility difference discovered between two JAR versions using OW2 ASM.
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
        List<ApiChange> changes
) {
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
}
