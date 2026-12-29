package dev.bumptrace;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bumptrace.server.BumpTraceServer;
import dev.bumptrace.server.JobRecord;
import dev.bumptrace.server.JobRecord.JobStatus;
import dev.bumptrace.server.JobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class BumpTraceServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void healthValidateJobsAndSecurityGuardsWorkOverHttp() throws Exception {
        Path docsDir = Path.of("docs").toAbsolutePath();
        Path jobsDir = tempDir.resolve("jobs");
        Path javaHome = Path.of(System.getProperty("java.home"));

        try (BumpTraceServer srv = new BumpTraceServer(0, jobsDir, docsDir, javaHome)) {
            srv.start();
            String base = "http://127.0.0.1:" + srv.port();
            HttpClient client = HttpClient.newHttpClient();

            // 1. Health endpoint (unauthenticated, must NOT expose API token or host javaHome)
            var healthRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, healthRes.statusCode());
            assertTrue(healthRes.body().contains("\"localOnly\":true"));
            assertTrue(healthRes.body().contains("\"authRequired\":true"));
            assertTrue(healthRes.body().contains("NOT a secure sandbox"));
            assertFalse(healthRes.body().contains(srv.apiToken()));
            assertFalse(healthRes.body().contains("\"javaHome\""));
            assertEquals("DENY", healthRes.headers().firstValue("X-Frame-Options").orElse(""));
            assertEquals("no-referrer", healthRes.headers().firstValue("Referrer-Policy").orElse(""));

            // 1b. Protected endpoints reject missing/invalid token & query-param token with 401
            var noAuthJobs = client.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, noAuthJobs.statusCode());

            var queryTokenJobs = client.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs?token=" + srv.apiToken())).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, queryTokenJobs.statusCode());

            var wrongTokenVal = client.send(HttpRequest.newBuilder(URI.create(base + "/api/validate"))
                    .header("Content-Type", "application/json")
                    .header(BumpTraceServer.TOKEN_HEADER, "wrong-token-value")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, wrongTokenVal.statusCode());

            // 1c. Exact Origin/CORS policy blocks spoofed hosts and wrong ports
            for (String badOrigin : List.of(
                    "http://localhost.evil.com",
                    "http://127.0.0.1.attacker.test",
                    "http://localhost:3000",
                    "https://evil.example",
                    "null")) {
                var spoofRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/validate"))
                        .header("Origin", badOrigin)
                        .header("Content-Type", "application/json")
                        .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken())
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(403, spoofRes.statusCode(), "Expected 403 for Origin: " + badOrigin);
                assertTrue(spoofRes.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
            }

            // 1d. Allowed exact Origins pass CORS
            var okCors = client.send(HttpRequest.newBuilder(URI.create(base + "/api/health"))
                    .header("Origin", "https://prayaglohakare-stack.github.io")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okCors.statusCode());
            assertEquals("https://prayaglohakare-stack.github.io",
                    okCors.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            assertTrue(okCors.headers().firstValue("Access-Control-Allow-Headers").orElse("")
                    .contains(BumpTraceServer.TOKEN_HEADER));

            // 2. Preflight validation — valid GitHub
            var validGitRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/validate"))
                    .header("Content-Type", "application/json")
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken())
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"repoUrl":"https://github.com/assertj/assertj-guava","preRef":"5705970602","breakingRef":"0968864d08","goals":"verify","timeoutSeconds":"240"}
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, validGitRes.statusCode());
            assertTrue(validGitRes.body().contains("\"valid\":true"));

            // 3. Preflight validation — disallowed goal & unsafe scheme
            var badGitRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/validate"))
                    .header("Content-Type", "application/json")
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken())
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"repoUrl":"file:///etc/passwd","preRef":"a","breakingRef":"b","goals":"-Dexec=evil","timeoutSeconds":"5"}
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badGitRes.statusCode());
            assertTrue(badGitRes.body().contains("\"valid\":false"));

            // 4. Preflight validation — invalid Zip Slip archive rejected
            byte[] badZip = zipBytes(Map.of("pom.xml", "<project/>", "../escape.txt", "boom"));
            byte[] mpBad = buildMultipart("b1", Map.of("goals", "verify"), Map.of("preZip", badZip, "breakingZip", badZip));
            var badZipRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/validate"))
                    .header("Content-Type", "multipart/form-data; boundary=b1")
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mpBad))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badZipRes.statusCode());
            assertTrue(badZipRes.body().contains("path traversal"));

            // 5. Preflight validation — valid ZIP pair passes
            byte[] goodZip = zipBytes(Map.of("pom.xml", "<project><modelVersion>4.0.0</modelVersion><groupId>io.test</groupId><artifactId>demo</artifactId><version>1.0</version></project>"));
            byte[] mpGood = buildMultipart("b2", Map.of("goals", "validate", "timeoutSeconds", "120"), Map.of("preZip", goodZip, "breakingZip", goodZip));
            var goodZipRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/validate"))
                    .header("Content-Type", "multipart/form-data; boundary=b2")
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mpGood))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, goodZipRes.statusCode());
            assertTrue(goodZipRes.body().contains("\"valid\":true"));

            // 6. Unknown job 404 & invalid job id 400
            var notFound = client.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs/00000000-0000-0000-0000-000000000000"))
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken()).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, notFound.statusCode());

            var badId = client.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs/not_valid!"))
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken()).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badId.statusCode());

            // 6b. DELETE semantics: running -> 409, completed -> 200, repeated -> 404
            String runningId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
            String doneId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
            srv.store().save(new JobRecord(
                    runningId, "zip", "running-demo", "pre.zip", "brk.zip",
                    null, List.of("verify"), 120, false, false, javaHome.toString(),
                    JobStatus.RUNNING_ANALYSIS, "Working", "2026-12-29T00:00:00Z", "2026-12-29T00:00:01Z",
                    null, null, null, false, false
            ));
            srv.store().save(new JobRecord(
                    doneId, "zip", "done-demo", "pre.zip", "brk.zip",
                    null, List.of("verify"), 120, false, false, javaHome.toString(),
                    JobStatus.SUCCEEDED, "Done", "2026-12-29T00:00:00Z", "2026-12-29T00:01:00Z",
                    "2026-12-29T00:01:00Z", "CONFIRMED_CAUSE", null, false, false
            ));
            var delRunning = client.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs/" + runningId))
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken()).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, delRunning.statusCode());

            var delDone = client.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs/" + doneId))
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken()).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, delDone.statusCode());

            var delAgain = client.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs/" + doneId))
                    .header(BumpTraceServer.TOKEN_HEADER, srv.apiToken()).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, delAgain.statusCode());

            // 7. Static analyze page served on loopback (unauthenticated)
            var pageRes = client.send(HttpRequest.newBuilder(URI.create(base + "/analyze/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, pageRes.statusCode());
            assertTrue(pageRes.body().contains("Analyze your"));

            // 8. Static traversal rejected
            var travRes = client.send(HttpRequest.newBuilder(URI.create(base + "/..%2Fpom.xml")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(travRes.statusCode() == 403 || travRes.statusCode() == 404);
        }
    }

    @Test
    void jobStorePersistsCompletedAndMarksInterruptedJobsOnRestart() throws IOException {
        Path jobsDir = tempDir.resolve("persist");
        JobStore store1 = new JobStore(jobsDir);
        store1.save(new JobRecord(
                "11111111-1111-1111-1111-111111111111", "zip", "done-proj", "pre.zip", "brk.zip",
                null, List.of("verify"), 240, false, false, "/usr/lib/jvm/java-21",
                JobStatus.SUCCEEDED, "Done", "2026-12-29T00:00:00Z", "2026-12-29T00:01:00Z", "2026-12-29T00:01:00Z",
                "CONFIRMED_CAUSE", null, true, true
        ));
        store1.save(new JobRecord(
                "22222222-2222-2222-2222-222222222222", "github", "running-proj", "a", "b",
                "https://github.com/org/repo", List.of("verify"), 240, false, false, "/usr/lib/jvm/java-21",
                JobStatus.RUNNING_ANALYSIS, "Running", "2026-12-29T00:02:00Z", "2026-12-29T00:02:10Z", null,
                null, null, false, false
        ));

        JobStore store2 = new JobStore(jobsDir);
        assertEquals(JobStatus.SUCCEEDED, store2.get("11111111-1111-1111-1111-111111111111").orElseThrow().status());
        assertEquals(JobStatus.FAILED, store2.get("22222222-2222-2222-2222-222222222222").orElseThrow().status());
        assertTrue(store2.get("22222222-2222-2222-2222-222222222222").orElseThrow().errorMessage().contains("interrupted"));

        // Corrupt metadata directory is skipped safely on reload
        Path corruptDir = jobsDir.resolve("33333333-3333-3333-3333-333333333333");
        Files.createDirectories(corruptDir);
        Files.writeString(corruptDir.resolve("job.json"), "{ not valid json");
        JobStore store3 = new JobStore(jobsDir);
        assertEquals(2, store3.list().size());

        // Logs redact secrets and respect 1 MiB disk cap
        String logId = "11111111-1111-1111-1111-111111111111";
        store3.appendLog(logId, "token=secret X-BumpTrace-Token: abcdefghijklmnop Bearer supersecretvalue123");
        String logs = store3.readLogs(logId);
        assertFalse(logs.contains("abcdefghijklmnop"));
        assertFalse(logs.contains("supersecretvalue123"));
        assertTrue(logs.contains("<REDACTED>"));

        String bigChunk = "x".repeat(64 * 1024);
        for (int i = 0; i < 20; i++) {
            store3.appendLog(logId, bigChunk);
        }
        assertTrue(Files.size(store3.logFile(logId)) <= JobStore.MAX_JOB_LOG_BYTES + 256);
    }

    private static byte[] zipBytes(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] buildMultipart(String boundary, Map<String, String> fields, Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (var f : fields.entrySet()) {
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write((f.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        for (var file : files.entrySet()) {
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + file.getKey() + "\"; filename=\"" + file.getKey() + ".zip\"\r\n").getBytes(StandardCharsets.UTF_8));
            out.write("Content-Type: application/zip\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.write(file.getValue());
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }
}
