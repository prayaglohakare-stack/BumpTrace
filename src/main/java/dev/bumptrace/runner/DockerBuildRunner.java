package dev.bumptrace.runner;

import dev.bumptrace.model.BuildOutcome;
import dev.bumptrace.model.BuildOutcome.FailureCategory;
import dev.bumptrace.model.BuildOutcome.Status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Containerized Maven build runner adapter.
 * Probes Docker daemon access explicitly; when Docker is unavailable or permission is denied,
 * returns an honest ENVIRONMENT_ERROR instead of silently misrepresenting isolation.
 *
 * NOTE: Hardened container controls are implemented here, but actual runtime isolation depends
 * on the host Docker daemon configuration. Runtime behavior has been validated on local rootless
 * Docker on Linux, not universally verified across all Docker environments or platforms (including
 * rootful, macOS, and Windows). In addition, {@code MavenTreeResolver} currently runs on the host
 * before Docker build execution, so Docker mode does NOT sandbox the complete analysis pipeline.
 */
public final class DockerBuildRunner implements BuildRunner {

    public static final int DEFAULT_MEMORY_MIB = 2048;
    public static final double DEFAULT_CPUS = 2.0;
    public static final int DEFAULT_PIDS_LIMIT = 256;
    public static final int DEFAULT_TMPFS_MIB = 512;

    static final String CONTAINER_WORKSPACE = "/workspace";
    static final String CONTAINER_M2_REPO = "/m2-repo";
    static final String FALLBACK_NON_ROOT_USER = "65534:65534";
    private static final Pattern NUMERIC_UID_GID = Pattern.compile("^\\d+:\\d+$");
    private static final long MAX_UID_GID = 4_294_967_295L; // uint32 max on Linux

    /**
     * Validated resource limits for Docker build containers.
     */
    public record DockerLimits(int memoryMiB, double cpus, int pidsLimit, int tmpfsMiB) {
        public DockerLimits {
            if (memoryMiB < 128 || memoryMiB > 65_536) {
                throw new IllegalArgumentException("memoryMiB must be between 128 and 65536, got: " + memoryMiB);
            }
            if (!Double.isFinite(cpus) || cpus <= 0.0 || cpus > 64.0) {
                throw new IllegalArgumentException("cpus must be finite and in (0, 64], got: " + cpus);
            }
            if (pidsLimit < 16 || pidsLimit > 16_384) {
                throw new IllegalArgumentException("pidsLimit must be between 16 and 16384, got: " + pidsLimit);
            }
            if (tmpfsMiB < 32 || tmpfsMiB > 16_384) {
                throw new IllegalArgumentException("tmpfsMiB must be between 32 and 16384, got: " + tmpfsMiB);
            }
        }

        public static DockerLimits defaults() {
            return new DockerLimits(DEFAULT_MEMORY_MIB, DEFAULT_CPUS, DEFAULT_PIDS_LIMIT, DEFAULT_TMPFS_MIB);
        }

        public String formattedCpus() {
            if (cpus == Math.rint(cpus)) {
                return Long.toString((long) cpus);
            }
            return String.format(Locale.ROOT, "%.2f", cpus);
        }
    }

    public enum DaemonMode {
        ROOTFUL,
        ROOTLESS,
        UNAVAILABLE
    }

    @FunctionalInterface
    interface CleanupAction {
        void removeContainer(String containerName) throws Exception;
    }

    private final String dockerImage;
    private final FailureClassifier classifier = new FailureClassifier();
    private final long timeoutSeconds;
    private final boolean offline;
    private final Path localRepoPath;
    private final DockerLimits limits;
    private final String containerUser;
    private final CleanupAction cleanupAction;

    public DockerBuildRunner(String dockerImage, long timeoutSeconds) {
        this(dockerImage, timeoutSeconds, false, null, DockerLimits.defaults(), resolveHostNonRootUser(), DockerBuildRunner::forceRemoveContainer);
    }

    public DockerBuildRunner(String dockerImage, long timeoutSeconds, boolean offline) {
        this(dockerImage, timeoutSeconds, offline, null, DockerLimits.defaults(), resolveHostNonRootUser(), DockerBuildRunner::forceRemoveContainer);
    }

