package dev.bumptrace;

import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.experiment.DeclarationOwnershipResolver;
import dev.bumptrace.experiment.PomPatcher;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.model.ExperimentResult.Verdict;
import dev.bumptrace.model.PatchPlan;
import dev.bumptrace.model.PatchPlan.OwnershipConfidence;
import dev.bumptrace.model.PatchPlan.SourceKind;
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
import dev.bumptrace.model.ReactorDependencySummary.ModuleTreeResult;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class ModuleLocalCounterfactualTest {

    @TempDir
    Path tempDir;

    private final DeclarationOwnershipResolver resolver = new DeclarationOwnershipResolver();
    private final DependencyDiffer differ = new DependencyDiffer();

    private static final BuildRunner ALWAYS_PASS = new BuildRunner() {
        @Override
        public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals) {
            return runBuild(label, projectDir, mavenGoals, null);
        }

        @Override
        public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals, Consumer<String> listener) {
            return new BuildOutcome(label, Status.PASS, FailureCategory.NONE, 0, 10, "mvn verify", "TEST", "21", List.of(), "", "ok");
        }

        @Override
        public String isolationMode() {
            return "TEST";
        }
    };

    private static BuildOutcome passPre() {
        return new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "mvn verify", "TEST", "21", List.of(), "", "");
    }

    private static BuildOutcome failBrk() {
        return new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.TEST_FAILURE, 1, 10, "mvn verify", "TEST", "21", List.of("err"), "", "");
    }

    @Test
    void rejectsPatchTargetEscapingWorkspace() {
        Path ws = tempDir.resolve("ws");
        Path outside = tempDir.resolve("outside-pom.xml");
        assertThrows(IOException.class, () -> DeclarationOwnershipResolver.ensureContained(ws, outside));
        assertThrows(IOException.class, () -> DeclarationOwnershipResolver.ensureContained(ws, ws.resolve("../outside-pom.xml")));
    }

    @Test
    void resolvesChildExplicitVersionAndVerifiesRealMavenReactor() throws Exception {
        Path pre = createBaseReactor(tempDir.resolve("child-pre"), """
                <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>1.7.36</version></dependency>
                """, "");
        Path brk = createBaseReactor(tempDir.resolve("child-brk"), """
                <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>2.0.4</version></dependency>
                """, "");

        MavenTreeResolver mtr = reactorTestResolver();
        ReactorTreeResult preTree = mtr.resolveReactorTrees(pre);
        ReactorTreeResult brkTree = mtr.resolveReactorTrees(brk);
        assertEquals(3, preTree.analyzedCount(), () -> "Pre reactor modules failed:\n" + formatModuleDiagnostics("preTree", preTree));
        assertEquals(3, brkTree.analyzedCount(), () -> "Breaking reactor modules failed:\n" + formatModuleDiagnostics("brkTree", brkTree));
        ReactorDependencySummary summary = differ.diffReactor(preTree, brkTree, "test");
        assertFalse(summary.partialCoverage(), () -> "Expected complete reactor coverage, got:\n" + formatSummaryDiagnostics(summary));
        DependencyDiff agg = differ.aggregate(summary, "test");
        assertFalse(agg.changed().isEmpty(), () -> "Expected slf4j-api change in aggregated diff:\n" + formatSummaryDiagnostics(summary));

        PatchPlan plan = resolver.plan(brk, agg.changed().get(0), summary);
        assertEquals(OwnershipConfidence.UNIQUE, plan.confidence());
        assertEquals(1, plan.targets().size());
        assertEquals("mod-a/pom.xml", plan.targets().get(0).pomRelativePath());
        assertEquals(SourceKind.DIRECT_VERSION, plan.targets().get(0).sourceKind());

        CounterfactualInvestigator inv = new CounterfactualInvestigator(
                ALWAYS_PASS, new PomPatcher(), 5, null, mtr::resolveReactorTrees, null, 2);
        List<ExperimentResult> res = inv.investigate(brk, passPre(), failBrk(), agg, summary, brkTree, List.of("verify"));
        assertEquals(1, res.size());
        assertEquals(Verdict.CONFIRMED_CAUSE, res.get(0).verdict());
        assertTrue(res.get(0).patchVerified());
        assertTrue(res.get(0).intervention().contains("[mod-a/pom.xml]"));
        // Source workspace must remain untouched
        assertTrue(Files.readString(brk.resolve("mod-a/pom.xml")).contains("2.0.4"));
    }

    @Test
    void resolvesChildDependencyManagementAndChildPropertyOverride() throws Exception {
        // Child dependencyManagement declaration
        Path dmRoot = tempDir.resolve("child-dm");
        Files.createDirectories(dmRoot.resolve("mod-a"));
        Files.writeString(dmRoot.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <modules><module>mod-a</module></modules>
                </project>
                """);
        Files.writeString(dmRoot.resolve("mod-a/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>mod-a</artifactId>
                  <dependencyManagement><dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>2.0.4</version></dependency>
                  </dependencies></dependencyManagement>
                  <dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId></dependency>
                  </dependencies>
                </project>
                """);

        DependencyChange ch = slf4jChange();
        ReactorDependencySummary dmSummary = singleAffectedSummary("dev.p9:mod-a", "mod-a", ch);
        PatchPlan dmPlan = resolver.plan(dmRoot, ch, dmSummary);
        assertEquals(SourceKind.DEPENDENCY_MANAGEMENT, dmPlan.targets().get(0).sourceKind());
        assertEquals("mod-a/pom.xml", dmPlan.targets().get(0).pomRelativePath());

        // Child property overriding parent property
        Path propRoot = tempDir.resolve("child-prop");
        Files.createDirectories(propRoot.resolve("mod-a"));
        Files.writeString(propRoot.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <properties><slf4j.ver>1.7.36</slf4j.ver></properties>
                  <modules><module>mod-a</module></modules>
                </project>
                """);
        Files.writeString(propRoot.resolve("mod-a/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>mod-a</artifactId>
                  <properties><slf4j.ver>2.0.4</slf4j.ver></properties>
                  <dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>${slf4j.ver}</version></dependency>
                  </dependencies>
                </project>
                """);

        PatchPlan propPlan = resolver.plan(propRoot, ch, dmSummary);
        assertEquals(SourceKind.PROPERTY_VERSION, propPlan.targets().get(0).sourceKind());
        assertEquals("mod-a/pom.xml", propPlan.targets().get(0).pomRelativePath());
        assertEquals("slf4j.ver", propPlan.targets().get(0).propertyName());
    }

    @Test
    void patchesParentPropertyOnceAndMultipleIndependentChildDeclarationsSeparately() throws Exception {
        // Parent property controlling 2 child modules -> 1 patch target on root pom.xml
        Path parentProp = tempDir.resolve("parent-prop");
        Files.createDirectories(parentProp.resolve("mod-a"));
        Files.createDirectories(parentProp.resolve("mod-b"));
        Files.writeString(parentProp.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <properties><slf4j.ver>2.0.4</slf4j.ver></properties>
                  <modules><module>mod-a</module><module>mod-b</module></modules>
                </project>
                """);
        String propDep = "<dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>${slf4j.ver}</version></dependency>";
        writeChild(parentProp, "mod-a", propDep);
        writeChild(parentProp, "mod-b", propDep);

        DependencyChange ch = slf4jChange();
        ReactorDependencySummary twoModSummary = twoAffectedSummary(ch);
        PatchPlan parentPlan = resolver.plan(parentProp, ch, twoModSummary);
        assertEquals(OwnershipConfidence.SHARED_INHERITED, parentPlan.confidence());
        assertEquals(1, parentPlan.targets().size());
        assertEquals("pom.xml", parentPlan.targets().get(0).pomRelativePath());
        assertEquals("slf4j.ver", parentPlan.targets().get(0).propertyName());

        // Independent explicit versions in 2 child modules -> 2 child patch targets in 1 workspace
        Path multiLocal = tempDir.resolve("multi-local");
        Files.createDirectories(multiLocal.resolve("mod-a"));
        Files.createDirectories(multiLocal.resolve("mod-b"));
        Files.writeString(multiLocal.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <modules><module>mod-a</module><module>mod-b</module></modules>
                </project>
                """);
        String litDep = "<dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>2.0.4</version></dependency>";
        writeChild(multiLocal, "mod-a", litDep);
        writeChild(multiLocal, "mod-b", litDep);

        PatchPlan localPlan = resolver.plan(multiLocal, ch, twoModSummary);
        assertEquals(OwnershipConfidence.MULTI_LOCAL, localPlan.confidence());
        assertEquals(2, localPlan.targets().size());
        assertTrue(localPlan.targets().stream().allMatch(t -> t.pomRelativePath().startsWith("mod-")));
    }

    @Test
    void skipsBomManagedAndProfileControlledDeclarationsAsInconclusive() throws Exception {
        DependencyChange ch = slf4jChange();
        ReactorDependencySummary summary = singleAffectedSummary("dev.p9:mod-a", "mod-a", ch);

        // BOM import
        Path bomRoot = tempDir.resolve("bom-root");
        Files.createDirectories(bomRoot.resolve("mod-a"));
        Files.writeString(bomRoot.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <dependencyManagement><dependencies>
                    <dependency><groupId>org.example</groupId><artifactId>bom</artifactId><version>1.0</version><type>pom</type><scope>import</scope></dependency>
                  </dependencies></dependencyManagement>
                  <modules><module>mod-a</module></modules>
                </project>
                """);
        writeChild(bomRoot, "mod-a", "<dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId></dependency>");
        PatchPlan bomPlan = resolver.plan(bomRoot, ch, summary);
        assertFalse(bomPlan.isPatchable());
        assertEquals(OwnershipConfidence.UNSUPPORTED, bomPlan.confidence());
        assertTrue(bomPlan.rationale().contains("BOM_IMPORT"));

        // Profile-controlled declaration
        Path profRoot = tempDir.resolve("prof-root");
        Files.createDirectories(profRoot.resolve("mod-a"));
        Files.writeString(profRoot.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <modules><module>mod-a</module></modules>
                </project>
                """);
        Files.writeString(profRoot.resolve("mod-a/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>mod-a</artifactId>
                  <profiles><profile><id>p1</id><dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>2.0.4</version></dependency>
                  </dependencies></profile></profiles>
                </project>
                """);
        PatchPlan profPlan = resolver.plan(profRoot, ch, summary);
        assertFalse(profPlan.isPatchable());
        assertEquals(OwnershipConfidence.UNSUPPORTED, profPlan.confidence());
        assertTrue(profPlan.rationale().contains("PROFILE_CONTROLLED"));
    }

    @Test
    void rejectsPartialEffectAndDetectsSharedPropertySideEffectsAndFailedModules() throws Exception {
        Path root = tempDir.resolve("neg-cases");
        Files.createDirectories(root.resolve("mod-a"));
        Files.createDirectories(root.resolve("mod-b"));
        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <properties><slf4j.ver>2.0.4</slf4j.ver></properties>
                  <modules><module>mod-a</module><module>mod-b</module></modules>
                </project>
                """);
        String dep = "<dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>${slf4j.ver}</version></dependency>";
        writeChild(root, "mod-a", dep);
        writeChild(root, "mod-b", dep);

        DependencyChange ch = slf4jChange();
        ReactorDependencySummary summary = twoAffectedSummary(ch);
        DependencyDiff agg = new DependencyDiff("test", 2, 2, List.of(ch), List.of(), List.of());

        // Case 1: Only mod-a reverted, mod-b stays at 2.0.4 -> PATCH_NOT_EFFECTIVE
        DependencyNode modAPrev = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p9:mod-a:jar:1.0", "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        DependencyNode modBNew = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p9:mod-b:jar:1.0", "\\- org.slf4j:slf4j-api:jar:2.0.4:compile"));
        CounterfactualInvestigator partialEff = new CounterfactualInvestigator(ALWAYS_PASS, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("dev.p9:root", List.of(
                        new ModuleTreeResult("dev.p9:mod-a", "dev.p9:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, modAPrev, ""),
                        new ModuleTreeResult("dev.p9:mod-b", "dev.p9:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, modBNew, "")
                )), null, 2);
        var r1 = partialEff.investigate(root, passPre(), failBrk(), agg, summary, null, List.of("verify"));
        assertEquals(Verdict.PATCH_NOT_EFFECTIVE, r1.get(0).verdict());

        // Case 2: Shared property also changes unrelated org.ow2.asm:asm -> disclosed & INCONCLUSIVE
        DependencyNode preA = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p9:mod-a:jar:1.0", "+- org.slf4j:slf4j-api:jar:2.0.4:compile", "\\- org.ow2.asm:asm:jar:9.11.1:compile"));
        DependencyNode postA = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p9:mod-a:jar:1.0", "+- org.slf4j:slf4j-api:jar:1.7.36:compile", "\\- org.ow2.asm:asm:jar:9.10.0:compile"));
        DependencyNode preB = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p9:mod-b:jar:1.0", "\\- org.slf4j:slf4j-api:jar:2.0.4:compile"));
        DependencyNode postB = MavenTreeResolver.parseDependencyTreeText(List.of("dev.p9:mod-b:jar:1.0", "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        ReactorTreeResult prePatch = new ReactorTreeResult("dev.p9:root", List.of(
                new ModuleTreeResult("dev.p9:mod-a", "dev.p9:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, preA, ""),
                new ModuleTreeResult("dev.p9:mod-b", "dev.p9:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, preB, "")
        ));
        CounterfactualInvestigator sideEffectInv = new CounterfactualInvestigator(ALWAYS_PASS, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("dev.p9:root", List.of(
                        new ModuleTreeResult("dev.p9:mod-a", "dev.p9:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, postA, ""),
                        new ModuleTreeResult("dev.p9:mod-b", "dev.p9:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, postB, "")
                )), null, 2);
        var r2 = sideEffectInv.investigate(root, passPre(), failBrk(), agg, summary, prePatch, List.of("verify"));
        assertEquals(Verdict.INCONCLUSIVE, r2.get(0).verdict());
        assertTrue(r2.get(0).patchVerificationNote().contains("org.ow2.asm:asm"));

        // Case 3: Failed module during verification -> INCONCLUSIVE
        CounterfactualInvestigator failedModInv = new CounterfactualInvestigator(ALWAYS_PASS, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("dev.p9:root", List.of(
                        new ModuleTreeResult("dev.p9:mod-a", "dev.p9:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, modAPrev, ""),
                        new ModuleTreeResult("dev.p9:mod-b", "dev.p9:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.FAILED, null, "offline failure")
                )), null, 2);
        var r3 = failedModInv.investigate(root, passPre(), failBrk(), agg, summary, null, List.of("verify"));
        assertEquals(Verdict.INCONCLUSIVE, r3.get(0).verdict());
        assertFalse(r3.get(0).patchVerified());
    }

    private static MavenTreeResolver reactorTestResolver() {
        // offline=false so clean CI runners can fetch maven-dependency-plugin:3.8.1 and test artifacts not in BumpTrace's pom.xml.
        return new MavenTreeResolver(
                Path.of(System.getProperty("user.home"), ".m2", "repository"),
                "mvn", Path.of(System.getProperty("java.home")), false, 180);
    }

    private static String formatModuleDiagnostics(String label, ReactorTreeResult reactor) {
        StringBuilder sb = new StringBuilder(label).append(" (")
                .append(reactor.analyzedCount()).append("/").append(reactor.modules().size()).append(" analyzed):\n");
        for (ModuleTreeResult m : reactor.modules()) {
            sb.append("  - ").append(m.moduleId())
                    .append(" [").append(m.relativeModulePath()).append("]: ")
                    .append(m.status());
            if (!m.error().isBlank()) {
                sb.append(" — ").append(m.error());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String formatSummaryDiagnostics(ReactorDependencySummary summary) {
        StringBuilder sb = new StringBuilder("summary (")
                .append(summary.modulesAnalyzed()).append("/").append(summary.modulesDiscovered())
                .append(" analyzed, affected=").append(summary.affectedModules())
                .append(", partial=").append(summary.partialCoverage()).append("):\n");
        for (ModuleDependencyDiff m : summary.modules()) {
            sb.append("  - ").append(m.moduleId())
                    .append(" [").append(m.relativeModulePath()).append("]: ")
                    .append(m.status());
            if (!m.error().isBlank()) {
                sb.append(" — ").append(m.error());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static DependencyChange slf4jChange() {
        return new DependencyChange("org.slf4j:slf4j-api", "org.slf4j", "slf4j-api", "",
                "1.7.36", "2.0.4", "compile", "compile", true, 1, 1,
                List.of("dev.p9:mod-a", "org.slf4j:slf4j-api"),
                List.of("dev.p9:mod-a", "org.slf4j:slf4j-api"), ChangeKind.VERSION_CHANGED);
    }

    private static ReactorDependencySummary singleAffectedSummary(String modId, String relPath, DependencyChange ch) {
        DependencyDiff d = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        return new ReactorDependencySummary("dev.p9:root", 2, 2, 0, 1, false, List.of(
                new ModuleDependencyDiff("dev.p9:root", "dev.p9:root", ".", "pom.xml", ModuleStatus.ANALYZED,
                        new DependencyDiff("test", 0, 0, List.of(), List.of(), List.of()), ""),
                new ModuleDependencyDiff(modId, modId, relPath, relPath + "/pom.xml", ModuleStatus.ANALYZED, d, "")
        ));
    }

    private static ReactorDependencySummary twoAffectedSummary(DependencyChange ch) {
        DependencyDiff d = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        return new ReactorDependencySummary("dev.p9:root", 3, 3, 0, 2, false, List.of(
                new ModuleDependencyDiff("dev.p9:root", "dev.p9:root", ".", "pom.xml", ModuleStatus.ANALYZED,
                        new DependencyDiff("test", 0, 0, List.of(), List.of(), List.of()), ""),
                new ModuleDependencyDiff("dev.p9:mod-a", "dev.p9:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, d, ""),
                new ModuleDependencyDiff("dev.p9:mod-b", "dev.p9:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, d, "")
        ));
    }

    private static Path createBaseReactor(Path root, String modADep, String modBDep) throws IOException {
        Files.createDirectories(root.resolve("mod-a"));
        Files.createDirectories(root.resolve("mod-b"));
        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <modules><module>mod-a</module><module>mod-b</module></modules>
                </project>
                """);
        writeChild(root, "mod-a", modADep);
        writeChild(root, "mod-b", modBDep);
        return root;
    }

    private static void writeChild(Path root, String name, String depXml) throws IOException {
        Files.writeString(root.resolve(name).resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p9</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>%s</artifactId>
                  <dependencies>%s</dependencies>
                </project>
                """.formatted(name, depXml));
    }
}
