package dev.bumptrace.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.bumptrace.runner.LogSanitizer;
import dev.bumptrace.server.JobRecord.JobStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Thread-safe persistent local store for analysis job metadata, execution logs, and reports.
 * Reloads completed/failed jobs from disk on restart and marks previously in-flight jobs interrupted.
 */
public final class JobStore {

    public static final long MAX_JOB_LOG_BYTES = 1024L * 1024; // 1 MiB cap per job log on disk
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final Path jobsDir;
    private final Map<String, JobRecord> jobs = new ConcurrentHashMap<>();

    public JobStore(Path jobsDir) throws IOException {
        this.jobsDir = jobsDir.toAbsolutePath().normalize();
        Files.createDirectories(this.jobsDir);
        loadExistingJobs();
    }

    public Path jobsDir() {
        return jobsDir;
    }

    public Path jobDir(String jobId) {
        return jobsDir.resolve(jobId).normalize();
    }

    public Path logFile(String jobId) {
        return jobDir(jobId).resolve("job.log");
    }

    public Path jsonReportFile(String jobId) {
        return jobDir(jobId).resolve("report.json");
    }

    public Path htmlReportFile(String jobId) {
        return jobDir(jobId).resolve("report.html");
    }

    public static boolean isValidJobId(String jobId) {
        return jobId != null && jobId.matches("^[a-f0-9-]{8,64}$");
    }

    public synchronized void save(JobRecord record) throws IOException {
        if (!isValidJobId(record.jobId())) {
            throw new IllegalArgumentException("Invalid job identifier.");
        }
        Path dir = jobDir(record.jobId());
        if (!dir.startsWith(jobsDir) || dir.equals(jobsDir)) {
            throw new IllegalArgumentException("Job directory escapes jobs store.");
        }
        Files.createDirectories(dir);
        MAPPER.writeValue(dir.resolve("job.json").toFile(), record);
        jobs.put(record.jobId(), record);
    }

    public Optional<JobRecord> get(String jobId) {
        if (!isValidJobId(jobId)) {
            return Optional.empty();
        }
        return Optional.ofNullable(jobs.get(jobId));
    }

    public List<JobRecord> list() {
        return jobs.values().stream()
                .sorted(Comparator.comparing(JobRecord::createdAt).reversed())
                .toList();
    }

    public synchronized void appendLog(String jobId, String message) {
        if (!isValidJobId(jobId)) {
            return;
        }
        try {
            Path log = logFile(jobId);
            if (!log.startsWith(jobsDir)) {
                return;
            }
            Files.createDirectories(log.getParent());
            long currentSize = Files.exists(log) ? Files.size(log) : 0;
            if (currentSize >= MAX_JOB_LOG_BYTES) {
                return;
            }
            String safe = LogSanitizer.redact(message);
            String line = "[" + Instant.now() + "] " + safe + System.lineSeparator();
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            if (currentSize + bytes.length > MAX_JOB_LOG_BYTES) {
                String marker = "[" + Instant.now() + "] ... (log output capped at 1 MiB)" + System.lineSeparator();
                Files.writeString(log, marker, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return;
            }
            Files.write(log, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // Best-effort log persistence
        }
    }

    public String readLogs(String jobId) throws IOException {
        Path log = logFile(jobId);
        if (!Files.isRegularFile(log)) {
            return "";
        }
        return Files.readString(log, StandardCharsets.UTF_8);
    }

    public synchronized boolean delete(String jobId) throws IOException {
        if (!isValidJobId(jobId)) {
            return false;
        }
        JobRecord existing = jobs.get(jobId);
        if (existing == null) {
            return false;
        }
        if (!existing.isTerminal()) {
            throw new IllegalStateException("Cannot delete a job that is still running.");
        }
        Path dir = jobDir(jobId);
        if (!dir.startsWith(jobsDir) || dir.equals(jobsDir)) {
            throw new IllegalArgumentException("Job directory escapes jobs store.");
        }
        dev.bumptrace.experiment.CounterfactualInvestigator.deleteQuietly(dir);
        jobs.remove(jobId);
        return true;
    }

    private void loadExistingJobs() throws IOException {
        try (Stream<Path> children = Files.list(jobsDir)) {
            for (Path child : children.toList()) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                Path meta = child.resolve("job.json");
                if (!Files.isRegularFile(meta)) {
                    continue;
                }
                try {
                    JobRecord loaded = MAPPER.readValue(meta.toFile(), JobRecord.class);
                    if (!loaded.isTerminal()) {
                        String now = Instant.now().toString();
                        loaded = new JobRecord(
                                loaded.jobId(), loaded.sourceMode(), loaded.projectName(),
                                loaded.preRef(), loaded.breakingRef(), loaded.repoUrl(),
                                loaded.goals(), loaded.timeoutSeconds(), loaded.useDocker(),
                                loaded.offline(), loaded.javaHome(),
                                JobStatus.FAILED,
                                "Interrupted by server restart.",
                                loaded.createdAt(), now, now,
                                loaded.summaryVerdict(),
                                "Analysis was interrupted because the local server stopped before completion.",
                                Files.isRegularFile(jsonReportFile(loaded.jobId())),
                                Files.isRegularFile(htmlReportFile(loaded.jobId()))
                        );
                        MAPPER.writeValue(meta.toFile(), loaded);
                    }
                    jobs.put(loaded.jobId(), loaded);
                } catch (IOException e) {
                    System.err.println("Skipping corrupt job metadata at " + meta.getParent().getFileName() + ": " + e.getMessage());
                }
            }
        }
    }
}