    public DockerBuildRunner(String dockerImage, long timeoutSeconds, boolean offline, Path localRepoPath) {
        this(dockerImage, timeoutSeconds, offline, localRepoPath, DockerLimits.defaults(), resolveHostNonRootUser(), DockerBuildRunner::forceRemoveContainer);
    }

    public DockerBuildRunner(String dockerImage,
                             long timeoutSeconds,
                             boolean offline,
                             Path localRepoPath,
                             DockerLimits limits,
                             String containerUser) {
        this(dockerImage, timeoutSeconds, offline, localRepoPath, limits, containerUser, DockerBuildRunner::forceRemoveContainer);
    }

    DockerBuildRunner(String dockerImage,
                      long timeoutSeconds,
                      boolean offline,
                      Path localRepoPath,
                      DockerLimits limits,
                      String containerUser,
                      CleanupAction cleanupAction) {
        this.dockerImage = (dockerImage == null || dockerImage.isBlank())
                ? "maven:3.9.12-eclipse-temurin-21"
                : dockerImage;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.offline = offline;
        this.localRepoPath = localRepoPath != null ? localRepoPath.toAbsolutePath().normalize() : null;
        this.limits = limits == null ? DockerLimits.defaults() : limits;
        this.containerUser = validateContainerUser(containerUser);
        this.cleanupAction = cleanupAction == null ? DockerBuildRunner::forceRemoveContainer : cleanupAction;
    }

    public Path localRepoPath() {
        return localRepoPath;
    }

    public DockerLimits limits() {
        return limits;
    }

    public String containerUser() {
        return containerUser;
    }

    public boolean isOffline() {
        return offline;
    }

    @Override
    public String isolationMode() {
        return "DOCKER_CONTAINER(" + dockerImage + ")";
    }

    public static String generateContainerName() {
        return "bumptrace-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public record SocketInfo(boolean exists, boolean isSocket, long ownerUid) {}

    @FunctionalInterface
    interface SocketInspector {
        SocketInfo inspect(Path socketPath) throws IOException;
    }

    /**
     * Resolves the active Docker endpoint preferring {@code DOCKER_HOST} over {@code docker context inspect}.
     */
    static String resolveDockerEndpoint(String dockerHostEnv, String contextInspectOutput) {
        if (dockerHostEnv != null && !dockerHostEnv.isBlank()) {
            return dockerHostEnv.trim();
        }
        if (contextInspectOutput != null && !contextInspectOutput.isBlank()) {
            return contextInspectOutput.trim();
        }
        return "";
    }

    /**
     * Verifies that a {@code ROOTLESS} daemon endpoint is a local Unix socket owned by the invoking host UID.
     * Rejects remote ({@code ssh://}, {@code tcp://}), missing, malformed, non-socket, or foreign-owned endpoints.
     */
    static void verifyLocalRootlessSocketOwnership(String endpoint,
                                                   long invokingUid,
                                                   SocketInspector inspector) throws IOException {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IOException("Refusing rootless 0:0 mapping: active Docker endpoint could not be determined.");
        }
        String trimmed = endpoint.trim();
        if (!trimmed.startsWith("unix://")) {
            throw new IOException("Refusing rootless 0:0 mapping: endpoint is not a local unix:// socket (" + trimmed + ").");
        }
        String socketPathStr = trimmed.substring("unix://".length()).trim();
        if (socketPathStr.isEmpty() || !socketPathStr.startsWith("/") || socketPathStr.chars().anyMatch(Character::isWhitespace)) {
            throw new IOException("Refusing rootless 0:0 mapping: malformed unix:// socket path (" + trimmed + ").");
        }
        if (invokingUid <= 0) {
            throw new IOException("Refusing rootless 0:0 mapping: invalid invoking host UID (" + invokingUid + ").");
        }
        Path socketPath = Path.of(socketPathStr).normalize();
        SocketInfo info = inspector.inspect(socketPath);
        if (info == null || !info.exists()) {
            throw new IOException("Refusing rootless 0:0 mapping: Docker socket does not exist (" + socketPath + ").");
        }
        if (!info.isSocket()) {
            throw new IOException("Refusing rootless 0:0 mapping: endpoint path is not a Unix socket (" + socketPath + ").");
        }
        if (info.ownerUid() != invokingUid) {
            throw new IOException("Refusing rootless 0:0 mapping: socket " + socketPath
                    + " is owned by UID " + info.ownerUid() + ", expected invoking UID " + invokingUid + ".");
        }
    }

