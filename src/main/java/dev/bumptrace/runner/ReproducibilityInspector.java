package dev.bumptrace.runner;

import dev.bumptrace.experiment.CounterfactualInvestigator;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Computes non-secret Maven reproducibility metadata (config file presence + SHA-256 digests,
 * project .mvn/ configuration, dynamic dependency version ranges) and manages BumpTrace-owned
 * session-isolated local repositories.
 *
 * Never stores raw settings, credentials, tokens, or sensitive environment values.
 */
public final class ReproducibilityInspector {

    private static final Pattern VERSION_RANGE = Pattern.compile("^[\\[(][^,]*,[^\\])]*[\\])]$");

    private ReproducibilityInspector() {}

    public enum RepositoryMode {
        SHARED_HOST,
        USER_LOCAL_REPO,
        SESSION_ISOLATED
    }

    /**
     * Additive non-secret reproducibility metadata stored in JSON schema v1.0 reports.
     */
    public record ReproducibilityInfo(
            String repositoryMode,
            String localRepositoryPath,
            List<String> mavenGoals,
            boolean hostSettingsPresent,
            String hostSettingsSha256,
            boolean hostToolchainsPresent,
            String hostToolchainsSha256,
            boolean projectMavenConfigPresent,
            String projectMavenConfigSha256,
            boolean projectExtensionsPresent,
            String projectExtensionsSha256,
            List<String> dynamicVersionRanges
    ) {
        public ReproducibilityInfo {
            repositoryMode = repositoryMode == null ? RepositoryMode.SHARED_HOST.name() : repositoryMode;
            localRepositoryPath = localRepositoryPath == null ? "" : localRepositoryPath;
            mavenGoals = mavenGoals == null ? List.of() : List.copyOf(mavenGoals);
            hostSettingsSha256 = hostSettingsSha256 == null ? "" : hostSettingsSha256;
            hostToolchainsSha256 = hostToolchainsSha256 == null ? "" : hostToolchainsSha256;
            projectMavenConfigSha256 = projectMavenConfigSha256 == null ? "" : projectMavenConfigSha256;
            projectExtensionsSha256 = projectExtensionsSha256 == null ? "" : projectExtensionsSha256;
            dynamicVersionRanges = dynamicVersionRanges == null ? List.of() : List.copyOf(dynamicVersionRanges);
        }
    }

    public static ReproducibilityInfo inspect(Path preDir,
                                              Path breakingDir,
                                              List<String> mavenGoals,
                                              RepositoryMode mode,
                                              Path localRepoPath) {
        Path m2Dir = Path.of(System.getProperty("user.home", ""), ".m2");
        Path settings = m2Dir.resolve("settings.xml");
        Path toolchains = m2Dir.resolve("toolchains.xml");

        Path mavenConfigPre = preDir != null ? preDir.resolve(".mvn/maven.config") : null;
        Path mavenConfigBrk = breakingDir != null ? breakingDir.resolve(".mvn/maven.config") : null;
        Path effectiveMavenConfig = existsFile(mavenConfigBrk) ? mavenConfigBrk : mavenConfigPre;

        Path extPre = preDir != null ? preDir.resolve(".mvn/extensions.xml") : null;
        Path extBrk = breakingDir != null ? breakingDir.resolve(".mvn/extensions.xml") : null;
        Path effectiveExt = existsFile(extBrk) ? extBrk : extPre;

        Set<String> ranges = new LinkedHashSet<>();
        if (preDir != null) {
            ranges.addAll(findVersionRanges(preDir));
        }
        if (breakingDir != null) {
            ranges.addAll(findVersionRanges(breakingDir));
        }

        String repoLabel = mode == RepositoryMode.SESSION_ISOLATED
                ? "session-temp"
                : (localRepoPath != null ? localRepoPath.toAbsolutePath().normalize().toString() : "~/.m2/repository");

        return new ReproducibilityInfo(
                (mode == null ? RepositoryMode.SHARED_HOST : mode).name(),
                repoLabel,
                mavenGoals,
                existsFile(settings),
                sha256Hex(settings),
                existsFile(toolchains),
                sha256Hex(toolchains),
                existsFile(effectiveMavenConfig),
                sha256Hex(effectiveMavenConfig),
                existsFile(effectiveExt),
                sha256Hex(effectiveExt),
                new ArrayList<>(ranges)
        );
    }

