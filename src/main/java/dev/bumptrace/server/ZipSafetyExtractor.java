package dev.bumptrace.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Hardened ZIP validator and extractor for untrusted Maven project uploads.
 * Enforces magic-byte checks, compressed/decompressed size limits, entry count limits,
 * duplicate-entry rejection, compression-ratio zip-bomb guards, Zip Slip path containment,
 * and unambiguous pom.xml presence.
 *
 * Note: Java's ZipInputStream does not extract OS symbolic links; all file entries are written
 * strictly as regular files via Files.newOutputStream inside canonicalRoot.
 */
public final class ZipSafetyExtractor {

    public static final long MAX_ZIP_BYTES = 50L * 1024 * 1024;           // 50 MiB compressed upload
    public static final long MAX_TOTAL_UNCOMPRESSED = 200L * 1024 * 1024; // 200 MiB extracted total
    public static final long MAX_SINGLE_ENTRY_BYTES = 50L * 1024 * 1024;  // 50 MiB single entry
    public static final int MAX_ENTRIES = 5_000;
    public static final int MAX_COMPRESSION_RATIO = 100;

    public record ExtractionResult(Path projectRoot, int entryCount, long totalBytes) {}

    public static final class InvalidArchiveException extends IOException {
        public InvalidArchiveException(String message) {
            super(message);
        }
    }

    private final long maxZipBytes;
    private final long maxTotalUncompressed;
    private final long maxSingleEntryBytes;
    private final int maxEntries;
    private final int maxCompressionRatio;

    public ZipSafetyExtractor() {
        this(MAX_ZIP_BYTES, MAX_TOTAL_UNCOMPRESSED, MAX_SINGLE_ENTRY_BYTES, MAX_ENTRIES, MAX_COMPRESSION_RATIO);
    }

    public ZipSafetyExtractor(long maxZipBytes,
                              long maxTotalUncompressed,
                              long maxSingleEntryBytes,
                              int maxEntries,
                              int maxCompressionRatio) {
        this.maxZipBytes = maxZipBytes;
        this.maxTotalUncompressed = maxTotalUncompressed;
        this.maxSingleEntryBytes = maxSingleEntryBytes;
        this.maxEntries = maxEntries;
        this.maxCompressionRatio = maxCompressionRatio;
    }

    /**
     * Quick header/size validation without extracting files (used by preflight endpoint).
     */
    public void validateHeaderAndSize(Path zipFile, String displayName) throws IOException {
        if (zipFile == null || !Files.isRegularFile(zipFile)) {
            throw new InvalidArchiveException(displayName + ": ZIP file is missing.");
        }
        long size = Files.size(zipFile);
        if (size == 0) {
            throw new InvalidArchiveException(displayName + ": uploaded file is empty.");
        }
        if (size > maxZipBytes) {
            throw new InvalidArchiveException(displayName + ": archive exceeds maximum size of "
                    + (maxZipBytes / (1024 * 1024)) + " MiB.");
        }
        byte[] magic = new byte[4];
        try (InputStream in = Files.newInputStream(zipFile)) {
            int read = in.readNBytes(magic, 0, 4);
            if (read < 4 || !isZipMagic(magic)) {
                throw new InvalidArchiveException(displayName + ": file does not have a valid ZIP header.");
            }
        }
    }

