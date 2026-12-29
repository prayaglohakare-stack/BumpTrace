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
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
import dev.bumptrace.model.ReactorDependencySummary.ModuleTreeResult;
import dev.bumptrace.model.ReactorDependencySummary.ReactorTreeResult;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class Phase9dHardeningTest {

    @TempDir
    Path tempDir;

    private final DeclarationOwnershipResolver resolver = new DeclarationOwnershipResolver();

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
    @DisabledOnOs(OS.WINDOWS)
    void copyWorkspaceRejectsExternalSymlinkAndCopiesInternalSymlinkAsRegularFile() throws Exception {
        Path externalFile = tempDir.resolve("secret.txt");
        Files.writeString(externalFile, "do-not-copy");

        Path wsExt = tempDir.resolve("ws-ext");
        Files.createDirectories(wsExt);
        Files.writeString(wsExt.resolve("pom.xml"), "<project/>");
        Files.createSymbolicLink(wsExt.resolve("leak.txt"), externalFile);

        IOException ex = assertThrows(IOException.class, () -> CounterfactualInvestigator.copyWorkspace(wsExt, "ext"));
        assertTrue(ex.getMessage().contains("escaping source workspace"), ex.getMessage());
        assertEquals("do-not-copy", Files.readString(externalFile), "External file must remain untouched");

        Path wsInt = tempDir.resolve("ws-int");
        Files.createDirectories(wsInt);
        Files.writeString(wsInt.resolve("real.txt"), "hello");
        Files.createSymbolicLink(wsInt.resolve("link.txt"), wsInt.resolve("real.txt"));

        Path copied = CounterfactualInvestigator.copyWorkspace(wsInt, "int");
        try {
            assertTrue(Files.isRegularFile(copied.resolve("link.txt")));
            assertFalse(Files.isSymbolicLink(copied.resolve("link.txt")));
            assertEquals("hello", Files.readString(copied.resolve("link.txt")));
        } finally {
            CounterfactualInvestigator.deleteQuietly(copied);
        }
    }

    @Test
    void shouldSkipCopyPathNormalizesWindowsSeparators() {
        assertTrue(CounterfactualInvestigator.shouldSkipCopyPath(".git"));
        assertTrue(CounterfactualInvestigator.shouldSkipCopyPath(".git\\HEAD"));
        assertTrue(CounterfactualInvestigator.shouldSkipCopyPath("target"));
        assertTrue(CounterfactualInvestigator.shouldSkipCopyPath("target\\classes\\A.class"));
        assertTrue(CounterfactualInvestigator.shouldSkipCopyPath("mod-a\\target\\surefire-reports"));
        assertFalse(CounterfactualInvestigator.shouldSkipCopyPath("src\\main\\java\\App.java"));
    }

    @Test
    void detectsAddedRemovedAndScopeChangedUnrelatedDependenciesAsInconclusive() throws Exception {
        Path root = tempDir.resolve("sym-side");
        Files.createDirectories(root.resolve("mod-a"));
        Files.createDirectories(root.resolve("mod-b"));
        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9d</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <properties><slf4j.ver>2.0.4</slf4j.ver></properties>
                  <modules><module>mod-a</module><module>mod-b</module></modules>
                </project>
                """);
        String childXml = """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p9d</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>%s</artifactId>
                  <dependencies><dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>${slf4j.ver}</version></dependency></dependencies>
                </project>
                """;
        Files.writeString(root.resolve("mod-a/pom.xml"), childXml.formatted("mod-a"));
        Files.writeString(root.resolve("mod-b/pom.xml"), childXml.formatted("mod-b"));

        DependencyChange ch = new DependencyChange("org.slf4j:slf4j-api", "org.slf4j", "slf4j-api", "", "jar",
                "1.7.36", "2.0.4", "compile", "compile", true, 1, 1,
                List.of("dev.p9d:mod-a", "org.slf4j:slf4j-api"),
                List.of("dev.p9d:mod-a", "org.slf4j:slf4j-api"), ChangeKind.VERSION_CHANGED);
        DependencyDiff d = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        ReactorDependencySummary summary = new ReactorDependencySummary("dev.p9d:root", 2, 2, 0, 2, false, List.of(
                new ModuleDependencyDiff("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, d, ""),
                new ModuleDependencyDiff("dev.p9d:mod-b", "dev.p9d:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, d, "")
        ));

        DependencyNode preA = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:mod-a:jar:1.0", "+- org.slf4j:slf4j-api:jar:2.0.4:compile", "\\- com.example:old-trans:jar:1.0:compile"));
        DependencyNode preB = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:mod-b:jar:1.0", "\\- org.slf4j:slf4j-api:jar:2.0.4:compile"));
        ReactorTreeResult prePatch = new ReactorTreeResult("dev.p9d:root", List.of(
                new ModuleTreeResult("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, preA, ""),
                new ModuleTreeResult("dev.p9d:mod-b", "dev.p9d:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, preB, "")
        ));

        // 1. Unrelated ADDED transitive dependency
        DependencyNode postAddedA = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:mod-a:jar:1.0", "+- org.slf4j:slf4j-api:jar:1.7.36:compile", "+- com.example:old-trans:jar:1.0:compile", "\\- com.example:new-trans:jar:2.0:compile"));
        DependencyNode postB = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:mod-b:jar:1.0", "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        var invAdd = new CounterfactualInvestigator(ALWAYS_PASS, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("dev.p9d:root", List.of(
                        new ModuleTreeResult("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, postAddedA, ""),
                        new ModuleTreeResult("dev.p9d:mod-b", "dev.p9d:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, postB, "")
                )), null, 2);
        ExperimentResult rAdd = invAdd.investigate(root, passPre(), failBrk(), d, summary, prePatch, List.of("verify")).get(0);
        assertEquals(Verdict.INCONCLUSIVE, rAdd.verdict());
        assertTrue(rAdd.patchVerificationNote().contains("ADDED dev.p9d:mod-a:com.example:new-trans=2.0"), rAdd.patchVerificationNote());

        // 2. Unrelated REMOVED transitive dependency
        DependencyNode postRemovedA = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:mod-a:jar:1.0", "\\- org.slf4j:slf4j-api:jar:1.7.36:compile"));
        var invRem = new CounterfactualInvestigator(ALWAYS_PASS, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("dev.p9d:root", List.of(
                        new ModuleTreeResult("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, postRemovedA, ""),
                        new ModuleTreeResult("dev.p9d:mod-b", "dev.p9d:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, postB, "")
                )), null, 2);
        ExperimentResult rRem = invRem.investigate(root, passPre(), failBrk(), d, summary, prePatch, List.of("verify")).get(0);
        assertEquals(Verdict.INCONCLUSIVE, rRem.verdict());
        assertTrue(rRem.patchVerificationNote().contains("REMOVED dev.p9d:mod-a:com.example:old-trans=1.0"), rRem.patchVerificationNote());

        // 3. Unrelated SCOPE change
        DependencyNode postScopeA = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:mod-a:jar:1.0", "+- org.slf4j:slf4j-api:jar:1.7.36:compile", "\\- com.example:old-trans:jar:1.0:test"));
        var invScope = new CounterfactualInvestigator(ALWAYS_PASS, new PomPatcher(), 5, null,
                dir -> new ReactorTreeResult("dev.p9d:root", List.of(
                        new ModuleTreeResult("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, postScopeA, ""),
                        new ModuleTreeResult("dev.p9d:mod-b", "dev.p9d:mod-b", "mod-b", "mod-b/pom.xml", ModuleStatus.ANALYZED, postB, "")
                )), null, 2);
        ExperimentResult rScope = invScope.investigate(root, passPre(), failBrk(), d, summary, prePatch, List.of("verify")).get(0);
        assertEquals(Verdict.INCONCLUSIVE, rScope.verdict());
        assertTrue(rScope.patchVerificationNote().contains("SCOPE dev.p9d:mod-a:com.example:old-trans compile->test"), rScope.patchVerificationNote());
    }

    @Test
    void scansPluginVersionsPluginDepsPluginConfigAndSurfacesMalformedSiblingPom() throws Exception {
        Path root = tempDir.resolve("prop-scan");
        Files.createDirectories(root.resolve("mod-a"));
        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9d</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <properties><shared.ver>2.0.4</shared.ver></properties>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.example</groupId><artifactId>my-plugin</artifactId><version>${shared.ver}</version>
                        <dependencies><dependency><groupId>org.example</groupId><artifactId>plug-helper</artifactId><version>${shared.ver}</version></dependency></dependencies>
                        <configuration><arg>${shared.ver}</arg></configuration>
                      </plugin>
                    </plugins>
                  </build>
                  <modules><module>mod-a</module></modules>
                </project>
                """);
        Files.writeString(root.resolve("mod-a/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p9d</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>mod-a</artifactId>
                  <dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>${shared.ver}</version></dependency>
                    <dependency><groupId>org.example</groupId><artifactId>unrelated</artifactId><version>${shared.ver}</version></dependency>
                  </dependencies>
                </project>
                """);

        DependencyChange ch = new DependencyChange("org.slf4j:slf4j-api", "org.slf4j", "slf4j-api", "", "jar",
                "1.7.36", "2.0.4", "compile", "compile", true, 1, 1,
                List.of("dev.p9d:mod-a", "org.slf4j:slf4j-api"),
                List.of("dev.p9d:mod-a", "org.slf4j:slf4j-api"), ChangeKind.VERSION_CHANGED);
        DependencyDiff d = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        ReactorDependencySummary summary = new ReactorDependencySummary("dev.p9d:root", 2, 2, 0, 1, false, List.of(
                new ModuleDependencyDiff("dev.p9d:root", "dev.p9d:root", ".", "pom.xml", ModuleStatus.ANALYZED, new DependencyDiff("t", 0, 0, List.of(), List.of(), List.of()), ""),
                new ModuleDependencyDiff("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, d, "")
        ));

        PatchPlan plan = resolver.plan(root, ch, summary);
        assertTrue(plan.sharedPropertyUsers().contains("org.example:unrelated"));
        assertTrue(plan.sharedPropertyUsers().contains("plugin:org.example:my-plugin"));
        assertTrue(plan.sharedPropertyUsers().contains("plugin-dep:org.example:my-plugin->org.example:plug-helper"));
        assertTrue(plan.sharedPropertyUsers().contains("plugin-config:org.example:my-plugin"));

        // Malformed sibling POM must produce AMBIGUOUS instead of silent swallow
        Files.createDirectories(root.resolve("mod-bad"));
        Files.writeString(root.resolve("mod-bad/pom.xml"), "<broken");
        ReactorDependencySummary withBad = new ReactorDependencySummary("dev.p9d:root", 3, 2, 1, 1, true, List.of(
                new ModuleDependencyDiff("dev.p9d:root", "dev.p9d:root", ".", "pom.xml", ModuleStatus.ANALYZED, new DependencyDiff("t", 0, 0, List.of(), List.of(), List.of()), ""),
                new ModuleDependencyDiff("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, d, ""),
                new ModuleDependencyDiff("dev.p9d:mod-bad", "dev.p9d:mod-bad", "mod-bad", "mod-bad/pom.xml", ModuleStatus.FAILED, null, "bad")
        ));
        PatchPlan badPlan = resolver.plan(root, ch, withBad);
        assertFalse(badPlan.isPatchable());
        assertEquals(OwnershipConfidence.AMBIGUOUS, badPlan.confidence());
        assertTrue(badPlan.rationale().contains("mod-bad/pom.xml"));
    }

    @Test
    void rejectsStaleLiteralAndPropertyDeclarationsDisagreeingWithResolvedVersion() throws Exception {
        Path root = tempDir.resolve("stale-ver");
        Files.createDirectories(root.resolve("mod-a"));
        Files.writeString(root.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>dev.p9d</groupId><artifactId>root</artifactId><version>1.0</version><packaging>pom</packaging>
                  <modules><module>mod-a</module></modules>
                </project>
                """);
        Files.writeString(root.resolve("mod-a/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>dev.p9d</groupId><artifactId>root</artifactId><version>1.0</version></parent>
                  <artifactId>mod-a</artifactId>
                  <dependencies>
                    <dependency><groupId>org.slf4j</groupId><artifactId>slf4j-api</artifactId><version>1.9.9</version></dependency>
                  </dependencies>
                </project>
                """);

        DependencyChange ch = new DependencyChange("org.slf4j:slf4j-api", "org.slf4j", "slf4j-api", "", "jar",
                "1.7.36", "2.0.4", "compile", "compile", true, 1, 1,
                List.of("dev.p9d:mod-a", "org.slf4j:slf4j-api"),
                List.of("dev.p9d:mod-a", "org.slf4j:slf4j-api"), ChangeKind.VERSION_CHANGED);
        DependencyDiff d = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        ReactorDependencySummary summary = new ReactorDependencySummary("dev.p9d:root", 1, 1, 0, 1, false, List.of(
                new ModuleDependencyDiff("dev.p9d:mod-a", "dev.p9d:mod-a", "mod-a", "mod-a/pom.xml", ModuleStatus.ANALYZED, d, "")
        ));

        PatchPlan plan = resolver.plan(root, ch, summary);
        assertFalse(plan.isPatchable());
        assertEquals(OwnershipConfidence.AMBIGUOUS, plan.confidence());
        assertTrue(plan.rationale().contains("disagrees with resolved breaking version"));
    }

    @Test
    void distinguishesJarTestJarPomAndClassifiedDependenciesSharingGa() {
        DependencyNode pre = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:app:jar:1.0",
                "+- com.example:shared:jar:1.0:compile",
                "+- com.example:shared:test-jar:tests:1.0:test",
                "+- com.example:shared:pom:1.0:compile",
                "\\- com.example:shared:jar:shaded:1.0:compile"
        ));
        DependencyNode post = MavenTreeResolver.parseDependencyTreeText(List.of(
                "dev.p9d:app:jar:1.0",
                "+- com.example:shared:jar:2.0:compile",
                "+- com.example:shared:test-jar:tests:2.0:test",
                "+- com.example:shared:pom:2.0:compile",
                "\\- com.example:shared:jar:shaded:2.0:compile"
        ));

        DependencyDiff diff = new DependencyDiffer().diff(pre, post, "unit-test");
        assertEquals(4, diff.changed().size(), "All 4 distinct type/classifier slots must remain separate");
        assertEquals(4, diff.changed().stream().map(DependencyChange::identityKey).distinct().count());
    }
}