    /**
     * Creates a fresh BumpTrace-owned temporary Maven local repository directory for one analysis session.
     */
    public static Path createSessionRepository() throws IOException {
        Path dir = Files.createTempDirectory("bumptrace-m2-session-");
        return dir.toAbsolutePath().normalize();
    }

    /**
     * Deletes a session repository ONLY if it matches the exact BumpTrace-owned path created by
     * {@link #createSessionRepository()}. User-specified {@code --local-repo} paths are never deleted.
     */
    public static void deleteSessionRepositoryIfOwned(Path candidate, Path ownedSessionRoot) {
        if (candidate == null || ownedSessionRoot == null) {
            return;
        }
        Path normCand = candidate.toAbsolutePath().normalize();
        Path normOwned = ownedSessionRoot.toAbsolutePath().normalize();
        if (!normCand.equals(normOwned)) {
            return;
        }
        String name = normOwned.getFileName() == null ? "" : normOwned.getFileName().toString();
        if (!name.startsWith("bumptrace-m2-session-")) {
            return;
        }
        CounterfactualInvestigator.deleteQuietly(normOwned);
    }

    /**
     * Scans a project's {@code pom.xml} and declared child modules for Maven dependency version ranges
     * such as {@code [1.0,2.0)}.
     */
    public static List<String> findVersionRanges(Path projectDir) {
        Set<String> found = new LinkedHashSet<>();
        Set<Path> visited = new LinkedHashSet<>();
        scanPomRanges(projectDir.toAbsolutePath().normalize(), projectDir.toAbsolutePath().normalize(), found, visited);
        return new ArrayList<>(found);
    }

    private static void scanPomRanges(Path rootDir, Path currentDir, Set<String> found, Set<Path> visited) {
        Path pom = currentDir.resolve("pom.xml").normalize();
        if (!pom.startsWith(rootDir) || !Files.isRegularFile(pom) || !visited.add(pom)) {
            return;
        }
        String rel = rootDir.relativize(pom).toString().replace('\\', '/');
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setNamespaceAware(false);
            DocumentBuilder b = f.newDocumentBuilder();
            Document doc;
            try (InputStream in = Files.newInputStream(pom)) {
                doc = b.parse(in);
            }
            Element project = doc.getDocumentElement();
            checkDepsForRanges(findDirectChild(project, "dependencies"), rel, found);
            Element dm = findDirectChild(project, "dependencyManagement");
            if (dm != null) {
                checkDepsForRanges(findDirectChild(dm, "dependencies"), rel, found);
            }
            Element modules = findDirectChild(project, "modules");
            if (modules != null) {
                for (Element mod : childElements(modules, "module")) {
                    String m = mod.getTextContent().trim();
                    if (!m.isBlank()) {
                        Path childDir = currentDir.resolve(m).normalize();
                        if (Files.isRegularFile(childDir) && childDir.getFileName().toString().equals("pom.xml")) {
                            childDir = childDir.getParent();
                        }
                        if (childDir != null) {
                            scanPomRanges(rootDir, childDir, found, visited);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Non-fatal metadata inspection; malformed POMs are surfaced by MavenTreeResolver
        }
    }

    private static void checkDepsForRanges(Element deps, String pomRel, Set<String> found) {
        if (deps == null) {
            return;
        }
        for (Element dep : childElements(deps, "dependency")) {
            String ver = directChildText(dep, "version");
            if (!ver.isBlank() && VERSION_RANGE.matcher(ver).matches()) {
                String g = directChildText(dep, "groupId");
                String a = directChildText(dep, "artifactId");
                found.add(pomRel + ": " + g + ":" + a + "=" + ver);
            }
        }
    }

    private static boolean existsFile(Path p) {
        return p != null && Files.isRegularFile(p);
    }

    public static String sha256Hex(Path file) {
        if (!existsFile(file)) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            return "UNREADABLE";
        }
    }

    private static Element findDirectChild(Element parent, String tag) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tag.equals(n.getNodeName())) {
                return (Element) n;
            }
        }
        return null;
    }

    private static String directChildText(Element parent, String tag) {
        Element el = findDirectChild(parent, tag);
        return el == null ? "" : el.getTextContent().trim();
    }

    private static List<Element> childElements(Element parent, String tag) {
        List<Element> out = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tag.equals(n.getNodeName())) {
                out.add((Element) n);
            }
        }
        return out;
    }
}