    static SocketInfo inspectLocalSocket(Path socketPath) throws IOException {
        if (!Files.exists(socketPath)) {
            return new SocketInfo(false, false, -1L);
        }
        boolean isSocket = !Files.isRegularFile(socketPath) && !Files.isDirectory(socketPath);
        Object uidAttr = Files.getAttribute(socketPath, "unix:uid");
        if (!(uidAttr instanceof Number num)) {
            throw new IOException("Could not read POSIX unix:uid attribute for socket " + socketPath);
        }
        return new SocketInfo(true, isSocket, num.longValue());
    }

    private static String probeActiveDockerEndpoint() {
        String envHost = System.getenv("DOCKER_HOST");
        if (envHost != null && !envHost.isBlank()) {
            return resolveDockerEndpoint(envHost, "");
        }
        String ctxHost = BuildRunner.readCommandCombined(
                List.of("docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"), 5);
        return resolveDockerEndpoint("", ctxHost);
    }

    private static String probeDockerInfo(String pinnedEndpoint) {
        try {
            ProcessBuilder pb = new ProcessBuilder("docker", "info");
            pb.redirectErrorStream(true);
            BuildRunner.applyMinimalEnvironment(pb, null);
            applyPinnedDockerHost(pb, pinnedEndpoint);
            Process p = pb.start();
            BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(p, 8);
            return res.finished() ? res.output() : "";
        } catch (Exception e) {
            return "";
        }
    }

    static void applyPinnedDockerHost(ProcessBuilder pb, String pinnedEndpoint) {
        if (pinnedEndpoint != null && !pinnedEndpoint.isBlank()) {
            pb.environment().put("DOCKER_HOST", pinnedEndpoint.trim());
        }
    }

    private static long resolveInvokingUid() {
        if (BuildRunner.isWindows()) {
            return -1L;
        }
        String uid = BuildRunner.readCommandCombined(List.of("id", "-u"), 3).trim();
        try {
            return Long.parseLong(uid);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * Parses actual {@code docker info} output to determine daemon security mode.
     * Never infers rootless mode from context names, socket paths, or arbitrary substrings.
     */
    static DaemonMode detectDaemonMode(String dockerInfoOutput) {
        if (dockerInfoOutput == null || dockerInfoOutput.isBlank()
                || !dockerInfoOutput.contains("Server Version:")) {
            return DaemonMode.UNAVAILABLE;
        }
        boolean inSecurityOptions = false;
        for (String rawLine : dockerInfoOutput.split("\\R")) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("Security Options:")) {
                inSecurityOptions = true;
                String inline = trimmed.substring("Security Options:".length()).trim();
                if (isRootlessToken(inline)) {
                    return DaemonMode.ROOTLESS;
                }
                continue;
            }
            if (inSecurityOptions) {
                if (rawLine.startsWith(" ") || rawLine.startsWith("\t")) {
                    if (isRootlessToken(trimmed)) {
                        return DaemonMode.ROOTLESS;
                    }
                } else {
                    inSecurityOptions = false;
                }
            }
        }
        return DaemonMode.ROOTFUL;
    }

    private static boolean isRootlessToken(String token) {
        return "rootless".equals(token) || "name=rootless".equals(token);
    }

    /**
     * Selects the effective container {@code --user} value based on the verified daemon mode:
     * - {@link DaemonMode#ROOTFUL}: enforces validated non-root UID:GID (never UID 0).
     * - {@link DaemonMode#ROOTLESS}: uses {@code 0:0}, which inside a rootless user namespace
     *   maps to the unprivileged invoking host UID so bind-mounted workspaces and repos stay writable.
     * - {@link DaemonMode#UNAVAILABLE}: fails fast instead of guessing.
     */
    static String selectEffectiveContainerUser(DaemonMode mode, String configuredNonRootUser) {
        if (mode == null || mode == DaemonMode.UNAVAILABLE) {
            throw new IllegalStateException("Cannot select container user when Docker daemon mode is unavailable.");
        }
        if (mode == DaemonMode.ROOTLESS) {
            return "0:0";
        }
        return validateContainerUser(configuredNonRootUser);
    }

