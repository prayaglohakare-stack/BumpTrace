package dev.bumptrace.experiment;

import dev.bumptrace.model.DependencyDiff.DependencyChange;
import dev.bumptrace.model.PatchPlan;
import dev.bumptrace.model.PatchPlan.DeclarationSource;
import dev.bumptrace.model.PatchPlan.OwnershipConfidence;
import dev.bumptrace.model.PatchPlan.PatchTarget;
import dev.bumptrace.model.PatchPlan.SourceKind;
import dev.bumptrace.model.ReactorDependencySummary;
import dev.bumptrace.model.ReactorDependencySummary.ModuleDependencyDiff;
import dev.bumptrace.model.ReactorDependencySummary.ModuleStatus;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves the owning in-reactor POM declaration for a changed dependency without guessing.
 *
 * Unsupported or ambiguous Maven semantics (profiles, BOM imports, composite/built-in properties,
 * external parents) return UNSUPPORTED or AMBIGUOUS so counterfactual experiments remain INCONCLUSIVE.
 */
public final class DeclarationOwnershipResolver {

    private static final Pattern SIMPLE_PROPERTY = Pattern.compile("^\\$\\{([A-Za-z0-9._-]+)\\}$");

    /**
     * Ensures {@code targetPath} stays strictly inside {@code workspaceRoot}, blocking traversal
     * and symlink escapes before any temporary workspace mutation.
     */
    public static Path ensureContained(Path workspaceRoot, Path targetPath) throws IOException {
        Path rootNorm = workspaceRoot.toAbsolutePath().normalize();
        Path targetNorm = targetPath.toAbsolutePath().normalize();
        if (!targetNorm.startsWith(rootNorm)) {
            throw new IOException("Refusing to patch path outside experiment workspace: " + targetNorm);
        }
        if (Files.exists(rootNorm) && Files.exists(targetNorm)) {
            Path rootReal = rootNorm.toRealPath();
            Path targetReal = targetNorm.toRealPath();
            if (!targetReal.startsWith(rootReal)) {
                throw new IOException("Refusing to patch symlink escaping experiment workspace: " + targetReal);
            }
        }
        return targetNorm;
    }

    /**
     * Builds a safe {@link PatchPlan} for {@code candidate} across all affected modules in {@code reactorSummary}.
     */
    public PatchPlan plan(Path workspaceRoot,
                          DependencyChange candidate,
                          ReactorDependencySummary reactorSummary) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        String type = (candidate.type() == null || candidate.type().isBlank()) ? "jar" : candidate.type();
        String classifier = candidate.classifier() == null ? "" : candidate.classifier();

        List<ModuleDependencyDiff> affectedModules = new ArrayList<>();
        if (reactorSummary != null) {
            for (ModuleDependencyDiff m : reactorSummary.modules()) {
                if (m.status() != ModuleStatus.ANALYZED || m.diff() == null) {
                    continue;
                }
                boolean matches = m.diff().changed().stream()
                        .anyMatch(c -> c.identityKey().equals(candidate.identityKey()));
                if (matches) {
                    affectedModules.add(m);
                }
            }
        }

        if (affectedModules.isEmpty()) {
            return new PatchPlan(
                    candidate.gaKey(), candidate.previousVersion(), candidate.newVersion(),
                    OwnershipConfidence.AMBIGUOUS, List.of(), Set.of(), List.of(),
                    "No analyzed reactor module reported a change for " + candidate.gaKey() + "."
            );
        }

        Set<String> expectedModuleIds = new LinkedHashSet<>();
        Map<String, PatchTarget> targetsByKey = new LinkedHashMap<>();
        List<String> sharedUsers = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Set<SourceKind> resolvedKinds = new LinkedHashSet<>();
        Set<String> propertyOwnerPairs = new LinkedHashSet<>();