    /**
     * Safely extracts a ZIP archive into {@code targetDir} and returns the detected Maven project root
     * (either {@code targetDir} itself or a single top-level wrapper folder containing {@code pom.xml}).
     */
    public ExtractionResult extractAndLocateProject(Path zipFile, Path targetDir, String displayName) throws IOException {
        validateHeaderAndSize(zipFile, displayName);
        Files.createDirectories(targetDir);
        Path canonicalRoot = targetDir.toRealPath();

        int entryCount = 0;
        long totalBytes = 0;
        byte[] buffer = new byte[8192];
        Set<String> seenFiles = new HashSet<>();

        try (InputStream fis = Files.newInputStream(zipFile);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > maxEntries) {
                    throw new InvalidArchiveException(displayName + ": archive exceeds entry limit of " + maxEntries + ".");
                }
                String rawName = entry.getName();
                String normalizedSlashes = validateEntryName(rawName, displayName);

                Path resolved = canonicalRoot.resolve(normalizedSlashes).normalize();
                if (!resolved.startsWith(canonicalRoot) || resolved.equals(canonicalRoot)) {
                    throw new InvalidArchiveException(displayName + ": rejected path escaping extraction root (" + rawName + ").");
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                    zis.closeEntry();
                    continue;
                }

                String dedupeKey = canonicalRoot.relativize(resolved).toString().toLowerCase();
                if (!seenFiles.add(dedupeKey)) {
                    throw new InvalidArchiveException(displayName + ": duplicate entry path detected (" + rawName + ").");
                }

                if (resolved.getParent() != null) {
                    Files.createDirectories(resolved.getParent());
                }

                long entryBytes = 0;
                long compressedHint = entry.getCompressedSize();
                try (OutputStream out = Files.newOutputStream(resolved)) {
                    int n;
                    while ((n = zis.read(buffer)) != -1) {
                        entryBytes += n;
                        totalBytes += n;
                        if (entryBytes > maxSingleEntryBytes) {
                            throw new InvalidArchiveException(displayName + ": entry exceeds single-file limit (" + rawName + ").");
                        }
                        if (totalBytes > maxTotalUncompressed) {
                            throw new InvalidArchiveException(displayName + ": extracted content exceeds total limit of "
                                    + (maxTotalUncompressed / (1024 * 1024)) + " MiB.");
                        }
                        if (compressedHint > 0 && entryBytes > 1024 * 1024 && (entryBytes / compressedHint) > maxCompressionRatio) {
                            throw new InvalidArchiveException(displayName + ": suspicious compression ratio detected (" + rawName + ").");
                        }
                        out.write(buffer, 0, n);
                    }
                }
                zis.closeEntry();
            }
        } catch (InvalidArchiveException e) {
            throw e;
        } catch (IOException e) {
            throw new InvalidArchiveException(displayName + ": failed to read ZIP archive (" + e.getMessage() + ").");
        }

        if (entryCount == 0) {
            throw new InvalidArchiveException(displayName + ": ZIP archive is empty.");
        }

        Path projectRoot = locateMavenRoot(canonicalRoot, displayName);
        return new ExtractionResult(projectRoot, entryCount, totalBytes);
    }

    /**
     * Checks that the extracted archive contains {@code pom.xml} either directly at the root
     * or inside a single top-level directory (such as GitHub's {@code repo-main/} wrapper).
     */
    public static Path locateMavenRoot(Path extractedRoot, String displayName) throws IOException {
        if (Files.isRegularFile(extractedRoot.resolve("pom.xml"))) {
            return extractedRoot;
        }
        try (Stream<Path> children = Files.list(extractedRoot)) {
            List<Path> entries = children
                    .filter(p -> !p.getFileName().toString().equals("__MACOSX"))
                    .toList();
            if (entries.size() == 1 && Files.isDirectory(entries.get(0))) {
                Path wrapped = entries.get(0);
                if (Files.isRegularFile(wrapped.resolve("pom.xml"))) {
                    return wrapped;
                }
            }
        }
        throw new InvalidArchiveException(displayName + ": no pom.xml found at archive root or inside a single top-level folder.");
    }

    /**
     * Preflight scan of a ZIP file verifying headers, Zip Slip safety, entry caps, and pom.xml presence
     * without extracting file contents to disk.
     */
    public int preflightScanZip(Path zipFile, String displayName) throws IOException {
        validateHeaderAndSize(zipFile, displayName);
        int entries = 0;
        boolean foundRootPom = false;
        Set<String> topEntries = new HashSet<>();
        Set<String> topDirsWithPom = new HashSet<>();
        Set<String> seenFiles = new HashSet<>();

        try (InputStream fis = Files.newInputStream(zipFile);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries++;
                if (entries > maxEntries) {
                    throw new InvalidArchiveException(displayName + ": archive exceeds entry limit of " + maxEntries + ".");
                }
                String norm = validateEntryName(entry.getName(), displayName);
                String[] parts = norm.split("/");
                if (!entry.isDirectory()) {
                    String dedupeKey = norm.toLowerCase();
                    if (!seenFiles.add(dedupeKey)) {
                        throw new InvalidArchiveException(displayName + ": duplicate entry path detected (" + entry.getName() + ").");
                    }
                }
                if (parts.length == 1 && "pom.xml".equals(parts[0]) && !entry.isDirectory()) {
                    foundRootPom = true;
                } else if (parts.length >= 1 && !"__MACOSX".equals(parts[0])) {
                    topEntries.add(parts[0]);
                    if (parts.length == 2 && "pom.xml".equals(parts[1]) && !entry.isDirectory()) {
                        topDirsWithPom.add(parts[0]);
                    }
                }
                zis.closeEntry();
            }
        } catch (InvalidArchiveException e) {
            throw e;
        } catch (IOException e) {
            throw new InvalidArchiveException(displayName + ": unreadable ZIP archive (" + e.getMessage() + ").");
        }

        if (entries == 0) {
            throw new InvalidArchiveException(displayName + ": ZIP archive is empty.");
        }
        if (!foundRootPom && topDirsWithPom.size() > 1) {
            throw new InvalidArchiveException(displayName + ": archive contains multiple ambiguous top-level Maven projects.");
        }
        if (!foundRootPom && !(topEntries.size() == 1 && topDirsWithPom.size() == 1)) {
            throw new InvalidArchiveException(displayName + ": no pom.xml found at archive root or inside a single top-level folder.");
        }
        return entries;
    }

    private static String validateEntryName(String rawName, String displayName) throws InvalidArchiveException {
        if (rawName == null || rawName.isEmpty() || rawName.indexOf('\0') >= 0) {
            throw new InvalidArchiveException(displayName + ": archive contains an invalid entry name.");
        }
        if (rawName.startsWith("/") || rawName.startsWith("\\") || rawName.matches("^[A-Za-z]:.*")) {
            throw new InvalidArchiveException(displayName + ": rejected absolute path in archive (" + rawName + ").");
        }
        String norm = rawName.replace('\\', '/').replaceAll("/+", "/");
        if (norm.startsWith("/")) {
            throw new InvalidArchiveException(displayName + ": rejected absolute path in archive (" + rawName + ").");
        }
        for (String seg : norm.split("/")) {
            if ("..".equals(seg)) {
                throw new InvalidArchiveException(displayName + ": rejected path traversal entry (" + rawName + ").");
            }
        }
        return norm;
    }

    private static boolean isZipMagic(byte[] m) {
        return m[0] == 'P' && m[1] == 'K'
                && ((m[2] == 3 && m[3] == 4) || (m[2] == 5 && m[3] == 6) || (m[2] == 7 && m[3] == 8));
    }
}