    /**
     * Constructs the hardened Docker CLI command for deterministic testing and execution (rootful default user).
     */
    public List<String> buildDockerCommand(Path projectDir, List<String> mavenGoals, String containerName) {
        return buildDockerCommand(projectDir, mavenGoals, containerName, containerUser);
    }

    /**
     * Constructs the hardened Docker CLI command using an explicit already-selected container user.
     */
    List<String> buildDockerCommand(Path projectDir, List<String> mavenGoals, String containerName, String effectiveUser) {
        Path effectiveHostRepo = localRepoPath != null
                ? localRepoPath
                : Path.of(System.getProperty("user.home"), ".m2", "repository").toAbsolutePath().normalize();

        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("run");
        cmd.add("--rm");
        cmd.add("--name");
        cmd.add(containerName);
        cmd.add("--user");
        cmd.add(effectiveUser);
        cmd.add("--cap-drop=ALL");
        cmd.add("--security-opt=no-new-privileges");
        cmd.add("--read-only");
        cmd.add("--tmpfs");
        cmd.add("/tmp:rw,noexec,nosuid,size=" + limits.tmpfsMiB() + "m");
        cmd.add("--memory=" + limits.memoryMiB() + "m");
        cmd.add("--cpus=" + limits.formattedCpus());
        cmd.add("--pids-limit=" + limits.pidsLimit());
        if (offline) {
            cmd.add("--network=none");
        }
        cmd.add("-e");
        cmd.add("HOME=/tmp");
        cmd.add("-e");
        cmd.add("TMPDIR=/tmp");
        cmd.add("-e");
        cmd.add("MAVEN_CONFIG=/tmp/.m2");
        // Mount only workspace and selected Maven repo (never docker.sock, host HOME, or settings.xml)
        cmd.add("-v");
        cmd.add(projectDir.toAbsolutePath().normalize() + ":" + CONTAINER_WORKSPACE + ":rw");
        cmd.add("-v");
        cmd.add(effectiveHostRepo + ":" + CONTAINER_M2_REPO + ":rw");
        cmd.add("-w");
        cmd.add(CONTAINER_WORKSPACE);
        cmd.add(dockerImage);
        cmd.add("mvn");
        cmd.add("-B");
        cmd.add("-ntp");
        cmd.add("-Dmaven.repo.local=" + CONTAINER_M2_REPO);
        if (offline) {
            cmd.add("-o");
        }
        cmd.addAll(mavenGoals);
        return cmd;
    }

