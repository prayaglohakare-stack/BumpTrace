package dev.bumptrace.resolver;

import dev.bumptrace.model.ArtifactCoord;
import dev.bumptrace.model.DependencyNode;
import dev.bumptrace.runner.BuildRunner;
import dev.bumptrace.runner.LogSanitizer;
import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.CollectResult;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves Maven dependency trees using Eclipse Maven Resolver (Aether) for artifact/transitive
 * inspection and JAR resolution, plus a reactor-accurate `mvn dependency:tree` parser for full
 * project POMs (including parent inheritance, BOM imports, properties, and profiles).
 */
public final class MavenTreeResolver {

    private static final Pattern TREE_LINE = Pattern.compile("^\\[INFO\\] ([|+\\\\\\- ]*)([A-Za-z0-9_.\\-]+:[A-Za-z0-9_.\\-]+:[A-Za-z0-9_.\\-]+:[^\\s]+(?:\\s+.*)?)$");
    private static final String CENTRAL_URL = "https://repo1.maven.org/maven2/";

    public static final long DEFAULT_TIMEOUT_SECONDS = 180;

    private final Path localRepoPath;
    private final String mavenExecutable;
    private final Path javaHome;
    private final boolean offline;
    private final long timeoutSeconds;

    public MavenTreeResolver(Path localRepoPath, String mavenExecutable, Path javaHome) {
        this(localRepoPath, mavenExecutable, javaHome, false, DEFAULT_TIMEOUT_SECONDS);
    }

    public MavenTreeResolver(Path localRepoPath, String mavenExecutable, Path javaHome, boolean offline) {
        this(localRepoPath, mavenExecutable, javaHome, offline, DEFAULT_TIMEOUT_SECONDS);
    }

    public MavenTreeResolver(Path localRepoPath, String mavenExecutable, Path javaHome, boolean offline, long timeoutSeconds) {
        this.localRepoPath = localRepoPath;
        this.mavenExecutable = BuildRunner.resolveMavenExecutable(mavenExecutable);
        this.javaHome = javaHome;
        this.offline = offline;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
    }

    public boolean isOffline() {
        return offline;
    }

    public static MavenTreeResolver defaultResolver() {
        Path defaultM2 = Path.of(System.getProperty("user.home"), ".m2", "repository");
        String jh = System.getenv("JAVA_HOME");
        Path javaHomePath = (jh != null && !jh.isBlank()) ? Path.of(jh) : Path.of(System.getProperty("java.home"));
        return new MavenTreeResolver(defaultM2, "mvn", javaHomePath);
    }