        for (ModuleDependencyDiff mod : affectedModules) {
            expectedModuleIds.add(mod.moduleId());
            String relDir = mod.relativeModulePath();
            Path modPom = ".".equals(relDir)
                    ? root.resolve("pom.xml")
                    : root.resolve(relDir).resolve("pom.xml");
            try {
                modPom = ensureContained(root, modPom);
            } catch (IOException e) {
                return new PatchPlan(
                        candidate.gaKey(), candidate.previousVersion(), candidate.newVersion(),
                        OwnershipConfidence.AMBIGUOUS, List.of(), expectedModuleIds, List.of(),
                        "Module POM path rejected by workspace containment check: " + e.getMessage()
                );
            }
            if (!Files.isRegularFile(modPom)) {
                return new PatchPlan(
                        candidate.gaKey(), candidate.previousVersion(), candidate.newVersion(),
                        OwnershipConfidence.AMBIGUOUS, List.of(), expectedModuleIds, List.of(),
                        "Module POM missing for " + mod.moduleId() + " (" + mod.relativeModulePath() + ")."
                );
            }

            List<LoadedPom> chain = loadInheritanceChain(root, modPom);
            DeclarationSource src = resolveSourceForModule(chain, mod.moduleId(), candidate, classifier, type);
            resolvedKinds.add(src.kind());

            if (src.kind() == SourceKind.PROFILE_CONTROLLED
                    || src.kind() == SourceKind.BOM_IMPORT
                    || src.kind() == SourceKind.AMBIGUOUS
                    || src.kind() == SourceKind.UNKNOWN) {
                return new PatchPlan(
                        candidate.gaKey(), candidate.previousVersion(), candidate.newVersion(),
                        src.kind() == SourceKind.AMBIGUOUS ? OwnershipConfidence.AMBIGUOUS : OwnershipConfidence.UNSUPPORTED,
                        List.of(), expectedModuleIds, List.of(),
                        "Unsupported or ambiguous declaration ownership in module " + mod.moduleId()
                                + " [" + src.kind() + "]: " + src.note()
                );
            }

            String targetPomRel = src.ownerPomRelativePath();
            boolean preferDirect = src.kind() == SourceKind.DIRECT_VERSION || src.kind() == SourceKind.PROPERTY_VERSION;
            String dedupKey = targetPomRel + "|" + candidate.identityKey() + "|" + src.propertyName();
            if (src.kind() == SourceKind.PROPERTY_VERSION) {
                String propKey = targetPomRel + "#" + src.propertyName();
                if (propertyOwnerPairs.add(propKey)) {
                    PropertyScanResult scan = findPropertyReferencesAcrossReactor(root, reactorSummary, src.propertyName());
                    if (!scan.errors().isEmpty()) {
                        return new PatchPlan(
                                candidate.gaKey(), candidate.previousVersion(), candidate.newVersion(),
                                OwnershipConfidence.AMBIGUOUS, List.of(), expectedModuleIds, scan.references(),
                                "Incomplete shared-property scan for ${" + src.propertyName() + "}: "
                                        + String.join("; ", scan.errors())
                        );
                    }
                    for (String r : scan.references()) {
                        if (!sharedUsers.contains(r)) {
                            sharedUsers.add(r);
                        }
                    }
                }
            }
            targetsByKey.putIfAbsent(dedupKey, new PatchTarget(
                    src.ownerModuleId(),
                    targetPomRel,
                    src.kind(),
                    candidate.groupId(),
                    candidate.artifactId(),
                    classifier,
                    type,
                    candidate.previousVersion(),
                    src.propertyName(),
                    preferDirect
            ));
            if (!src.note().isBlank()) {
                notes.add(mod.moduleId() + ": " + src.note());
            }
        }

