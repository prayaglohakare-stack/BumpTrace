package dev.bumptrace;

import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DependencyDifferTest {

    private final DependencyDiffer differ = new DependencyDiffer();

    @Test
    void detectsDirectTransitiveAddedAndRemovedChanges() {
        List<String> preLines = List.of(
                "com.example:app:jar:1.0.0",
                "+- org.yaml:snakeyaml:jar:1.24:compile",
                "+- com.example:lib-a:jar:1.0.0:compile",
                "|  \\- com.example:transitive-x:jar:2.0.0:compile",
                "\\- com.example:legacy:jar:0.9.0:compile"
        );
        List<String> postLines = List.of(
                "com.example:app:jar:1.0.0",
                "+- org.yaml:snakeyaml:jar:2.0:compile",
                "+- com.example:lib-a:jar:1.0.0:compile",
                "|  \\- com.example:transitive-x:jar:2.1.0:compile",
                "\\- com.example:new-lib:jar:3.0.0:compile"
        );

        DependencyNode pre = MavenTreeResolver.parseDependencyTreeText(preLines);
        DependencyNode post = MavenTreeResolver.parseDependencyTreeText(postLines);
        DependencyDiff diff = differ.diff(pre, post, "unit-test");

        assertEquals(2, diff.changed().size());
        assertEquals(1, diff.directChangedCount());
        assertEquals(1, diff.transitiveChangedCount());

        var direct = diff.changed().get(0);
        assertEquals("org.yaml:snakeyaml", direct.gaKey());
        assertTrue(direct.direct());
        assertEquals("1.24", direct.previousVersion());
        assertEquals("2.0", direct.newVersion());

        var transitive = diff.changed().get(1);
        assertEquals("com.example:transitive-x", transitive.gaKey());
        assertFalse(transitive.direct());
        assertEquals(List.of("com.example:app", "com.example:lib-a", "com.example:transitive-x"), transitive.postPath());

        assertEquals(1, diff.added().size());
        assertEquals("com.example:new-lib", diff.added().get(0).coord().gaKey());
        assertEquals(1, diff.removed().size());
        assertEquals("com.example:legacy", diff.removed().get(0).coord().gaKey());
    }

    @Test
    void parsesInfoPrefixedMavenTreeOutput() {
        List<String> lines = List.of(
                "[INFO] --- dependency:3.8.1:tree (default-cli) @ demo ---",
                "[INFO] io.demo:service:jar:1.0",
                "[INFO] +- org.slf4j:slf4j-api:jar:1.7.36:compile",
                "[INFO] \\- com.google.guava:guava:jar:31.1-jre:compile",
                "[INFO]    \\- com.google.guava:failureaccess:jar:1.0.1:compile"
        );

        DependencyNode root = MavenTreeResolver.parseDependencyTreeText(lines);
        assertEquals(new ArtifactCoord("io.demo", "service", "1.0", "compile", "jar", "").gaKey(), root.coord().gaKey());
        assertEquals(2, root.children().size());
        assertEquals("com.google.guava:failureaccess", root.children().get(1).children().get(0).coord().gaKey());
        assertEquals(2, root.children().get(1).children().get(0).depth());
    }
}