    /**
     * Resolves a project's full effective dependency tree via `mvn dependency:tree`
     * so parent POMs, BOMs, property interpolation, and Maven nearest-version mediation match the real build.
     */
    public DependencyNode resolveProjectTree(Path projectDir) throws IOException, InterruptedException {
        Path outputFile = Files.createTempFile("bumptrace-tree-", ".txt");
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(mavenExecutable);
            cmd.add("-B");
            cmd.add("-ntp");
            if (offline) {
                cmd.add("-o");
            }
            cmd.add("org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree");
            cmd.add("-DoutputType=text");
            cmd.add("-DoutputFile=" + outputFile.toAbsolutePath());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(projectDir.toFile());
            pb.redirectErrorStream(true);
            BuildRunner.applyMinimalEnvironment(pb, javaHome);

            Process process = pb.start();
            BuildRunner.ProcessResult res = BuildRunner.executeWithTimeout(process, timeoutSeconds);
            if (!res.finished()) {
                throw new IOException("Timed out resolving Maven dependency tree after " + timeoutSeconds + "s.");
            }
            if (res.exitCode() != 0 || !Files.exists(outputFile) || Files.size(outputFile) == 0) {
                throw new IOException("Failed to run maven-dependency-plugin:tree (exit "
                        + res.exitCode() + "):\n" + LogSanitizer.redact(tail(res.output(), 40)));
            }
            List<String> lines = Files.readAllLines(outputFile, StandardCharsets.UTF_8);
            return parseDependencyTreeText(lines);
        } finally {
            Files.deleteIfExists(outputFile);
        }
    }

    /**
     * Resolves a single artifact's transitive dependency tree directly with Maven Resolver (Aether),
     * without invoking an external Maven process.
     */
    public DependencyNode resolveArtifactTreeWithAether(String groupId, String artifactId, String version) throws Exception {
        RepositorySystem system = new RepositorySystemSupplier().get();
        DefaultRepositorySystemSession session = newSession(system);
        RemoteRepository central = new RemoteRepository.Builder("central", "default", CENTRAL_URL).build();

        Artifact rootArtifact = new DefaultArtifact(groupId, artifactId, "jar", version);
        CollectRequest collectRequest = new CollectRequest();
        collectRequest.setRoot(new Dependency(rootArtifact, "compile"));
        collectRequest.setRepositories(List.of(central));

        CollectResult result = system.collectDependencies(session, collectRequest);
        return convertAetherNode(result.getRoot(), 0, new ArrayList<>());
    }

    /**
     * Resolves and returns the local JAR file for a Maven artifact using Maven Resolver (Aether).
     */
    public Optional<Path> resolveJar(String groupId, String artifactId, String classifier, String version) {
        try {
            RepositorySystem system = new RepositorySystemSupplier().get();
            DefaultRepositorySystemSession session = newSession(system);
            RemoteRepository central = new RemoteRepository.Builder("central", "default", CENTRAL_URL).build();

            String cls = (classifier == null) ? "" : classifier;
            Artifact artifact = new DefaultArtifact(groupId, artifactId, cls, "jar", version);
            ArtifactRequest req = new ArtifactRequest(artifact, List.of(central), null);
            ArtifactResult res = system.resolveArtifact(session, req);
            if (res.isResolved() && res.getArtifact() != null && res.getArtifact().getFile() != null) {
                return Optional.of(res.getArtifact().getFile().toPath());
            }
        } catch (Exception ignored) {
            // Caller records missing JAR honestly in BytecodeDiffResult
        }
        return Optional.empty();
    }

    /**
     * Parses `maven-dependency-plugin:tree` plain-text output (both file output and [INFO] log lines).
     */
    public static DependencyNode parseDependencyTreeText(List<String> lines) {
        List<String> cleaned = new ArrayList<>();
        for (String line : lines) {
            if (line == null || line.isBlank()) {
                continue;
            }
            if (line.startsWith("[INFO]")) {
                Matcher m = TREE_LINE.matcher(line);
                if (m.matches()) {
                    cleaned.add(m.group(1) + m.group(2));
                }
            } else {
                cleaned.add(line);
            }
        }
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("Dependency tree output is empty.");
        }

        MutableNode root = new MutableNode(parseCoord(cleaned.get(0).trim()), 0, List.of(parseCoord(cleaned.get(0).trim()).gaKey()));
        Deque<MutableNode> stack = new ArrayDeque<>();
        stack.push(root);

        for (int i = 1; i < cleaned.size(); i++) {
            String raw = cleaned.get(i);
            int coordStart = findCoordStart(raw);
            if (coordStart <= 0) {
                continue;
            }
            String prefix = raw.substring(0, coordStart);
            int depth = Math.max(1, prefix.length() / 3);
            String coordStr = raw.substring(coordStart).trim();
            // Strip trailing Maven annotations such as " (version managed from ...)"
            int spaceIdx = coordStr.indexOf(' ');
            if (spaceIdx > 0) {
                coordStr = coordStr.substring(0, spaceIdx);
            }
            ArtifactCoord coord = parseCoord(coordStr);

            while (stack.size() > depth) {
                stack.pop();
            }
            MutableNode parent = stack.peek();
            if (parent == null) {
                parent = root;
            }
            List<String> path = new ArrayList<>(parent.path);
            path.add(coord.gaKey());
            MutableNode node = new MutableNode(coord, depth, path);
            parent.children.add(node);
            stack.push(node);
        }

        return root.freeze();
    }

    static ArtifactCoord parseCoord(String text) {
        String[] parts = text.trim().split(":");
        // Formats:
        // g:a:packaging:version (root)
        // g:a:packaging:version:scope
        // g:a:packaging:classifier:version:scope
        if (parts.length == 4) {
            return new ArtifactCoord(parts[0], parts[1], parts[3], "compile", parts[2], "");
        } else if (parts.length == 5) {
            return new ArtifactCoord(parts[0], parts[1], parts[3], parts[4], parts[2], "");
        } else if (parts.length >= 6) {
            return new ArtifactCoord(parts[0], parts[1], parts[4], parts[5], parts[2], parts[3]);
        }
        throw new IllegalArgumentException("Unrecognized Maven coordinate: " + text);
    }

    private static int findCoordStart(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c != '+' && c != '-' && c != '|' && c != '\\' && c != ' ') {
                return i;
            }
        }
        return -1;
    }

    private DefaultRepositorySystemSession newSession(RepositorySystem system) {
        DefaultRepositorySystemSession session = MavenRepositorySystemUtils.newSession();
        LocalRepository localRepo = new LocalRepository(localRepoPath.toFile());
        session.setLocalRepositoryManager(system.newLocalRepositoryManager(session, localRepo));
        session.setOffline(offline);
        session.setConfigProperty(DependencyManagerUtils.CONFIG_PROP_VERBOSE, true);
        return session;
    }

    private DependencyNode convertAetherNode(org.eclipse.aether.graph.DependencyNode aetherNode,
                                             int depth,
                                             List<String> parentPath) {
        Artifact a = aetherNode.getArtifact();
        String scope = (aetherNode.getDependency() != null && aetherNode.getDependency().getScope() != null)
                ? aetherNode.getDependency().getScope() : "compile";
        ArtifactCoord coord = new ArtifactCoord(
                a.getGroupId(), a.getArtifactId(), a.getVersion(), scope, a.getExtension(), a.getClassifier());
        List<String> currentPath = new ArrayList<>(parentPath);
        currentPath.add(coord.gaKey());
        List<DependencyNode> children = new ArrayList<>();
        for (org.eclipse.aether.graph.DependencyNode child : aetherNode.getChildren()) {
            children.add(convertAetherNode(child, depth + 1, currentPath));
        }
        return new DependencyNode(coord, depth, currentPath, children);
    }

    private static String tail(String text, int maxLines) {
        String[] lines = text.split("\\R");
        int start = Math.max(0, lines.length - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }

    private static final class MutableNode {
        final ArtifactCoord coord;
        final int depth;
        final List<String> path;
        final List<MutableNode> children = new ArrayList<>();

        MutableNode(ArtifactCoord coord, int depth, List<String> path) {
            this.coord = coord;
            this.depth = depth;
            this.path = path;
        }

        DependencyNode freeze() {
            List<DependencyNode> frozen = new ArrayList<>(children.size());
            for (MutableNode c : children) {
                frozen.add(c.freeze());
            }
            return new DependencyNode(coord, depth, path, frozen);
        }
    }
}