        List<PatchTarget> targets = new ArrayList<>(targetsByKey.values());
        OwnershipConfidence confidence;
        if (targets.size() == 1 && expectedModuleIds.size() == 1) {
            confidence = OwnershipConfidence.UNIQUE;
        } else if (targets.size() == 1) {
            confidence = OwnershipConfidence.SHARED_INHERITED;
        } else if (resolvedKinds.stream().allMatch(k -> k == SourceKind.DIRECT_VERSION
                || k == SourceKind.PROPERTY_VERSION
                || k == SourceKind.DEPENDENCY_MANAGEMENT)) {
            confidence = OwnershipConfidence.MULTI_LOCAL;
        } else {
            return new PatchPlan(
                    candidate.gaKey(), candidate.previousVersion(), candidate.newVersion(),
                    OwnershipConfidence.AMBIGUOUS, List.of(), expectedModuleIds, sharedUsers,
                    "Mixed incompatible patch strategies detected across modules for " + candidate.gaKey() + ": " + resolvedKinds
            );
        }

        String rationale = "Resolved " + confidence + " ownership (" + targets.size() + " patch target(s)) covering "
                + expectedModuleIds.size() + " module(s)"
                + (notes.isEmpty() ? "." : ": " + String.join("; ", notes));

        return new PatchPlan(
                candidate.gaKey(), candidate.previousVersion(), candidate.newVersion(),
                confidence, targets, expectedModuleIds, sharedUsers, rationale
        );
    }

    private DeclarationSource resolveSourceForModule(List<LoadedPom> chain,
                                                     String moduleId,
                                                     DependencyChange candidate,
                                                     String classifier,
                                                     String type) {
        String ga = candidate.gaKey();

        // 1. Refuse profile-controlled declarations or properties anywhere in the inheritance chain.
        for (LoadedPom pom : chain) {
            Element profilesEl = findDirectChild(pom.root, "profiles");
            if (profilesEl != null) {
                for (Element profile : childElements(profilesEl, "profile")) {
                    if (containsMatchingDependency(findDirectChild(profile, "dependencies"), candidate.groupId(), candidate.artifactId(), classifier, type)
                            || containsMatchingDependency(dmDeps(profile), candidate.groupId(), candidate.artifactId(), classifier, type)) {
                        return new DeclarationSource(
                                SourceKind.PROFILE_CONTROLLED, moduleId, pom.relPath, "", "",
                                "Matching declaration for " + ga + " appears inside <profiles> in " + pom.relPath + "."
                        );
                    }
                }
            }
        }

        // 2. Check explicit <dependencies> walking child -> parent (nearest wins).
        for (LoadedPom pom : chain) {
            Element dep = findMatchingDependency(findDirectChild(pom.root, "dependencies"), candidate.groupId(), candidate.artifactId(), classifier, type);
            if (dep != null) {
                Element verEl = findDirectChild(dep, "version");
                if (verEl == null || verEl.getTextContent().trim().isEmpty()) {
                    break; // Managed version: resolve via <dependencyManagement> below.
                }
                return classifyVersionExpr(chain, pom, verEl.getTextContent().trim(), SourceKind.DIRECT_VERSION, moduleId, ga, candidate.newVersion());
            }
        }

        // 3. Check <dependencyManagement> walking child -> parent (nearest wins).
        for (LoadedPom pom : chain) {
            Element dm = dmDeps(pom.root);
            if (dm == null) {
                continue;
            }
            Element managedDep = findMatchingDependency(dm, candidate.groupId(), candidate.artifactId(), classifier, type);
            if (managedDep != null) {
                Element verEl = findDirectChild(managedDep, "version");
                if (verEl == null || verEl.getTextContent().trim().isEmpty()) {
                    return new DeclarationSource(
                            SourceKind.AMBIGUOUS, moduleId, pom.relPath, "", "",
                            "Managed entry for " + ga + " in " + pom.relPath + " has no version element."
                    );
                }
                return classifyVersionExpr(chain, pom, verEl.getTextContent().trim(), SourceKind.DEPENDENCY_MANAGEMENT, moduleId, ga, candidate.newVersion());
            }
        }

        // 4. If a BOM import exists anywhere in the chain and the dependency is not directly declared, do not guess.
        for (LoadedPom pom : chain) {
            Element dm = dmDeps(pom.root);
            if (dm != null) {
                for (Element dep : childElements(dm, "dependency")) {
                    String scope = directChildText(dep, "scope");
                    String depType = directChildText(dep, "type");
                    if ("import".equals(scope) && "pom".equals(depType)) {
                        return new DeclarationSource(
                                SourceKind.BOM_IMPORT, moduleId, pom.relPath, "", "",
                                ga + " is not explicitly versioned in-reactor and <scope>import</scope> BOM exists in " + pom.relPath + "."
                        );
                    }
                }
            }
        }

        // 5. Transitive unmanaged dependency: root dependencyManagement override is valid only if reactor-verified.
        if (!candidate.direct()) {
            LoadedPom rootPom = chain.get(chain.size() - 1);
            return new DeclarationSource(
                    SourceKind.TRANSITIVE_UNMANAGED, moduleId, rootPom.relPath, "", "",
                    "Transitive unmanaged dependency; proposing <dependencyManagement> override in " + rootPom.relPath + "."
            );
        }

        return new DeclarationSource(
                SourceKind.UNKNOWN, moduleId, chain.get(0).relPath, "", "",
                "Could not locate in-reactor declaration for " + ga + " (may come from an external parent POM)."
        );
    }

    private DeclarationSource classifyVersionExpr(List<LoadedPom> chain,
                                                  LoadedPom declaringPom,
                                                  String versionExpr,
                                                  SourceKind literalKind,
                                                  String moduleId,
                                                  String ga,
                                                  String expectedNewVersion) {
        if (!versionExpr.contains("${")) {
            if (expectedNewVersion != null && !expectedNewVersion.isBlank() && !expectedNewVersion.equals(versionExpr)) {
                return new DeclarationSource(
                        SourceKind.AMBIGUOUS, moduleId, declaringPom.relPath, "", versionExpr,
                        "Declaration version '" + versionExpr + "' in " + declaringPom.relPath
                                + " disagrees with resolved breaking version '" + expectedNewVersion + "'."
                );
            }
            return new DeclarationSource(
                    literalKind, moduleId, declaringPom.relPath, "", versionExpr,
                    literalKind + " in " + declaringPom.relPath + " (" + versionExpr + ")"
            );
        }
        Matcher m = SIMPLE_PROPERTY.matcher(versionExpr);
        if (!m.matches()) {
            return new DeclarationSource(
                    SourceKind.AMBIGUOUS, moduleId, declaringPom.relPath, "", versionExpr,
                    "Unsupported composite property expression '" + versionExpr + "' in " + declaringPom.relPath + "."
            );
        }
        String propName = m.group(1);
        if (isBuiltinProperty(propName)) {
            return new DeclarationSource(
                    SourceKind.AMBIGUOUS, moduleId, declaringPom.relPath, propName, versionExpr,
                    "Unsupported built-in property '" + versionExpr + "' in " + declaringPom.relPath + "."
            );
        }

        // Check if property is defined inside any <profile> in the chain.
        for (LoadedPom pom : chain) {
            Element profilesEl = findDirectChild(pom.root, "profiles");
            if (profilesEl != null) {
                for (Element profile : childElements(profilesEl, "profile")) {
                    Element props = findDirectChild(profile, "properties");
                    if (props != null && findDirectChild(props, propName) != null) {
                        return new DeclarationSource(
                                SourceKind.PROFILE_CONTROLLED, moduleId, pom.relPath, propName, versionExpr,
                                "Property ${" + propName + "} is declared inside <profiles> in " + pom.relPath + "."
                        );
                    }
                }
            }
        }

        // Nearest property definition wins (child override beats parent property).
        for (LoadedPom pom : chain) {
            Element props = findDirectChild(pom.root, "properties");
            if (props != null && findDirectChild(props, propName) != null) {
                String propVal = directChildText(props, propName);
                if (propVal.contains("${")) {
                    return new DeclarationSource(
                            SourceKind.AMBIGUOUS, moduleId, pom.relPath, propName, propVal,
                            "Chained property indirection ${" + propName + "} -> '" + propVal + "' in " + pom.relPath + "."
                    );
                }
                if (expectedNewVersion != null && !expectedNewVersion.isBlank() && !expectedNewVersion.equals(propVal)) {
                    return new DeclarationSource(
                            SourceKind.AMBIGUOUS, moduleId, pom.relPath, propName, propVal,
                            "Property ${" + propName + "}='" + propVal + "' in " + pom.relPath
                                    + " disagrees with resolved breaking version '" + expectedNewVersion + "'."
                    );
                }
                return new DeclarationSource(
                        SourceKind.PROPERTY_VERSION, moduleId, pom.relPath, propName, versionExpr,
                        "PROPERTY_VERSION ${" + propName + "} in " + pom.relPath
                );
            }
        }

        return new DeclarationSource(
                SourceKind.UNKNOWN, moduleId, declaringPom.relPath, propName, versionExpr,
                "Property ${" + propName + "} referenced in " + declaringPom.relPath + " is not defined in-reactor."
        );
    }

    private record PropertyScanResult(List<String> references, List<String> errors) {}

    private PropertyScanResult findPropertyReferencesAcrossReactor(Path root,
                                                                   ReactorDependencySummary summary,
                                                                   String propName) {
        String token = "${" + propName + "}";
        Set<String> refs = new LinkedHashSet<>();
        List<String> errors = new ArrayList<>();
        if (summary == null) {
            return new PropertyScanResult(List.of(), List.of());
        }
        for (ModuleDependencyDiff m : summary.modules()) {
            Path pomPath = ".".equals(m.relativeModulePath())
                    ? root.resolve("pom.xml")
                    : root.resolve(m.relativeModulePath()).resolve("pom.xml");
            if (!Files.isRegularFile(pomPath)) {
                errors.add("Unreadable/missing module POM " + m.relativeModulePath() + "/pom.xml");
                continue;
            }
            try {
                Path safe = ensureContained(root, pomPath);
                Element project = parseXml(safe).getDocumentElement();
                collectPropertyRefs(findDirectChild(project, "dependencies"), token, refs);
                collectPropertyRefs(dmDeps(project), token, refs);
                Element build = findDirectChild(project, "build");
                if (build != null) {
                    collectPluginPropertyRefs(findDirectChild(build, "plugins"), token, refs);
                    Element pm = findDirectChild(build, "pluginManagement");
                    if (pm != null) {
                        collectPluginPropertyRefs(findDirectChild(pm, "plugins"), token, refs);
                    }
                }
            } catch (Exception e) {
                errors.add("Failed to scan " + m.relativeModulePath() + "/pom.xml: " + e.getMessage());
            }
        }
        return new PropertyScanResult(new ArrayList<>(refs), errors);
    }

    private static void collectPluginPropertyRefs(Element plugins, String token, Set<String> refs) {
        if (plugins == null) {
            return;
        }
        for (Element plugin : childElements(plugins, "plugin")) {
            String pg = directChildText(plugin, "groupId");
            String pa = directChildText(plugin, "artifactId");
            String pluginId = (pg.isBlank() ? "plugin" : pg) + ":" + (pa.isBlank() ? "unknown" : pa);
            String ver = directChildText(plugin, "version");
            if (token.equals(ver)) {
                refs.add("plugin:" + pluginId);
            }
            collectPropertyRefs(findDirectChild(plugin, "dependencies"), token, refs, "plugin-dep:" + pluginId + "->");
            Element cfg = findDirectChild(plugin, "configuration");
            if (cfg != null && cfg.getTextContent() != null && cfg.getTextContent().contains(token)) {
                refs.add("plugin-config:" + pluginId);
            }
        }
    }

    private static void collectPropertyRefs(Element deps, String token, Set<String> refs) {
        collectPropertyRefs(deps, token, refs, "");
    }

    private static void collectPropertyRefs(Element deps, String token, Set<String> refs, String prefix) {
        if (deps == null) {
            return;
        }
        for (Element dep : childElements(deps, "dependency")) {
            String ver = directChildText(dep, "version");
            if (token.equals(ver)) {
                String g = directChildText(dep, "groupId");
                String a = directChildText(dep, "artifactId");
                if (!g.isBlank() && !a.isBlank()) {
                    refs.add(prefix + g + ":" + a);
                }
            }
        }
    }

    private List<LoadedPom> loadInheritanceChain(Path root, Path startPom) {
        List<LoadedPom> chain = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        Path current = startPom;
        while (current != null && seen.add(current)) {
            try {
                Path safe = ensureContained(root, current);
                if (!Files.isRegularFile(safe)) {
                    break;
                }
                Document doc = parseXml(safe);
                Element project = doc.getDocumentElement();
                String relPath = root.relativize(safe).toString().replace('\\', '/');
                chain.add(new LoadedPom(safe, relPath, project));

                Element parent = findDirectChild(project, "parent");
                if (parent == null) {
                    break;
                }
                String relParent = directChildText(parent, "relativePath");
                if (relParent.isEmpty() && findDirectChild(parent, "relativePath") != null) {
                    break; // Explicit empty <relativePath/> means external repository parent
                }
                String nextRel = relParent.isEmpty() ? "../pom.xml" : relParent;
                Path next = safe.getParent().resolve(nextRel).normalize();
                if (Files.isDirectory(next)) {
                    next = next.resolve("pom.xml");
                }
                if (!next.startsWith(root)) {
                    break; // External parent outside workspace
                }
                current = next;
            } catch (Exception e) {
                break;
            }
        }
        return chain;
    }

    private record LoadedPom(Path path, String relPath, Element root) {}

    private static Document parseXml(Path pomPath) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setNamespaceAware(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        try (InputStream in = Files.newInputStream(pomPath)) {
            return builder.parse(in);
        }
    }

    private static boolean isBuiltinProperty(String propName) {
        return propName.startsWith("project.")
                || propName.startsWith("pom.")
                || propName.startsWith("settings.")
                || propName.startsWith("env.")
                || propName.equals("basedir");
    }

    private static Element dmDeps(Element project) {
        Element dm = findDirectChild(project, "dependencyManagement");
        return dm == null ? null : findDirectChild(dm, "dependencies");
    }

    private static boolean containsMatchingDependency(Element deps, String g, String a, String cls, String type) {
        return findMatchingDependency(deps, g, a, cls, type) != null;
    }

    private static Element findMatchingDependency(Element deps, String g, String a, String cls, String type) {
        if (deps == null) {
            return null;
        }
        String reqCls = cls == null ? "" : cls.trim();
        String reqType = (type == null || type.isBlank()) ? "jar" : type.trim();
        for (Element dep : childElements(deps, "dependency")) {
            if (!g.equals(directChildText(dep, "groupId")) || !a.equals(directChildText(dep, "artifactId"))) {
                continue;
            }
            String depCls = directChildText(dep, "classifier");
            String depType = directChildText(dep, "type");
            if (depType.isBlank()) {
                depType = "jar";
            }
            if (reqCls.equals(depCls) && reqType.equals(depType)) {
                return dep;
            }
        }
        return null;
    }

    private static Element findDirectChild(Element parent, String tagName) {
        if (parent == null) {
            return null;
        }
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tagName.equals(n.getNodeName())) {
                return (Element) n;
            }
        }
        return null;
    }

    private static String directChildText(Element parent, String tagName) {
        Element el = findDirectChild(parent, tagName);
        return el == null ? "" : el.getTextContent().trim();
    }

    private static List<Element> childElements(Element parent, String tagName) {
        List<Element> list = new ArrayList<>();
        if (parent == null) {
            return list;
        }
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tagName.equals(n.getNodeName())) {
                list.add((Element) n);
            }
        }
        return list;
    }
}