    @Override
    public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals) {
        return runBuild(label, projectDir, mavenGoals, null);
    }

    @Override
    public BuildOutcome runBuild(String label, Path projectDir, List<String> mavenGoals, Consumer<String> logListener) {
        long start = System.currentTimeMillis();
        String pinnedEndpoint = probeActiveDockerEndpoint();
        String probe = probeDockerInfo(pinnedEndpoint);
        DaemonMode daemonMode = detectDaemonMode(probe);
        if (daemonMode == DaemonMode.UNAVAILABLE) {
            String reason = probe.isBlank()
                    ? "Docker daemon unreachable or CLI unavailable."
                    : probe.lines().findFirst().orElse("Docker unavailable.");
            if (logListener != null) {
                logListener.accept("[" + label + "] Docker unavailable: " + LogSanitizer.redact(reason));
            }
            return new BuildOutcome(
                    label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                    -1, System.currentTimeMillis() - start,
                    "docker run --rm " + dockerImage + " mvn -B " + String.join(" ", mavenGoals),
                    isolationMode(), "container:" + dockerImage,
                    List.of("DOCKER_UNAVAILABLE: " + reason),
                    probe.trim(),
                    "Container isolation was requested, but Docker daemon is not accessible on this host."
            );
        }

        if (daemonMode == DaemonMode.ROOTLESS) {
            try {
                verifyLocalRootlessSocketOwnership(pinnedEndpoint, resolveInvokingUid(), DockerBuildRunner::inspectLocalSocket);
            } catch (IOException e) {
                if (logListener != null) {
                    logListener.accept("[" + label + "] " + e.getMessage());
                }
                return new BuildOutcome(
                        label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                        -1, System.currentTimeMillis() - start,
                        "docker run --rm " + dockerImage + " mvn -B " + String.join(" ", mavenGoals),
                        isolationMode(), "container:" + dockerImage,
                        List.of("ROOTLESS_IDENTITY_UNVERIFIED: " + e.getMessage()),
                        "", e.getMessage()
                );
            }
        }

        String effectiveUser = selectEffectiveContainerUser(daemonMode, containerUser);
        if (daemonMode == DaemonMode.ROOTLESS && logListener != null) {
            logListener.accept("[" + label + "] Verified local rootless Docker socket (" + pinnedEndpoint
                    + "); using container user 0:0 (maps to unprivileged invoking host UID via user namespace).");
        }

        Path effectiveHostRepo = localRepoPath != null
                ? localRepoPath
                : Path.of(System.getProperty("user.home"), ".m2", "repository").toAbsolutePath().normalize();
        if (daemonMode == DaemonMode.ROOTFUL) {
            try {
                ensureMountIdentityAccessible(effectiveUser, projectDir, effectiveHostRepo);
            } catch (IOException e) {
                if (logListener != null) {
                    logListener.accept("[" + label + "] " + e.getMessage());
                }
                return new BuildOutcome(
                        label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                        -1, System.currentTimeMillis() - start,
                        "docker run --rm " + dockerImage + " mvn -B " + String.join(" ", mavenGoals),
                        isolationMode(), "container:" + dockerImage,
                        List.of("INACCESSIBLE_CONTAINER_UID: " + e.getMessage()),
                        "", e.getMessage()
                );
            }
        }

        String containerName = generateContainerName();
        List<String> cmd = buildDockerCommand(projectDir, mavenGoals, containerName, effectiveUser);

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            BuildRunner.applyMinimalEnvironment(pb, null);
            applyPinnedDockerHost(pb, pinnedEndpoint);
            Process process = pb.start();
            BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(process, timeoutSeconds,
                    logListener != null ? line -> logListener.accept("[" + label + "] " + line) : null);
            long elapsed = System.currentTimeMillis() - start;
            if (!res.finished()) {
                String cleanupNote = runBoundedCleanup(containerName, logListener, label);
                var c = classifier.classify(-1, true, res.output());
                return new BuildOutcome(label, c.status(), c.category(), -1, elapsed,
                        String.join(" ", cmd), isolationMode(), "container:" + dockerImage,
                        c.signatures(), c.excerpt(),
                        "Docker build timed out." + (cleanupNote.isEmpty() ? "" : " " + cleanupNote));
            }
            var c = classifier.classify(res.exitCode(), false, res.output());
            return new BuildOutcome(label, c.status(), c.category(), res.exitCode(), elapsed,
                    String.join(" ", cmd), isolationMode(), "container:" + dockerImage,
                    c.signatures(), c.excerpt(),
                    res.exitCode() == 0 ? "Docker build succeeded." : "Docker build exited with code " + res.exitCode() + ".");
        } catch (Exception e) {
            boolean wasInterrupted = e instanceof InterruptedException || Thread.currentThread().isInterrupted();
            String cleanupNote = runCleanupPreservingInterrupt(containerName, wasInterrupted, logListener, label);
            String safeErr = LogSanitizer.redact(e.getMessage());
            return new BuildOutcome(label, Status.ENVIRONMENT_ERROR, FailureCategory.ENVIRONMENT_ERROR,
                    -1, System.currentTimeMillis() - start,
                    String.join(" ", cmd), isolationMode(), "container:" + dockerImage,
                    List.of(e.getClass().getSimpleName() + ": " + safeErr),
                    "", "Failed to execute Docker command: " + safeErr + (cleanupNote.isEmpty() ? "" : " " + cleanupNote));
        }
    }

    /**
     * Clears the thread interrupt flag only while running bounded container cleanup, then restores it
     * so callers never lose interruption state.
     */
    String runCleanupPreservingInterrupt(String containerName,
                                         boolean wasInterrupted,
                                         Consumer<String> logListener,
                                         String label) {
        if (wasInterrupted) {
            Thread.interrupted();
        }
        String cleanupNote = runBoundedCleanup(containerName, logListener, label);
        if (wasInterrupted) {
            Thread.currentThread().interrupt();
        }
        return cleanupNote;
    }

    /**
     * Fail-fast check preventing the fallback {@code 65534:65534} identity from running against
     * host-owned Unix directories (e.g. {@code 0700}) where writes would predictably fail.
     */
    static void ensureMountIdentityAccessible(String containerUser, Path workspace, Path repo) throws IOException {
        if (BuildRunner.isWindows() || !FALLBACK_NON_ROOT_USER.equals(containerUser)) {
            return;
        }
        for (Path mount : List.of(workspace, repo)) {
            if (mount == null || !Files.exists(mount)) {
                continue;
            }
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(mount);
            boolean canWrite = perms.contains(PosixFilePermission.OTHERS_WRITE);
            boolean canSearch = !Files.isDirectory(mount) || perms.contains(PosixFilePermission.OTHERS_EXECUTE);
            if (!canWrite || !canSearch) {
                throw new IOException("Refusing fallback non-root UID:GID " + FALLBACK_NON_ROOT_USER
                        + ": mount " + mount.toAbsolutePath().normalize()
                        + " is not writable/searchable by others (permissions: " + perms + ").");
            }
        }
    }

    /**
     * Runs container cleanup without overwriting or suppressing the primary execution error.
     * Kept package-private; tested directly via {@code dev.bumptrace.runner.DockerBuildRunnerCleanupTest}.
     */
    String runBoundedCleanup(String containerName, Consumer<String> logListener, String label) {
        try {
            cleanupAction.removeContainer(containerName);
            return "";
        } catch (Exception ce) {
            String msg = "Container cleanup failed for " + containerName + ": " + LogSanitizer.redact(ce.getMessage());
            if (logListener != null) {
                logListener.accept("[" + label + "] " + msg);
            }
            return msg;
        }
    }

    private static void forceRemoveContainer(String containerName) throws Exception {
        forceRemoveContainer(List.of("docker", "rm", "-f", containerName), 10);
    }

    static void forceRemoveContainer(List<String> rmCmd, long timeoutSeconds) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(rmCmd);
        pb.redirectErrorStream(true);
        BuildRunner.applyMinimalEnvironment(pb, null);
        Process p = pb.start();
        BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(p, Math.max(1, timeoutSeconds));
        if (!res.finished()) {
            throw new IOException("docker rm -f timed out after " + timeoutSeconds + "s: " + String.join(" ", rmCmd));
        }
        if (res.exitCode() != 0) {
            String detail = res.output() == null ? "" : res.output().trim();
            throw new IOException("docker rm -f exited " + res.exitCode()
                    + (detail.isEmpty() ? "" : ": " + detail));
        }
    }

    static String validateContainerUser(String user) {
        if (user == null || user.isBlank()) {
            return FALLBACK_NON_ROOT_USER;
        }
        String trimmed = user.trim();
        if (!NUMERIC_UID_GID.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("containerUser must be numeric uid:gid, got: " + user);
        }
        String[] parts = trimmed.split(":");
        long uid;
        long gid;
        try {
            uid = Long.parseLong(parts[0]);
            gid = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("containerUser UID/GID overflow: " + user, e);
        }
        if (uid == 0L) {
            throw new IllegalArgumentException("Refusing to run Docker build container as root UID 0: " + trimmed);
        }
        if (uid < 0L || uid > MAX_UID_GID || gid < 0L || gid > MAX_UID_GID) {
            throw new IllegalArgumentException("containerUser UID/GID out of range [0, " + MAX_UID_GID + "]: " + trimmed);
        }
        return uid + ":" + gid;
    }

    static String resolveHostNonRootUser() {
        if (BuildRunner.isWindows()) {
            return FALLBACK_NON_ROOT_USER;
        }
        String uid = BuildRunner.readCommandCombined(List.of("id", "-u"), 3).trim();
        String gid = BuildRunner.readCommandCombined(List.of("id", "-g"), 3).trim();
        if (uid.matches("\\d+") && gid.matches("\\d+") && !"0".equals(uid)) {
            return uid + ":" + gid;
        }
        return FALLBACK_NON_ROOT_USER;
    }
}
