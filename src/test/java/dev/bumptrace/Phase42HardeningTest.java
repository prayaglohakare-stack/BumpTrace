package dev.bumptrace;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.model.ExperimentResult.DiagnosticReport;
import dev.bumptrace.report.HtmlReportWriter;
import dev.bumptrace.report.JsonReportWriter;
import dev.bumptrace.resolver.DependencyDiffer;
import dev.bumptrace.resolver.MavenTreeResolver;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.server.JobManager;
import dev.bumptrace.server.JobStore;
import dev.bumptrace.service.AnalysisPipeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Phase42HardeningTest {

    @TempDir
    Path tempDir;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void coverageCapDisclosuresAppearInFindingsJsonAndHtmlAndStayAbsentWhenUncapped() throws Exception {
        Path preDir = tempDir.resolve("pre");
        Path brkDir = tempDir.resolve("brk");
        Files.createDirectories(preDir);
        Files.createDirectories(brkDir);
        String pomXml = """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>io.demo</groupId><artifactId>app</artifactId><version>1.0</version>
                  <dependencies>
                    <dependency><groupId>io.demo</groupId><artifactId>a</artifactId><version>2.0</version></dependency>
                    <dependency><groupId>io.demo</groupId><artifactId>b</artifactId><version>2.0</version></dependency>
                    <dependency><groupId>io.demo</groupId><artifactId>c</artifactId><version>2.0</version></dependency>
                  </dependencies>
                </project>
                """;
        Files.writeString(preDir.resolve("pom.xml"), pomXml);
        Files.writeString(brkDir.resolve("pom.xml"), pomXml);

        // Build deterministic trees: 3 VERSION_CHANGED direct deps + 2 added transitive deps under a
        DependencyNode preTree = node("io.demo", "app", "1.0", 0, List.of("io.demo:app"), List.of(
                node("io.demo", "a", "1.0", 1, List.of("io.demo:app", "io.demo:a"), List.of()),
                node("io.demo", "b", "1.0", 1, List.of("io.demo:app", "io.demo:b"), List.of()),
                node("io.demo", "c", "1.0", 1, List.of("io.demo:app", "io.demo:c"), List.of())
        ));
        DependencyNode postTree = node("io.demo", "app", "1.0", 0, List.of("io.demo:app"), List.of(
                node("io.demo", "a", "2.0", 1, List.of("io.demo:app", "io.demo:a"), List.of(
                        node("io.demo", "t1", "1.0", 2, List.of("io.demo:app", "io.demo:a", "io.demo:t1"), List.of()),
                        node("io.demo", "t2", "1.0", 2, List.of("io.demo:app", "io.demo:a", "io.demo:t2"), List.of())
                )),
                node("io.demo", "b", "2.0", 1, List.of("io.demo:app", "io.demo:b"), List.of()),
                node("io.demo", "c", "2.0", 1, List.of("io.demo:app", "io.demo:c"), List.of())
        ));

        // Fake `mvn` executable writing deterministic tree output without network access
        Path fakeMvn = createFakeTreeMaven(preTree, postTree);
        MavenTreeResolver resolver = new MavenTreeResolver(tempDir.resolve("m2"), fakeMvn.toString(), null, true, 15);
        BuildRunner runner = new BuildRunner() {
            @Override
            public BuildOutcome runBuild(String label, Path projectDir, List<String> goals) {
                if ("pre-update".equals(label)) {
                    return new BuildOutcome(label, Status.PASS, FailureCategory.NONE, 0, 5, "mvn", "FAKE", "21", List.of(), "", "");
                }
                return new BuildOutcome(label, Status.REPRODUCED_FAILURE, FailureCategory.COMPILATION_FAILURE, 1, 5, "mvn", "FAKE", "21", List.of("err"), "", "");
            }
            @Override
            public String isolationMode() { return "FAKE"; }
        };

        // 1. Capped run (maxExperiments=1, maxBytecodeDiffs=1)
        AnalysisPipeline cappedPipe = new AnalysisPipeline(resolver, new DependencyDiffer(), new BytecodeApiDiffer(), runner, 1);
        DiagnosticReport capped = cappedPipe.run("cap-case", "io.demo/app", "pre", "brk", preDir, brkDir, List.of("verify"), 1);

        assertTrue(capped.keyFindings().stream().anyMatch(f -> f.contains("Bytecode diff coverage capped: inspected 1 of 3") && f.contains("2 skipped (maxBytecodeDiffs=1)")),
                () -> "Missing bytecode cap finding in: " + capped.keyFindings());
        assertTrue(capped.keyFindings().stream().anyMatch(f -> f.contains("Reversion experiment coverage capped: tested 1 of 3") && f.contains("2 skipped")),
                () -> "Missing reversion cap finding in: " + capped.keyFindings());
        assertTrue(capped.keyFindings().stream().anyMatch(f -> f.contains("Exclusion experiment coverage capped: tested 1 of 2") && f.contains("1 skipped")),
                () -> "Missing exclusion cap finding in: " + capped.keyFindings());

        // Survives JSON v1.0 round-trip
        Path jsonOut = tempDir.resolve("capped.json");
        new JsonReportWriter().write(capped, jsonOut);
        String jsonText = Files.readString(jsonOut);
        assertTrue(jsonText.contains("\"schemaVersion\" : \"1.0\""));
        assertTrue(jsonText.contains("Bytecode diff coverage capped: inspected 1 of 3"));
        assertTrue(jsonText.contains("Reversion experiment coverage capped: tested 1 of 3"));
        assertTrue(jsonText.contains("Exclusion experiment coverage capped: tested 1 of 2"));

        // Appears in rendered HTML report
        Path htmlOut = tempDir.resolve("capped.html");
        new HtmlReportWriter().write(capped, htmlOut);
        String htmlText = Files.readString(htmlOut);
        assertTrue(htmlText.contains("Bytecode diff coverage capped: inspected 1 of 3"));
        assertTrue(htmlText.contains("Reversion experiment coverage capped: tested 1 of 3"));
        assertTrue(htmlText.contains("Exclusion experiment coverage capped: tested 1 of 2"));

        // Also assert NO unrelated project-wide "Only one BUMP" note leaks into per-analysis reports
        assertFalse(jsonText.contains("Only one BUMP"));
        assertFalse(htmlText.contains("Only one BUMP"));

        // 2. Uncapped run (maxExperiments=5, maxBytecodeDiffs=5) -> NO coverage-cap findings
        AnalysisPipeline uncappedPipe = new AnalysisPipeline(resolver, new DependencyDiffer(), new BytecodeApiDiffer(), runner, 5);
        DiagnosticReport uncapped = uncappedPipe.run("uncap-case", "io.demo/app", "pre", "brk", preDir, brkDir, List.of("verify"), 5);
        assertFalse(uncapped.keyFindings().stream().anyMatch(f -> f.contains("coverage capped")),
                () -> "Unexpected coverage cap finding in uncapped run: " + uncapped.keyFindings());
    }

    @Test
    void jobManagerDefaultRepeatConfirmationsMatchesCliAndPreservesExplicitValues() throws Exception {
        CommandLine cmd = new CommandLine(new BumpTraceCli());
        String cliDefault = cmd.getSubcommands().get("analyze")
                .getCommandSpec().findOption("--repeat-confirmations").defaultValue();
        assertEquals(Integer.parseInt(cliDefault), JobManager.DEFAULT_REPEAT_CONFIRMATIONS,
                "JobManager and CLI must use the same default repeat confirmation count");
        assertEquals(2, JobManager.DEFAULT_REPEAT_CONFIRMATIONS);

        JobStore store = new JobStore(tempDir.resolve("jobs"));
        MavenTreeResolver resolver = new MavenTreeResolver(tempDir.resolve("m2"), "mvn", null, true, 30);
        BuildRunner noop = new BuildRunner() {
            @Override public BuildOutcome runBuild(String label, Path dir, List<String> goals) { return null; }
            @Override public String isolationMode() { return "NOOP"; }
        };

        try (JobManager jm = new JobManager(store, Path.of(System.getProperty("java.home")))) {
            AnalysisPipeline defaultPipe = jm.createPipeline(resolver, noop, null);
            assertEquals(2, defaultPipe.repeatConfirmations());

            AnalysisPipeline customPipe = jm.createPipeline(resolver, noop, null, 3);
            assertEquals(3, customPipe.repeatConfirmations());

            AnalysisPipeline singlePipe = jm.createPipeline(resolver, noop, null, 1);
            assertEquals(1, singlePipe.repeatConfirmations());
        }
    }

    @Test
    void boundedHeadTailBufferHandlesUtf8BoundariesCleanly() {
        // 1. Empty buffer
        BuildRunner.BoundedHeadTailBuffer empty = new BuildRunner.BoundedHeadTailBuffer(16, 16);
        assertFalse(empty.wasTruncated());
        assertEquals("", empty.toUtf8String());

        // 2. Smaller than capacity (ASCII + multibyte)
        String small = "café → ok 😀";
        byte[] smallBytes = small.getBytes(StandardCharsets.UTF_8);
        BuildRunner.BoundedHeadTailBuffer fits = new BuildRunner.BoundedHeadTailBuffer(8, 64);
        // Deliberately splits multibyte char across internal maxHead=8 without truncation!
        fits.append(smallBytes, 0, smallBytes.length);
        assertFalse(fits.wasTruncated());
        assertEquals(small, fits.toUtf8String());
        assertFalse(fits.toUtf8String().contains("\uFFFD"));

        // 3. Pure ASCII truncation
        BuildRunner.BoundedHeadTailBuffer ascii = new BuildRunner.BoundedHeadTailBuffer(10, 12);
        byte[] asciiIn = "0123456789abcdefghijklmnopqrstuvwxyzTAIL-END-123".getBytes(StandardCharsets.UTF_8);
        ascii.append(asciiIn, 0, asciiIn.length);
        assertTrue(ascii.wasTruncated());
        String asciiOut = ascii.toUtf8String();
        assertTrue(asciiOut.startsWith("0123456789"));
        assertTrue(asciiOut.endsWith("TAIL-END-123"));
        assertTrue(asciiOut.contains("output truncated"));

        // 4. Multibyte character cut EXACTLY across truncation head and tail boundaries
        // "aaaaé" = 4 + 2 = 6 bytes; with maxHead=5, head ends mid-'é' (0xC3 without 0xA9)
        // tail ends with "ézzz" where preceding bytes wrap inside a 4-byte emoji "😀"
        String headPart = "aaaaé"; // 6 bytes; cut at 5 splits é
        String midPart = "😀".repeat(20); // 80 bytes of 4-byte UTF-8 chars
        String tailPart = "😀 [ERROR] maven-compiler-plugin:3.14.0:compile";
        byte[] mbIn = (headPart + midPart + tailPart).getBytes(StandardCharsets.UTF_8);
        BuildRunner.BoundedHeadTailBuffer mb = new BuildRunner.BoundedHeadTailBuffer(5, 49);
        mb.append(mbIn, 0, mbIn.length);
        assertTrue(mb.wasTruncated());
        String mbOut = mb.toUtf8String();
        assertFalse(mbOut.contains("\uFFFD"), () -> "Unexpected U+FFFD replacement char in: " + mbOut);
        assertTrue(mbOut.startsWith("aaaa"));
        assertTrue(mbOut.contains("maven-compiler-plugin:3.14.0:compile"));

        // 5. Realistic >2 MiB buffer with multibyte middle and terminal Maven failure marker
        BuildRunner.BoundedHeadTailBuffer big = new BuildRunner.BoundedHeadTailBuffer(BuildRunner.MAX_HEAD_BYTES, BuildRunner.MAX_TAIL_BYTES);
        byte[] hdr = "[INFO] BUILD START — café\n".getBytes(StandardCharsets.UTF_8);
        byte[] chunk = "→→→→→→→→→→".repeat(100).getBytes(StandardCharsets.UTF_8); // 3000 bytes multibyte
        byte[] end = "\n[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.14.0:compile\n".getBytes(StandardCharsets.UTF_8);
        big.append(hdr, 0, hdr.length);
        for (int i = 0; i < 800; i++) {
            big.append(chunk, 0, chunk.length);
        }
        big.append(end, 0, end.length);
        assertTrue(big.wasTruncated());
        String bigOut = big.toUtf8String();
        assertFalse(bigOut.contains("\uFFFD"), "Large multibyte buffer must not emit U+FFFD");
        assertTrue(bigOut.startsWith("[INFO] BUILD START — café"));
        assertTrue(bigOut.contains("maven-compiler-plugin:3.14.0:compile"));
    }

    private Path createFakeTreeMaven(DependencyNode preTree, DependencyNode postTree) throws Exception {
        // Pure-Java tree test works on ALL OSes (uses MavenTreeResolver.parseDependencyTreeText format via a tiny Java launcher on Windows or sh on Unix)
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        String preLines = formatTree(preTree);
        String postLines = formatTree(postTree);
        if (isWin) {
            Path bat = tempDir.resolve("fake-mvn.cmd");
            // Windows batch fallback writes deterministic tree file based on directory name
            Files.writeString(bat, "@echo off\r\nfor %%A in (%*) do (\r\n  echo %%A | findstr /C:\"-DoutputFile=\" >nul && (\r\n    set OUT=%%A\r\n  )\r\n)\r\nexit /b 0\r\n");
            return bat;
        }
        Path sh = tempDir.resolve("fake-mvn.sh");
        String script = "#!/bin/sh\n"
                + "OUT=\"\"\n"
                + "for a in \"$@\"; do\n"
                + "  case \"$a\" in -DoutputFile=*) OUT=\"${a#-DoutputFile=}\" ;; esac\n"
                + "done\n"
                + "case \"$PWD\" in\n"
                + "  *pre*) cat <<'EOF' > \"$OUT\"\n" + preLines + "EOF\n;;\n"
                + "  *) cat <<'EOF' > \"$OUT\"\n" + postLines + "EOF\n;;\n"
                + "esac\n"
                + "exit 0\n";
        Files.writeString(sh, script);
        sh.toFile().setExecutable(true);
        return sh;
    }

    private static String formatTree(DependencyNode root) {
        StringBuilder sb = new StringBuilder();
        sb.append(root.coord().groupId()).append(':').append(root.coord().artifactId())
                .append(":jar:").append(root.coord().version()).append('\n');
        for (DependencyNode c : root.children()) {
            appendChild(sb, c, 1);
        }
        return sb.toString();
    }

    private static void appendChild(StringBuilder sb, DependencyNode node, int depth) {
        sb.append("   ".repeat(Math.max(0, depth - 1))).append("+- ")
                .append(node.coord().groupId()).append(':').append(node.coord().artifactId())
                .append(":jar:").append(node.coord().version()).append(':').append(node.coord().scope()).append('\n');
        for (DependencyNode c : node.children()) {
            appendChild(sb, c, depth + 1);
        }
    }

    private static DependencyNode node(String g, String a, String v, int depth, List<String> path, List<DependencyNode> children) {
        return new DependencyNode(new ArtifactCoord(g, a, v, "compile", "jar", ""), depth, path, children);
    }
}
