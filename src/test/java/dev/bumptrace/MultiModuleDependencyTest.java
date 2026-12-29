package dev.bumptrace;

import dev.bumptrace.experiment.CounterfactualInvestigator;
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
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
import dev.bumptrace.model.ReactorDependencySummary.ModuleTreeResult;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.resolver.MavenTreeResolver.DiscoveredModule;
import dev.bumptrace.runner.BuildRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class MultiModuleDependencyTest {

    @TempDir
    Path tempDir;

    private final DependencyDiffer differ = new DependencyDiffer();

    @Test
    void parsesIndependentModuleOutputsAndPreservesIdentity() throws IOException {
        Path root = tempDir.resolve("reactor");
        Path modA = root.resolve("api");
        Path modB = root.resolve("impl");
        Files.createDirectories(modA.resolve("target"));
        Files.createDirectories(modB.resolve("target"));

        String relOut = "target/bt-tree-test.txt";
        Files.writeString(modA.resolve(relOut),
                "com.example:api:jar:1.0\n+- org.slf4j:slf4j-api:jar:1.7.36:compile\n");
        Files.writeString(modB.resolve(relOut),
                "com.example:impl:jar:1.0\n+- com.example:api:jar:1.0:compile\n+- org.slf4j:slf4j-api:jar:2.0.4:compile\n");

        List<DiscoveredModule> mods = List.of(
                new DiscoveredModule("com.example:api", "com.example:api", "api", modA, modA.resolve("pom.xml")),
                new DiscoveredModule("com.example:impl", "com.example:impl", "impl", modB, modB.resolve("pom.xml"))
        );

        List<ModuleTreeResult> parsed = MavenTreeResolver.parseModuleOutputFiles(mods, relOut, 0, "");
        assertEquals(2, parsed.size());
        assertTrue(parsed.get(0).isAnalyzed());
        assertTrue(parsed.get(1).isAnalyzed());
        assertEquals("com.example:api", parsed.get(0).artifactKey());
        assertEquals("api", parsed.get(0).relativeModulePath());
        assertEquals("com.example:impl", parsed.get(1).artifactKey());
        assertEquals("1.7.36", parsed.get(0).tree().flatten().get(0).coord().version());
        assertEquals("2.0.4", parsed.get(1).tree().flatten().get(1).coord().version());
    }

    @Test
    void comparesModuleSpecificChangesAndAggregatesWithoutDuplicates() {
        DependencyNode preApi = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.demo:api:jar:1.0",
                "+- org.projectlombok:lombok:jar:1.18.0:provided"));
        DependencyNode postApi = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.demo:api:jar:1.0",
                "+- org.projectlombok:lombok:jar:1.18.24:provided"));

        DependencyNode preImpl = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.demo:impl:jar:1.0",
                "+- org.projectlombok:lombok:jar:1.18.0:provided",
                "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        DependencyNode postImpl = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.demo:impl:jar:1.0",
                "+- org.projectlombok:lombok:jar:1.18.24:provided",
                "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));

        DependencyNode preDet = MavenTreeResolver.parseDependencyTreeText(List.of("dev.demo:detections:jar:1.0"));
        DependencyNode postDet = MavenTreeResolver.parseDependencyTreeText(List.of("dev.demo:detections:jar:1.0"));

        ReactorTreeResult pre = new ReactorTreeResult("dev.demo:root", List.of(
                new ModuleTreeResult("dev.demo:api", "dev.demo:api", "api", "api/pom.xml", ModuleStatus.ANALYZED, preApi, ""),
                new ModuleTreeResult("dev.demo:impl", "dev.demo:impl", "impl", "impl/pom.xml", ModuleStatus.ANALYZED, preImpl, ""),
                new ModuleTreeResult("dev.demo:detections", "dev.demo:detections", "detections", "detections/pom.xml", ModuleStatus.ANALYZED, preDet, "")
        ));
        ReactorTreeResult post = new ReactorTreeResult("dev.demo:root", List.of(
                new ModuleTreeResult("dev.demo:api", "dev.demo:api", "api", "api/pom.xml", ModuleStatus.ANALYZED, postApi, ""),
                new ModuleTreeResult("dev.demo:impl", "dev.demo:impl", "impl", "impl/pom.xml", ModuleStatus.ANALYZED, postImpl, ""),
                new ModuleTreeResult("dev.demo:detections", "dev.demo:detections", "detections", "detections/pom.xml", ModuleStatus.ANALYZED, postDet, "")
        ));

        ReactorDependencySummary summary = differ.diffReactor(pre, post, "unit-test");
        assertEquals(3, summary.modulesDiscovered());
        assertEquals(3, summary.modulesAnalyzed());
        assertEquals(0, summary.modulesFailed());
        assertEquals(2, summary.affectedModules());
        assertFalse(summary.partialCoverage());

        DependencyDiff agg = differ.aggregate(summary, "unit-test");
        assertEquals(1, agg.changed().size(), "Shared lombok change across 2 modules must deduplicate to 1 reactor candidate");
        assertEquals("org.projectlombok:lombok", agg.changed().get(0).gaKey());
        assertEquals("1.18.0", agg.changed().get(0).previousVersion());
        assertEquals("1.18.24", agg.changed().get(0).newVersion());
    }

    @Test
    void handlesMissingAndMalformedModuleOutputsAsPartialCoverage() throws IOException {
        Path root = tempDir.resolve("partial-reactor");
        Path okMod = root.resolve("ok");
        Path missingMod = root.resolve("missing");
        Path badMod = root.resolve("bad");
        Files.createDirectories(okMod.resolve("target"));
        Files.createDirectories(missingMod);
        Files.createDirectories(badMod.resolve("target"));

        String relOut = "target/bt-tree.txt";
        Files.writeString(okMod.resolve(relOut), "com.example:ok:jar:1.0\n");
        Files.writeString(badMod.resolve(relOut), "NOT_A_VALID_MAVEN_COORD\n");

        List<DiscoveredModule> mods = List.of(
                new DiscoveredModule("com.example:ok", "com.example:ok", "ok", okMod, okMod.resolve("pom.xml")),
                new DiscoveredModule("com.example:missing", "com.example:missing", "missing", missingMod, missingMod.resolve("pom.xml")),
                new DiscoveredModule("com.example:bad", "com.example:bad", "bad", badMod, badMod.resolve("pom.xml"))
        );

        List<ModuleTreeResult> res = MavenTreeResolver.parseModuleOutputFiles(mods, relOut, 1, "[ERROR] boom");
        assertEquals(ModuleStatus.ANALYZED, res.get(0).status());
        assertEquals(ModuleStatus.FAILED, res.get(1).status());
        assertTrue(res.get(1).error().contains("missing"));
        assertEquals(ModuleStatus.FAILED, res.get(2).status());
        assertTrue(res.get(2).error().contains("Malformed"));

        ReactorTreeResult r = new ReactorTreeResult("com.example:root", res);
        ReactorDependencySummary diff = differ.diffReactor(r, r, "unit-test");
        assertTrue(diff.partialCoverage());
        assertEquals(1, diff.modulesAnalyzed());
        assertEquals(2, diff.modulesFailed());
    }

    @Test
    void reportsUnmatchedAndAmbiguousModulesExplicitly() {
        DependencyNode empty = MavenTreeResolver.parseDependencyTreeText(List.of("com.example:dup:jar:1.0"));
        ReactorTreeResult pre = new ReactorTreeResult("com.example:root", List.of(
                new ModuleTreeResult("com.example:dup", "com.example:dup", "sub1", "sub1/pom.xml", ModuleStatus.ANALYZED, empty, ""),
                new ModuleTreeResult("com.example:dup", "com.example:dup", "sub2", "sub2/pom.xml", ModuleStatus.ANALYZED, empty, ""),
                new ModuleTreeResult("com.example:removed", "com.example:removed", "old-mod", "old-mod/pom.xml", ModuleStatus.ANALYZED, empty, "")
        ));
        ReactorTreeResult post = new ReactorTreeResult("com.example:root", List.of(
                new ModuleTreeResult("com.example:dup", "com.example:dup", "sub-renamed", "sub-renamed/pom.xml", ModuleStatus.ANALYZED, empty, ""),
                new ModuleTreeResult("com.example:added", "com.example:added", "new-mod", "new-mod/pom.xml", ModuleStatus.ANALYZED, empty, "")
        ));

        ReactorDependencySummary summary = differ.diffReactor(pre, post, "unit-test");
        assertTrue(summary.partialCoverage());
        assertTrue(summary.modules().stream().anyMatch(m -> m.error().contains("Ambiguous")));
        assertTrue(summary.modules().stream().anyMatch(m -> m.error().contains("unmatched in pre-update")));
        assertTrue(summary.modules().stream().anyMatch(m -> m.error().contains("unmatched in breaking")));
    }

    @Test
    void handlesSingleModuleReactorAndZeroDependencies() {
        DependencyNode single = MavenTreeResolver.parseDependencyTreeText(List.of("com.example:solo:jar:1.0"));
        ReactorTreeResult r = new ReactorTreeResult("com.example:solo", List.of(
                new ModuleTreeResult("com.example:solo", "com.example:solo", ".", "pom.xml", ModuleStatus.ANALYZED, single, "")
        ));
        assertFalse(r.isMultiModule());
        ReactorDependencySummary diff = differ.diffReactor(r, r, "unit-test");
        assertEquals(1, diff.modulesDiscovered());
        assertEquals(1, diff.modulesAnalyzed());
        assertEquals(0, diff.affectedModules());
        assertFalse(diff.partialCoverage());
    }

    @Test
    void counterfactualDowngradesToInconclusiveWhenAnyReactorModuleCannotBeVerified() throws IOException {
        Path proj = tempDir.resolve("cf-multi");
        Files.createDirectories(proj);
        Files.writeString(proj.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>root</artifactId><version>1.0</version>"
                        + "<dependencies><dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>2.0.4</version></dependency></dependencies></project>");

        BuildRunner alwaysPass = new BuildRunner() {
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

        BuildOutcome pre = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "mvn verify", "TEST", "21", List.of(), "", "");
        BuildOutcome brk = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.TEST_FAILURE, 1, 10, "mvn verify", "TEST", "21", List.of("err"), "", "");
        DependencyChange ch = new DependencyChange("org.slf4j:slf4j-api", "org.slf4j", "slf4j-api", "",
                "1.7.36", "2.0.4", "compile", "compile", true, 1, 1,
                List.of("g:root", "org.slf4j:slf4j-api"), List.of("g:root", "org.slf4j:slf4j-api"), ChangeKind.VERSION_CHANGED);
        // Include a duplicate candidate entry to also verify no duplicate POM patch is executed.
        DependencyDiff diff = new DependencyDiff("test", 1, 1, List.of(ch, ch), List.of(), List.of());

        DependencyNode revertedNode = MavenTreeResolver.parseDependencyTreeText(List.of(
                "g:api:jar:1.0", "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        CounterfactualInvestigator partialInv = new CounterfactualInvestigator(
                alwaysPass, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("g:root", List.of(
                        new ModuleTreeResult("g:api", "g:api", "api", "api/pom.xml", ModuleStatus.ANALYZED, revertedNode, ""),
                        new ModuleTreeResult("g:impl", "g:impl", "impl", "impl/pom.xml", ModuleStatus.FAILED, null, "resolution failed")
                )), null, 2);

        List<ExperimentResult> results = partialInv.investigate(proj, pre, brk, diff, List.of("verify"));
        assertEquals(1, results.size(), "Duplicate candidate must be skipped");
        assertEquals(Verdict.INCONCLUSIVE, results.get(0).verdict(),
                "Even if one module verified and build passed, failed module must force INCONCLUSIVE");
        assertFalse(results.get(0).patchVerified());
        assertTrue(results.get(0).patchVerificationNote().contains("g:impl"));
    }

    @Test
    void realSyntheticThreeModuleMavenReactorCapturesIndependentTrees() throws Exception {
        Path preRoot = createSyntheticReactor(tempDir.resolve("syn-pre"), "1.7.36");
        Path postRoot = createSyntheticReactor(tempDir.resolve("syn-post"), "2.0.4");

        Path m2 = Path.of(System.getProperty("user.home"), ".m2", "repository");
        Path javaHome = Path.of(System.getProperty("java.home"));
        // offline=false so clean CI runners can fetch maven-dependency-plugin:3.8.1 and test artifacts not in BumpTrace's pom.xml.
        MavenTreeResolver resolver = new MavenTreeResolver(m2, "mvn", javaHome, false, 180);

        ReactorTreeResult preTree = resolver.resolveReactorTrees(preRoot);
        ReactorTreeResult postTree = resolver.resolveReactorTrees(postRoot);

        // Root + 3 child modules (mod-empty, mod-a, mod-b)
        assertEquals(4, preTree.modules().size(), () -> formatModuleDiagnostics("preTree", preTree));
        assertEquals(4, postTree.modules().size(), () -> formatModuleDiagnostics("postTree", postTree));
        assertEquals(4, preTree.analyzedCount(), () -> "All pre modules must resolve cleanly:\n" + formatModuleDiagnostics("preTree", preTree));
        assertEquals(4, postTree.analyzedCount(), () -> "All post modules must resolve cleanly:\n" + formatModuleDiagnostics("postTree", postTree));
        assertFalse(preTree.hasFailures(), () -> formatModuleDiagnostics("preTree", preTree));
        assertFalse(postTree.hasFailures(), () -> formatModuleDiagnostics("postTree", postTree));

        // Confirm per-module temp files were cleaned up in finally across all modules.
        for (Path root : List.of(preRoot, postRoot)) {
            try (var stream = Files.walk(root)) {
                List<Path> leftovers = stream
                        .filter(p -> p.getFileName().toString().startsWith("bumptrace-tree-"))
                        .toList();
                assertTrue(leftovers.isEmpty(), "Temp dependency-tree files must be removed after analysis: " + leftovers);
            }
        }

        // Zero-dependency module has its own independent tree with 0 children.
        ModuleTreeResult emptyMod = preTree.modules().stream()
                .filter(m -> m.artifactKey().equals("dev.syn:mod-empty")).findFirst().orElseThrow();
        assertTrue(emptyMod.isAnalyzed());
        assertTrue(emptyMod.tree().children().isEmpty());

        ReactorDependencySummary summary = differ.diffReactor(preTree, postTree, "integration-test");
        assertEquals(4, summary.modulesDiscovered());
        assertEquals(4, summary.modulesAnalyzed());
        assertEquals(0, summary.modulesFailed());
        assertFalse(summary.partialCoverage());

        // Shared slf4j-api change affects both mod-a and mod-b; mod-empty unaffected.
        ModuleDependencyDiff modADiff = summary.modules().stream()
                .filter(m -> m.artifactKey().equals("dev.syn:mod-a")).findFirst().orElseThrow();
        ModuleDependencyDiff modBDiff = summary.modules().stream()
                .filter(m -> m.artifactKey().equals("dev.syn:mod-b")).findFirst().orElseThrow();
        ModuleDependencyDiff modEmptyDiff = summary.modules().stream()
                .filter(m -> m.artifactKey().equals("dev.syn:mod-empty")).findFirst().orElseThrow();

        assertEquals(1, modADiff.diff().changed().size());
        assertEquals("org.slf4j:slf4j-api", modADiff.diff().changed().get(0).gaKey());
        assertEquals(1, modBDiff.diff().changed().size());
        assertEquals("org.slf4j:slf4j-api", modBDiff.diff().changed().get(0).gaKey());
        assertFalse(modEmptyDiff.hasChanges());

        // Aggregate deduplicates the shared change while keeping mod-b's module-specific asm dep untouched.
        DependencyDiff agg = differ.aggregate(summary, "integration-test");
        assertEquals(1, agg.changed().size());
        assertEquals("org.slf4j:slf4j-api", agg.changed().get(0).gaKey());
        assertEquals("1.7.36", agg.changed().get(0).previousVersion());
        assertEquals("2.0.4", agg.changed().get(0).newVersion());
    }

    private static Path createSyntheticReactor(Path root, String slf4jVersion) throws IOException {
        Files.createDirectories(root.resolve("mod-empty"));
        Files.createDirectories(root.resolve("mod-a"));
        Files.createDirectories(root.resolve("mod-b"));

        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.syn</groupId>
                  <artifactId>reactor-root</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.slf4j</groupId>
                        <artifactId>slf4j-api</artifactId>
                        <version>%s</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                  <modules>
                    <module>mod-empty</module>
                    <module>mod-a</module>
                    <module>mod-b</module>
                  </modules>
                </project>
                """.formatted(slf4jVersion));

        Files.writeString(root.resolve("mod-empty/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.syn</groupId><artifactId>reactor-root</artifactId><version>1.0.0</version></parent>
                  <artifactId>mod-empty</artifactId>
                </project>
                """);

        Files.writeString(root.resolve("mod-a/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.syn</groupId><artifactId>reactor-root</artifactId><version>1.0.0</version></parent>
                  <artifactId>mod-a</artifactId>
                  <dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId></dependency>
                  </dependencies>
                </project>
                """);

        Files.writeString(root.resolve("mod-b/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.syn</groupId><artifactId>reactor-root</artifactId><version>1.0.0</version></parent>
                  <artifactId>mod-b</artifactId>
                  <dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId></dependency>
                    <dependency><groupId>org.ow2.asm</groupId><artifactId>asm</artifactId><version>9.11.1</version></dependency>
                  </dependencies>
                </project>
                """);

        return root;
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
}
