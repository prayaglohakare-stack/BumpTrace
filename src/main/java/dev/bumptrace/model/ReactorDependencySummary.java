package dev.bumptrace.model;

import java.util.List;

/**
 * Reactor-wide multi-module dependency-tree and dependency-diff models.
 * Preserves per-module identity (Maven coordinate + relative POM path) and partial-coverage honesty.
 */
public record ReactorDependencySummary(
        String reactorRootId,
        int modulesDiscovered,
        int modulesAnalyzed,
        int modulesFailed,
        int affectedModules,
        boolean partialCoverage,
        List<ModuleDependencyDiff> modules
) {
    public ReactorDependencySummary {
        reactorRootId = reactorRootId == null ? "" : reactorRootId;
        modules = modules == null ? List.of() : List.copyOf(modules);
    }

    public enum ModuleStatus {
        ANALYZED,
        PARTIAL,
        FAILED
    }

    /**
     * Captured dependency tree (or failure reason) for a single Maven reactor module.
     */
    public record ModuleTreeResult(
            String moduleId,
            String artifactKey,
            String relativeModulePath,
            String pomPath,
            ModuleStatus status,
            DependencyNode tree,
            String error
    ) {
        public ModuleTreeResult {
            moduleId = moduleId == null ? "" : moduleId;
            artifactKey = artifactKey == null ? "" : artifactKey;
            relativeModulePath = relativeModulePath == null ? "." : relativeModulePath;
            pomPath = pomPath == null ? "" : pomPath;
            error = error == null ? "" : error;
        }

        public boolean isAnalyzed() {
            return status == ModuleStatus.ANALYZED && tree != null;
        }
    }

    /**
     * Captured dependency trees for all discovered modules in a Maven reactor.
     */
    public record ReactorTreeResult(
            String reactorRootId,
            List<ModuleTreeResult> modules
    ) {
        public ReactorTreeResult {
            reactorRootId = reactorRootId == null ? "" : reactorRootId;
            modules = modules == null ? List.of() : List.copyOf(modules);
        }

        public boolean isMultiModule() {
            return modules.size() > 1;
        }

        public int analyzedCount() {
            return (int) modules.stream().filter(ModuleTreeResult::isAnalyzed).count();
        }

        public int failedCount() {
            return (int) modules.stream().filter(m -> !m.isAnalyzed()).count();
        }

        public boolean hasFailures() {
            return failedCount() > 0;
        }

        public DependencyNode firstAnalyzedTree() {
            return modules.stream()
                    .filter(ModuleTreeResult::isAnalyzed)
                    .map(ModuleTreeResult::tree)
                    .findFirst()
                    .orElse(null);
        }
    }

    /**
     * Module-specific comparison between pre-update and breaking-update dependency trees.
     */
    public record ModuleDependencyDiff(
            String moduleId,
            String artifactKey,
            String relativeModulePath,
            String pomPath,
            ModuleStatus status,
            DependencyDiff diff,
            String error
    ) {
        public ModuleDependencyDiff {
            moduleId = moduleId == null ? "" : moduleId;
            artifactKey = artifactKey == null ? "" : artifactKey;
            relativeModulePath = relativeModulePath == null ? "." : relativeModulePath;
            pomPath = pomPath == null ? "" : pomPath;
            error = error == null ? "" : error;
        }

        public boolean hasChanges() {
            return diff != null && (!diff.changed().isEmpty() || !diff.added().isEmpty() || !diff.removed().isEmpty());
        }
    }
}
