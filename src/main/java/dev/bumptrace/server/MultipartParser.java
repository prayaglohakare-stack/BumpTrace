package dev.bumptrace.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal, dependency-free RFC 7578 multipart/form-data parser with strict upload size limits.
 * Writes uploaded file parts to disk inside a temporary directory and returns text fields in memory.
 */
public final class MultipartParser {

    public static final long MAX_REQUEST_BYTES = 110L * 1024 * 1024; // two 50 MiB ZIPs + overhead
    private static final Pattern BOUNDARY = Pattern.compile("boundary=(?:\"([^\"]+)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME = Pattern.compile("name=\"([^\"]+)\"");
    private static final Pattern FILENAME = Pattern.compile("filename=\"([^\"]*)\"");

    public record UploadedFile(String filename, Path tempFile, long sizeBytes) {}

    public record ParsedMultipart(Map<String, String> fields, Map<String, UploadedFile> files) {}

    public ParsedMultipart parse(String contentType, InputStream body, Path tempDir, long maxBytes) throws IOException {
        if (contentType == null || !contentType.toLowerCase().startsWith("multipart/form-data")) {
            throw new IOException("Expected multipart/form-data content type.");
        }
        Matcher bm = BOUNDARY.matcher(contentType);
        if (!bm.find()) {
            throw new IOException("Missing multipart boundary.");
        }
        String boundaryStr = bm.group(1) != null ? bm.group(1) : bm.group(2);
        byte[] all = readBounded(body, maxBytes);
        byte[] boundaryBytes = ("--" + boundaryStr).getBytes(StandardCharsets.ISO_8859_1);
        byte[] headerSep = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

        Files.createDirectories(tempDir);
        Map<String, String> fields = new LinkedHashMap<>();
        Map<String, UploadedFile> files = new LinkedHashMap<>();

        int pos = indexOf(all, boundaryBytes, 0);
        if (pos < 0) {
            throw new IOException("Malformed multipart body: boundary not found.");
        }

        while (pos >= 0) {
            int afterBoundary = pos + boundaryBytes.length;
            if (afterBoundary + 1 < all.length && all[afterBoundary] == '-' && all[afterBoundary + 1] == '-') {
                break; // closing boundary
            }
            if (afterBoundary + 1 < all.length && all[afterBoundary] == '\r' && all[afterBoundary + 1] == '\n') {
                afterBoundary += 2;
            }
            int nextBoundary = indexOf(all, boundaryBytes, afterBoundary);
            if (nextBoundary < 0) {
                break;
            }
            int partEnd = nextBoundary;
            if (partEnd >= 2 && all[partEnd - 2] == '\r' && all[partEnd - 1] == '\n') {
                partEnd -= 2;
            }
            int hdrEnd = indexOf(all, headerSep, afterBoundary);
            if (hdrEnd < 0 || hdrEnd > partEnd) {
                pos = nextBoundary;
                continue;
            }
            String headers = new String(all, afterBoundary, hdrEnd - afterBoundary, StandardCharsets.UTF_8);
            int dataStart = hdrEnd + headerSep.length;
            int dataLen = Math.max(0, partEnd - dataStart);

            Matcher nm = NAME.matcher(headers);
            if (nm.find()) {
                String fieldName = nm.group(1);
                Matcher fm = FILENAME.matcher(headers);
                if (fm.find()) {
                    String origName = fm.group(1);
                    if (origName != null && !origName.isBlank() && dataLen > 0) {
                        String safe = origName.replaceAll("[^A-Za-z0-9._-]", "_");
                        Path tmpFile = Files.createTempFile(tempDir, "upload-" + fieldName + "-", "-" + safe);
                        Files.write(tmpFile, Arrays.copyOfRange(all, dataStart, dataStart + dataLen));
                        files.put(fieldName, new UploadedFile(origName, tmpFile, dataLen));
                    }
                } else {
                    fields.put(fieldName, new String(all, dataStart, dataLen, StandardCharsets.UTF_8).trim());
                }
            }
            pos = nextBoundary;
        }
        return new ParsedMultipart(fields, files);
    }

    private static byte[] readBounded(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Request body exceeds maximum upload limit of " + (maxBytes / (1024 * 1024)) + " MiB.");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
