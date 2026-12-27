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
}
