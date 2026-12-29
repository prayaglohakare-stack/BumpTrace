package dev.bumptrace.model;

import java.util.List;
import java.util.Set;

/**
 * Models declaration ownership and safe patch targeting for multi-module Maven counterfactual experiments.
 */
public record PatchPlan(
        String candidateGa,
        String previousVersion,
        String newVersion,
        OwnershipConfidence confidence,
        List<PatchTarget> targets,
        Set<String> expectedModuleIds,
        List<String> sharedPropertyUsers,
        String rationale
) {
    public PatchPlan {
        targets = targets == null ? List.of() : List.copyOf(targets);
        expectedModuleIds = expectedModuleIds == null ? Set.of() : Set.copyOf(expectedModuleIds);
        sharedPropertyUsers = sharedPropertyUsers == null ? List.of() : List.copyOf(sharedPropertyUsers);
        rationale = rationale == null ? "" : rationale;
    }

    public boolean isPatchable() {
        return !targets.isEmpty()
                && confidence != OwnershipConfidence.AMBIGUOUS
                && confidence != OwnershipConfidence.UNSUPPORTED;
    }

    public enum OwnershipConfidence {
        UNIQUE,
        SHARED_INHERITED,
        MULTI_LOCAL,
        AMBIGUOUS,
        UNSUPPORTED
    }

    public enum SourceKind {
        DIRECT_VERSION,
        PROPERTY_VERSION,
        DEPENDENCY_MANAGEMENT,
        BOM_IMPORT,
        TRANSITIVE_UNMANAGED,
        PROFILE_CONTROLLED,
        AMBIGUOUS,
        UNKNOWN
    }

    public record DeclarationSource(
            SourceKind kind,
            String ownerModuleId,
            String ownerPomRelativePath,
            String propertyName,
            String rawVersionExpr,
            String note
    ) {
        public DeclarationSource {
            ownerModuleId = ownerModuleId == null ? "" : ownerModuleId;
            ownerPomRelativePath = ownerPomRelativePath == null ? "" : ownerPomRelativePath;
            propertyName = propertyName == null ? "" : propertyName;
            rawVersionExpr = rawVersionExpr == null ? "" : rawVersionExpr;
            note = note == null ? "" : note;
        }
    }

    public record PatchTarget(
            String ownerModuleId,
            String pomRelativePath,
            SourceKind sourceKind,
            String groupId,
            String artifactId,
            String classifier,
            String type,
            String targetVersion,
            String propertyName,
            boolean preferDirect
    ) {}
}
