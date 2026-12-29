package dev.bumptrace;

import dev.bumptrace.server.ZipSafetyExtractor;
import dev.bumptrace.server.ZipSafetyExtractor.InvalidArchiveException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ZipSafetyExtractorTest {

    @TempDir
    Path tempDir;

    @Test
    void extractsValidRootPomAndSingleWrapperFolder() throws IOException {
        ZipSafetyExtractor extractor = new ZipSafetyExtractor();
        Path rootZip = createZip(tempDir.resolve("root.zip"), Map.of(
                "pom.xml", "<project/>",
                "src/main/java/App.java", "class App {}"
        ));
        var rootRes = extractor.extractAndLocateProject(rootZip, tempDir.resolve("out1"), "root.zip");
        assertTrue(Files.isRegularFile(rootRes.projectRoot().resolve("pom.xml")));
        assertEquals(2, rootRes.entryCount());

        Path wrappedZip = createZip(tempDir.resolve("wrapped.zip"), Map.of(
                "repo-main/pom.xml", "<project/>",
                "repo-main/src/main/java/App.java", "class App {}"
        ));
        var wrappedRes = extractor.extractAndLocateProject(wrappedZip, tempDir.resolve("out2"), "wrapped.zip");
        assertEquals("repo-main", wrappedRes.projectRoot().getFileName().toString());
        assertTrue(Files.isRegularFile(wrappedRes.projectRoot().resolve("pom.xml")));
        assertEquals(2, extractor.preflightScanZip(wrappedZip, "wrapped.zip"));
    }

    @Test
    void rejectsZipSlipAndAbsolutePaths() throws IOException {
        ZipSafetyExtractor extractor = new ZipSafetyExtractor();
        Path slip = createZip(tempDir.resolve("slip.zip"), Map.of(
                "pom.xml", "<project/>",
                "../evil.txt", "pwned"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.extractAndLocateProject(slip, tempDir.resolve("out_slip"), "slip.zip"));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.preflightScanZip(slip, "slip.zip"));

        Path abs = createZip(tempDir.resolve("abs.zip"), Map.of(
                "pom.xml", "<project/>",
                "/tmp/evil.txt", "pwned"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.extractAndLocateProject(abs, tempDir.resolve("out_abs"), "abs.zip"));
    }

    @Test
    void rejectsNonZipHeaderMissingPomAndEntryCountCap() throws IOException {
        Path fake = tempDir.resolve("not-a-zip.zip");
        Files.writeString(fake, "this is plain text, not a zip archive");
        ZipSafetyExtractor extractor = new ZipSafetyExtractor();
        assertThrows(InvalidArchiveException.class,
                () -> extractor.validateHeaderAndSize(fake, "not-a-zip.zip"));

        Path noPom = createZip(tempDir.resolve("nopom.zip"), Map.of("README.md", "# Hello"));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.extractAndLocateProject(noPom, tempDir.resolve("out_nopom"), "nopom.zip"));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.preflightScanZip(noPom, "nopom.zip"));

        ZipSafetyExtractor tightCap = new ZipSafetyExtractor(1024 * 1024, 1024 * 1024, 1024 * 1024, 2, 100);
        Path threeEntries = createZip(tempDir.resolve("three.zip"), Map.of(
                "pom.xml", "<project/>",
                "a.txt", "1",
                "b.txt", "2"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> tightCap.extractAndLocateProject(threeEntries, tempDir.resolve("out_cap"), "three.zip"));
    }

    @Test
    void rejectsUncompressedSizeOverflow() throws IOException {
        ZipSafetyExtractor tiny = new ZipSafetyExtractor(1024 * 1024, 50, 1024 * 1024, 100, 1000);
        Path big = createZip(tempDir.resolve("big.zip"), Map.of(
                "pom.xml", "<project>" + "x".repeat(200) + "</project>"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> tiny.extractAndLocateProject(big, tempDir.resolve("out_big"), "big.zip"));
    }

    @Test
    void rejectsBackslashTraversalDriveLettersNullBytesDuplicatesAndAmbiguousRoots() throws IOException {
        ZipSafetyExtractor extractor = new ZipSafetyExtractor();

        Path backslash = createZip(tempDir.resolve("bs.zip"), Map.of(
                "pom.xml", "<project/>",
                "foo\\..\\..\\evil.txt", "pwned"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.extractAndLocateProject(backslash, tempDir.resolve("out_bs"), "bs.zip"));

        Path drive = createZip(tempDir.resolve("drive.zip"), Map.of(
                "pom.xml", "<project/>",
                "C:\\evil.txt", "pwned"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.extractAndLocateProject(drive, tempDir.resolve("out_drive"), "drive.zip"));

        Path nullByte = createZip(tempDir.resolve("null.zip"), Map.of(
                "pom.xml", "<project/>",
                "bad\0name.txt", "pwned"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.extractAndLocateProject(nullByte, tempDir.resolve("out_null"), "null.zip"));

        // Duplicate normalized entries (case-insensitive)
        Path dup = tempDir.resolve("dup.zip");
        try (OutputStream fos = Files.newOutputStream(dup);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            zos.putNextEntry(new ZipEntry("pom.xml"));
            zos.write("<project/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("POM.XML"));
            zos.write("<evil/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThrows(InvalidArchiveException.class,
                () -> extractor.extractAndLocateProject(dup, tempDir.resolve("out_dup"), "dup.zip"));

        // Ambiguous multiple roots without root pom.xml
        Path multiRoot = createZip(tempDir.resolve("multi.zip"), Map.of(
                "a/pom.xml", "<project/>",
                "b/pom.xml", "<project/>"
        ));
        assertThrows(InvalidArchiveException.class,
                () -> extractor.preflightScanZip(multiRoot, "multi.zip"));
    }

    private static Path createZip(Path dest, Map<String, String> entries) throws IOException {
        try (OutputStream fos = Files.newOutputStream(dest);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            for (var e : entries.entrySet()) {
                ZipEntry ze = new ZipEntry(e.getKey());
                zos.putNextEntry(ze);
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return dest;
    }
}
