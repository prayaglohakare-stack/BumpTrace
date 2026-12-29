package dev.bumptrace;

import dev.bumptrace.experiment.PomPatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PomPatcherTest {

    @TempDir
    Path tempDir;

    private final PomPatcher patcher = new PomPatcher();

    @Test
    void pinsDirectDependencyVersionInPlace() throws IOException {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>io.demo</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>org.yaml</groupId>
                      <artifactId>snakeyaml</artifactId>
                      <version>2.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """);

        var res = patcher.pinDependencyVersion(pom, "org.yaml", "snakeyaml", "1.24", true);
        assertEquals(PomPatcher.PatchMode.DIRECT_VERSION_PIN, res.mode());
        String updated = Files.readString(pom);
        assertTrue(updated.contains("<version>1.24</version>"));
        assertFalse(updated.contains("<version>2.0</version>"));
    }

    @Test
    void injectsDependencyManagementOverrideForTransitiveDependency() throws IOException {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>io.demo</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>wrapper</artifactId>
                      <version>1.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """);

        var res = patcher.pinDependencyVersion(pom, "net.bytebuddy", "byte-buddy", "1.12.9", false);
        assertEquals(PomPatcher.PatchMode.DEPENDENCY_MANAGEMENT_OVERRIDE, res.mode());
        String updated = Files.readString(pom);
        assertTrue(updated.contains("<dependencyManagement>"));
        assertTrue(updated.contains("<artifactId>byte-buddy</artifactId>"));
        assertTrue(updated.contains("<version>1.12.9</version>"));
    }

    @Test
    void addsExclusionUnderIntroducingDirectDependencyWithoutDuplicating() throws IOException {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.assertj</groupId>
                  <artifactId>assertj-guava</artifactId>
                  <version>3.4.1-SNAPSHOT</version>
                  <dependencies>
                    <dependency>
                      <groupId>org.assertj</groupId>
                      <artifactId>assertj-core</artifactId>
                      <version>3.23.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """);

        var first = patcher.addExclusion(pom, "org.assertj", "assertj-core", "net.bytebuddy", "byte-buddy");
        assertEquals(PomPatcher.PatchMode.EXCLUSION_ADDED, first.mode());
        String updated = Files.readString(pom);
        assertTrue(updated.contains("<exclusions>"));
        assertTrue(updated.contains("<groupId>net.bytebuddy</groupId>"));
        assertTrue(updated.contains("<artifactId>byte-buddy</artifactId>"));

        var second = patcher.addExclusion(pom, "org.assertj", "assertj-core", "net.bytebuddy", "byte-buddy");
        assertTrue(second.description().contains("already present"));
        assertEquals(1, Files.readString(pom).split("<exclusion>").length - 1);
    }

    @Test
    void failsHonestlyWhenIntroducingDirectDependencyIsMissingFromPom() throws IOException {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>io.demo</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencies/>
                </project>
                """);

        assertThrows(IOException.class,
                () -> patcher.addExclusion(pom, "org.assertj", "assertj-core", "net.bytebuddy", "byte-buddy"));
    }
}
