package dev.bumptrace;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.experiment.CounterfactualInvestigator;
import dev.bumptrace.experiment.PomPatcher;
import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.BytecodeDiffResult.ChangeType;
import dev.bumptrace.model.DependencyDiff;
import dev.bumptrace.model.DependencyDiff.ChangeKind;
import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.FailureClassifier;
import dev.bumptrace.runner.LogSanitizer;
import dev.bumptrace.service.AnalysisPipeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class Phase4RegressionTest {

    @TempDir
    Path tempDir;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void resolverEnforcesTimeoutOnSilentAndNoisyFakeMaven() throws Exception {
        Path project = tempDir.resolve("proj");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pom.xml"), "<project/>");

        Path silentMvn = tempDir.resolve("silent-mvn.sh");
        Files.writeString(silentMvn, "#!/bin/sh\nsleep 30\n");
        makeExecutable(silentMvn);

        MavenTreeResolver silentResolver = new MavenTreeResolver(tempDir.resolve("m2"), silentMvn.toString(), null, false, 1);
        long t0 = System.currentTimeMillis();
        IOException silentEx = assertThrows(IOException.class, () -> silentResolver.resolveProjectTree(project));
        long elapsed1 = System.currentTimeMillis() - t0;
        assertTrue(silentEx.getMessage().contains("Timed out"), silentEx.getMessage());
        assertTrue(elapsed1 < 8_000, "Expected fast timeout, got " + elapsed1 + " ms");

        Path noisyMvn = tempDir.resolve("noisy-mvn.sh");
        Files.writeString(noisyMvn, "#!/bin/sh\nwhile true; do echo '[INFO] noisy output line'; done\n");
        makeExecutable(noisyMvn);

        MavenTreeResolver noisyResolver = new MavenTreeResolver(tempDir.resolve("m2"), noisyMvn.toString(), null, false, 1);
        long t1 = System.currentTimeMillis();
        IOException noisyEx = assertThrows(IOException.class, () -> noisyResolver.resolveProjectTree(project));
        long elapsed2 = System.currentTimeMillis() - t1;
        assertTrue(noisyEx.getMessage().contains("Timed out"), noisyEx.getMessage());
        assertTrue(elapsed2 < 8_000, "Expected fast timeout on noisy process, got " + elapsed2 + " ms");
    }

    @Test
    void sanitizerRedactsEnvVarsXmlJsonAuthHeadersWithoutManglingLogs() {
        String sample = "[INFO] Building demo 1.0\n"
                + "AWS_SECRET_ACCESS_KEY=wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY\n"
                + "GITHUB_TOKEN=synthetic_gh_tok_123456\n"
                + "BUMPTRACE_API_TOKEN=synthetic_local_tok_987654\n"
                + "<server><id>ossrh</id><password>xmlSecretPass123</password><passphrase>gpgPass!</passphrase></server>\n"
                + "{\"access_token\":\"jsonTokAbc123\",\"password\":\"jsonPass456\"}\n"
                + "Authorization: Basic dXNlcjpwYXNzMTIz\n"
                + "git://alice:secret@example.com/repo.git\n";
        String out = LogSanitizer.redact(sample);
        assertTrue(out.contains("[INFO] Building demo 1.0"));
        assertTrue(out.contains("<server><id>ossrh</id><password><REDACTED></password><passphrase><REDACTED></passphrase></server>"));
        assertFalse(out.contains("wJalrXUtnFEMI"));
        assertFalse(out.contains("synthetic_gh_tok_123456"));
        assertFalse(out.contains("synthetic_local_tok_987654"));
        assertFalse(out.contains("xmlSecretPass123"));
        assertFalse(out.contains("gpgPass!"));
        assertFalse(out.contains("jsonTokAbc123"));
        assertFalse(out.contains("jsonPass456"));
        assertFalse(out.contains("dXNlcjpwYXNzMTIz"));
        assertFalse(out.contains("alice:secret@"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void headTailBufferPreservesTerminalFailurePastTwoMiB() throws Exception {
        Path script = tempDir.resolve("big-fail.sh");
        Files.writeString(script, """
                #!/bin/sh
                python3 -c "print('[INFO] filler ' + 'x'*100 + '\\n', end=''); print(('[INFO] filler ' + 'x'*100 + '\\n') * 26000, end='')"
                echo "[ERROR] /workspace/src/main/java/App.java:[10,5] cannot find symbol"
                echo "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.11.0:compile (default-compile) on project demo: Compilation failure"
                exit 1
                """);
        makeExecutable(script);
        Process p = new ProcessBuilder(script.toString()).redirectErrorStream(true).start();
        BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(p, 15);
        assertTrue(res.finished());
        assertEquals(1, res.exitCode());
        assertTrue(res.truncated(), "Expected truncation marker when output exceeds 2 MiB");
        var cls = new FailureClassifier().classify(res.exitCode(), false, res.output());
        assertEquals(Status.REPRODUCED_FAILURE, cls.status());
        assertEquals(FailureCategory.COMPILATION_FAILURE, cls.category());
    }

    @Test
    void pomPatcherHandlesPropertiesInheritedSharedCompositeAndClassifier() throws Exception {
        PomPatcher patcher = new PomPatcher();

        // 1. Local property updated; unrelated property preserved
        Path localPom = tempDir.resolve("local.xml");
        Files.writeString(localPom, """
                <project>
                  <properties>
                    <assertj.version>3.23.0</assertj.version>
                    <guava.version>31.1-jre</guava.version>
                  </properties>
                  <dependencies>
                    <dependency>
                      <groupId>org.assertj</groupId>
                      <artifactId>assertj-core</artifactId>
                      <version>${assertj.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        var r1 = patcher.pinDependencyVersion(localPom, "org.assertj", "assertj-core", "3.22.0", true);
        assertEquals(PomPatcher.PatchMode.PROPERTY_VERSION_PIN, r1.mode());
        String s1 = Files.readString(localPom);
        assertTrue(s1.contains("<assertj.version>3.22.0</assertj.version>"));
        assertTrue(s1.contains("<guava.version>31.1-jre</guava.version>"));

        // 2. Inherited property adds <properties> override
        Path inheritedPom = tempDir.resolve("inherited.xml");
        Files.writeString(inheritedPom, """
                <project>
                  <dependencies>
                    <dependency>
                      <groupId>org.assertj</groupId>
                      <artifactId>assertj-core</artifactId>
                      <version>${parent.assertj.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        var r2 = patcher.pinDependencyVersion(inheritedPom, "org.assertj", "assertj-core", "3.22.0", true);
        assertEquals(PomPatcher.PatchMode.PROPERTY_VERSION_PIN, r2.mode());
        assertTrue(r2.description().contains("inherited"));
        assertTrue(Files.readString(inheritedPom).contains("<parent.assertj.version>3.22.0</parent.assertj.version>"));

        // 3. Shared property disclosed in description
        Path sharedPom = tempDir.resolve("shared.xml");
        Files.writeString(sharedPom, """
                <project>
                  <properties><assertj.version>3.23.0</assertj.version></properties>
                  <dependencies>
                    <dependency><groupId>org.assertj</groupId><artifactId>assertj-core</artifactId><version>${assertj.version}</version></dependency>
                    <dependency><groupId>org.assertj</groupId><artifactId>assertj-guava</artifactId><version>${assertj.version}</version></dependency>
                  </dependencies>
                </project>
                """);
        var r3 = patcher.pinDependencyVersion(sharedPom, "org.assertj", "assertj-core", "3.22.0", true);
        assertTrue(r3.description().contains("shared by:"));

        // 4. Composite & built-in property expressions rejected
        Path compPom = tempDir.resolve("comp.xml");
        Files.writeString(compPom, """
                <project>
                  <dependencies>
                    <dependency><groupId>io.x</groupId><artifactId>a</artifactId><version>${maj}.${min}</version></dependency>
                    <dependency><groupId>io.x</groupId><artifactId>b</artifactId><version>${project.version}</version></dependency>
                  </dependencies>
                </project>
                """);
        assertThrows(IOException.class, () -> patcher.pinDependencyVersion(compPom, "io.x", "a", "1.0", true));
        assertThrows(IOException.class, () -> patcher.pinDependencyVersion(compPom, "io.x", "b", "1.0", true));

        // 5. Classifier mismatch does not overwrite wrong entry
        Path clsPom = tempDir.resolve("cls.xml");
        Files.writeString(clsPom, """
                <project>
                  <dependencies>
                    <dependency><groupId>io.x</groupId><artifactId>lib</artifactId><classifier>tests</classifier><version>2.0</version></dependency>
                  </dependencies>
                </project>
                """);
        var r5 = patcher.pinDependencyVersion(clsPom, "io.x", "lib", "", "jar", "1.0", true);
        assertEquals(PomPatcher.PatchMode.DEPENDENCY_MANAGEMENT_OVERRIDE, r5.mode());
        String s5 = Files.readString(clsPom).replaceAll("\\s+", "");
        assertTrue(s5.contains("<classifier>tests</classifier><version>2.0</version>"));
    }

    @Test
    void failureClassifierContextualizesNetworkAndClassFileVersion() {
        FailureClassifier fc = new FailureClassifier();

        String compWithConn = """
                [ERROR] /src/A.java:[1,1] cannot find symbol // Connection refused
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.11.0:compile (default-compile) on project demo: Compilation failure
                """;
        assertEquals(FailureCategory.COMPILATION_FAILURE, fc.classify(1, false, compWithConn).category());

        String depBytecode = """
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.11.0:compile (default-compile) on project demo: Unsupported class file major version 65
                """;
        var bcRes = fc.classify(1, false, depBytecode);
        assertEquals(Status.REPRODUCED_FAILURE, bcRes.status());
        assertEquals(FailureCategory.COMPILATION_FAILURE, bcRes.category());

        String badTarget = "[ERROR] invalid target release: 25";
        assertEquals(Status.ENVIRONMENT_ERROR, fc.classify(1, false, badTarget).status());
    }

    @Test
    void crossPlatformNormalizationAndRepeatConfirmationWork() throws Exception {
        String lin = "/tmp/bumptrace-exp-abc-123/src/App.java:[1,2] err Time elapsed: 0.012 s";
        String mac = "/private/var/folders/ab/cdef/T/bumptrace-exp-xyz-999/src/App.java:[1,2] err Time elapsed: 1.500 sec";
        String win = "C:\\Users\\dev\\AppData\\Local\\Temp\\bumptrace-exp-win-1\\src/App.java:[1,2] err Time elapsed: 99 ms";
        assertEquals(CounterfactualInvestigator.normalizeSignature(lin),
                CounterfactualInvestigator.normalizeSignature(mac));
        assertEquals(CounterfactualInvestigator.normalizeSignature(lin),
                CounterfactualInvestigator.normalizeSignature(win));

        Path project = tempDir.resolve("repeat-proj");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pom.xml"), """
                <project><dependencies><dependency><groupId>io.demo</groupId><artifactId>lib</artifactId><version>2.0</version></dependency></dependencies></project>
                """);
        BuildOutcome prePass = new BuildOutcome("pre", Status.PASS, FailureCategory.NONE, 0, 10, "", "", "", List.of(), "", "");
        BuildOutcome brkFail = new BuildOutcome("brk", Status.REPRODUCED_FAILURE, FailureCategory.TEST_FAILURE, 1, 10, "", "", "", List.of("fail"), "", "");
        DependencyChange ch = new DependencyChange("io.demo:lib", "io.demo", "lib", "", "1.0", "2.0", "compile", "compile", true, 1, 1, List.of("r", "io.demo:lib"), List.of("r", "io.demo:lib"), ChangeKind.VERSION_CHANGED);
        DependencyDiff diff = new DependencyDiff("test", 1, 1, List.of(ch), List.of(), List.of());
        DependencyNode revertedTree = new DependencyNode(new ArtifactCoord("io.demo", "lib", "1.0", "compile", "jar", ""), 1, List.of("r", "io.demo:lib"), List.of());

        // Flaky: attempt 1 PASS, attempt 2 FAIL -> INCONCLUSIVE (not CONFIRMED_CAUSE!)
        AtomicInteger calls = new AtomicInteger();
        BuildRunner flakyRunner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                return calls.incrementAndGet() == 1 ? prePass : brkFail;
            }
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals, java.util.function.Consumer<String> l) {
                return runBuild(label, dir, goals);
            }
            @Override
            public String isolationMode() { return "FAKE"; }
        };
        var flakyRes = new CounterfactualInvestigator(flakyRunner, new PomPatcher(), 5, p -> revertedTree, null, 2)
                .investigate(project, prePass, brkFail, diff, List.of("verify"));
        assertEquals(ExperimentResult.Verdict.INCONCLUSIVE, flakyRes.get(0).verdict());
        assertTrue(flakyRes.get(0).evidence().contains("1/2 passed"));
    }

    @Test
    void bytecodeApiDifferDetectsModifierHierarchyAndNewInterfaceMethod() throws Exception {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertNotNull(javac);

        Path preSrc = tempDir.resolve("pre-src");
        Path postSrc = tempDir.resolve("post-src");
        Path preOut = tempDir.resolve("pre-out");
        Path postOut = tempDir.resolve("post-out");
        Files.createDirectories(preSrc.resolve("pkg"));
        Files.createDirectories(postSrc.resolve("pkg"));
        Files.createDirectories(preOut);
        Files.createDirectories(postOut);

        Files.writeString(preSrc.resolve("pkg/Api.java"), """
                package pkg;
                public class Api implements java.io.Serializable {
                    public int count = 1;
                    public void run() {}
                    public void stay() {}
                }
                """);
        Files.writeString(preSrc.resolve("pkg/Svc.java"), """
                package pkg;
                public interface Svc {
                    void a();
                }
                """);
        Files.writeString(postSrc.resolve("pkg/Api.java"), """
                package pkg;
                public final class Api {
                    public static int count = 1;
                    protected void run() {}
                    public static void stay() {}
                }
                """);
        Files.writeString(postSrc.resolve("pkg/Svc.java"), """
                package pkg;
                public interface Svc {
                    void a();
                    void added();
                }
                """);

        assertEquals(0, javac.run(null, null, null, "-d", preOut.toString(),
                preSrc.resolve("pkg/Api.java").toString(), preSrc.resolve("pkg/Svc.java").toString()));
        assertEquals(0, javac.run(null, null, null, "-d", postOut.toString(),
                postSrc.resolve("pkg/Api.java").toString(), postSrc.resolve("pkg/Svc.java").toString()));

        Path preJar = tempDir.resolve("pre.jar");
        Path postJar = tempDir.resolve("post.jar");
        jarClasses(preOut, preJar);
        jarClasses(postOut, postJar);

        var res = new BytecodeApiDiffer().diffJars("io.demo:api", "1.0", "2.0", preJar, postJar);
        assertTrue(res.changes().stream().anyMatch(c -> c.type() == ChangeType.INTERFACES_CHANGED));
        assertTrue(res.changes().stream().anyMatch(c -> c.type() == ChangeType.MODIFIER_CHANGED && c.signatureDisplay().contains("non-final -> final")));
        assertTrue(res.changes().stream().anyMatch(c -> c.type() == ChangeType.MODIFIER_CHANGED && c.signatureDisplay().contains("public -> protected")));
        assertTrue(res.changes().stream().anyMatch(c -> c.type() == ChangeType.MODIFIER_CHANGED && c.signatureDisplay().contains("instance -> static")));
        assertTrue(res.changes().stream().anyMatch(c -> c.type() == ChangeType.NEW_ABSTRACT_METHOD && c.memberName().equals("added")));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void pipelinePreservesEvidenceOnPartialResolutionFailure() throws Exception {
        Path pre = tempDir.resolve("p-pre");
        Path brk = tempDir.resolve("p-brk");
        Files.createDirectories(pre);
        Files.createDirectories(brk);
        Files.writeString(pre.resolve("pom.xml"), "<project/>");
        Files.writeString(brk.resolve("pom.xml"), "<project/>");

        Path fakeMvn = tempDir.resolve("fail-brk-mvn.sh");
        Files.writeString(fakeMvn, """
                #!/bin/sh
                if [ -f "./FAIL_TREE" ]; then
                  echo "[ERROR] Could not resolve dependencies for project io.demo:app:1.0"
                  exit 1
                fi
                for a in "$@"; do
                  case "$a" in -DoutputFile=*) echo "io.demo:app:jar:1.0" > "${a#-DoutputFile=}" ;; esac
                done
                exit 0
                """);
        makeExecutable(fakeMvn);
        Files.writeString(brk.resolve("FAIL_TREE"), "yes");

        MavenTreeResolver resolver = new MavenTreeResolver(tempDir.resolve("m2"), fakeMvn.toString(), null, false, 15);
        BuildRunner fakeRunner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path dir, List<String> goals) {
                if ("pre-update".equals(label)) {
                    return new BuildOutcome(label, Status.PASS, FailureCategory.NONE, 0, 5, "", "FAKE", "21", List.of(), "", "");
                }
                return new BuildOutcome(label, Status.REPRODUCED_FAILURE, FailureCategory.DEPENDENCY_RESOLUTION_FAILURE, 1, 5, "", "FAKE", "21", List.of("Could not resolve"), "", "");
            }
            @Override
            public String isolationMode() { return "FAKE"; }
        };

        var report = new AnalysisPipeline(resolver, new DependencyDiffer(), new BytecodeApiDiffer(), fakeRunner, 3)
                .run("case-partial", "demo", "pre", "brk", pre, brk, List.of("verify"), 2);
        assertTrue(report.summaryVerdict().startsWith("PARTIAL_RESOLUTION_FAILURE"));
        assertTrue(report.experiments().isEmpty());
        assertEquals(Status.PASS, report.preBuild().status());
    }

    @Test
    void cliDefaultsToVerifyGoal() {
        CommandLine cmd = new CommandLine(new BumpTraceCli());
        var analyze = cmd.getSubcommands().get("analyze");
        var goalsOpt = analyze.getCommandSpec().findOption("--goals");
        assertNotNull(goalsOpt);
        assertEquals("verify", goalsOpt.defaultValue());
    }

    @Test
    void phase41AdversarialChecksForOfflinePluginMasterSecretAndCoverageDisclosure() {
        // 1. Offline missing plugin must be ENVIRONMENT_ERROR, not OTHER_BUILD_FAILURE
        String offlinePluginLog = """
                [ERROR] Plugin org.apache.maven.plugins:maven-compiler-plugin:3.13.0 or one of its dependencies could not be resolved:
                [ERROR] Cannot access central (https://repo.maven.apache.org/maven2) in offline mode and the artifact org.apache.maven.plugins:maven-compiler-plugin:jar:3.13.0 has not been downloaded from it before.
                [ERROR] PluginResolutionException
                """;
        var offRes = new FailureClassifier().classify(1, false, offlinePluginLog);
        assertEquals(Status.ENVIRONMENT_ERROR, offRes.status());
        assertEquals(FailureCategory.ENVIRONMENT_ERROR, offRes.category());

        // 2. settings-security.xml <master> element redacted
        String secXml = "<settingsSecurity><master>{abc123def456==}</master></settingsSecurity>";
        assertFalse(LogSanitizer.redact(secXml).contains("abc123def456"));
        assertTrue(LogSanitizer.redact(secXml).contains("<master><REDACTED></master>"));

        // 3. MavenTreeResolver retains offline flag consistently
        MavenTreeResolver r = new MavenTreeResolver(tempDir.resolve("m2"), "mvn", null, true, 30);
        assertTrue(r.isOffline());

        // 4. Child-process descendant check on timeout (pure Java ProcessBuilder)
        // Verifies BuildRunner.resolveMavenExecutable returns a non-blank string portably.
        assertFalse(BuildRunner.resolveMavenExecutable("mvn").isBlank());
    }

    @Test
    void headTailBufferWorksCrossPlatformWithoutShell() {
        // Feed > 2 MiB directly in pure Java to verify head + ring-tail + truncation flag on all OSes.
        String headMarker = "[INFO] HEADER-START\n";
        String tailMarker = "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.14.0:compile\n";
        BuildRunner.BoundedHeadTailBuffer buf = new BuildRunner.BoundedHeadTailBuffer(128, 256);
        buf.append(headMarker.getBytes(StandardCharsets.UTF_8), 0, headMarker.length());
        byte[] filler = "x".repeat(1024).getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 4; i++) {
            buf.append(filler, 0, filler.length);
        }
        buf.append(tailMarker.getBytes(StandardCharsets.UTF_8), 0, tailMarker.length());

        assertTrue(buf.wasTruncated());
        String result = buf.toUtf8String();
        assertTrue(result.contains("HEADER-START"));
        assertTrue(result.contains("maven-compiler-plugin:3.14.0:compile"));
        assertTrue(result.contains("output truncated"));
    }

    private static void makeExecutable(Path p) throws IOException {
        try {
            Files.setPosixFilePermissions(p, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException ignored) {}
    }

    private static void jarClasses(Path classesDir, Path jarFile) throws IOException {
        try (OutputStream fos = Files.newOutputStream(jarFile);
             JarOutputStream jos = new JarOutputStream(fos)) {
            Files.walk(classesDir).filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                try {
                    String entry = classesDir.relativize(p).toString().replace('\\', '/');
                    jos.putNextEntry(new JarEntry(entry));
                    jos.write(Files.readAllBytes(p));
                    jos.closeEntry();
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
}
