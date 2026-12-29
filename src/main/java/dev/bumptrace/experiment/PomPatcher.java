package dev.bumptrace.experiment;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * DOM-safe Maven `pom.xml` patcher for controlled counterfactual reversion experiments.
 * Only modifies temporary copies of a project workspace — never mutates the user's source tree.
 */
public final class PomPatcher {

    private static final java.util.regex.Pattern SIMPLE_PROPERTY = java.util.regex.Pattern.compile("^\\$\\{([A-Za-z0-9._-]+)\\}$");

    public enum PatchMode {
        DIRECT_VERSION_PIN,
        PROPERTY_VERSION_PIN,
        DEPENDENCY_MANAGEMENT_OVERRIDE,
        EXCLUSION_ADDED
    }

    public record PatchResult(PatchMode mode, String description) {}

    /**
     * Pins an existing {@code <properties>/<propertyName>} element in {@code pomPath} to {@code targetVersion}.
     * Used when {@link DeclarationOwnershipResolver} proves the effective version comes from a specific
     * in-reactor property declaration.
     */
    public PatchResult pinPropertyValue(Path pomPath,
                                        String propertyName,
                                        String targetVersion) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setNamespaceAware(false);

            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc;
            try (InputStream in = Files.newInputStream(pomPath)) {
                doc = builder.parse(in);
            }
            Element project = doc.getDocumentElement();
            Element props = findDirectChild(project, "properties");
            Element propEl = props == null ? null : findDirectChild(props, propertyName);
            if (propEl == null) {
                throw new IOException("Property <" + propertyName + "> not found in " + pomPath);
            }
            propEl.setTextContent(targetVersion);
            writeDocument(doc, pomPath);
            return new PatchResult(
                    PatchMode.PROPERTY_VERSION_PIN,
                    "Updated <properties><" + propertyName + "> -> " + targetVersion
            );
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse or transform pom.xml: " + e.getMessage(), e);
        }
    }

    /**
     * Pins a dependency coordinate (`groupId:artifactId`) to `targetVersion`.
     */
    public PatchResult pinDependencyVersion(Path pomPath,
                                            String groupId,
                                            String artifactId,
                                            String targetVersion,
                                            boolean preferDirect) throws IOException {
        return pinDependencyVersion(pomPath, groupId, artifactId, "", "jar", targetVersion, preferDirect);
    }

    /**
     * Pins a dependency coordinate (`groupId:artifactId[:classifier][:type]`) to `targetVersion`.
     * Updates `<dependencies>/<dependency>/<version>` directly for literal versions, updates/overrides
     * `<properties>` for simple `${prop}` version expressions, or inserts/updates
     * `<dependencyManagement>` for transitive or managed dependencies.
     */
    public PatchResult pinDependencyVersion(Path pomPath,
                                            String groupId,
                                            String artifactId,
                                            String classifier,
                                            String type,
                                            String targetVersion,
                                            boolean preferDirect) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setNamespaceAware(false);

            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc;
            try (InputStream in = Files.newInputStream(pomPath)) {
                doc = builder.parse(in);
            }
            Element project = doc.getDocumentElement();

            if (preferDirect) {
                PatchResult directResult = updateDirectOrPropertyDependency(
                        doc, project, groupId, artifactId, classifier, type, targetVersion);
                if (directResult != null) {
                    writeDocument(doc, pomPath);
                    return directResult;
                }
            }

            if (upsertDependencyManagement(doc, project, groupId, artifactId, classifier, type, targetVersion)) {
                writeDocument(doc, pomPath);
                return new PatchResult(
                        PatchMode.DEPENDENCY_MANAGEMENT_OVERRIDE,
                        "Injected/updated <dependencyManagement> override " + formatCoord(groupId, artifactId, classifier, type) + " -> " + targetVersion
                );
            }

            throw new IOException("Could not patch pom.xml for " + groupId + ":" + artifactId);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse or transform pom.xml: " + e.getMessage(), e);
        }
    }

    /**
     * Adds an `<exclusion>` for an added transitive dependency (`excludedGroupId:excludedArtifactId`)
     * under the direct `<dependency>` (`directGroupId:directArtifactId`) that introduces it.
     */
    public PatchResult addExclusion(Path pomPath,
                                    String directGroupId,
                                    String directArtifactId,
                                    String excludedGroupId,
                                    String excludedArtifactId) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setNamespaceAware(false);

            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc;
            try (InputStream in = Files.newInputStream(pomPath)) {
                doc = builder.parse(in);
            }
            Element project = doc.getDocumentElement();
            Element deps = findDirectChild(project, "dependencies");
            if (deps == null) {
                throw new IOException("No <dependencies> section found in pom.xml to exclude "
                        + excludedGroupId + ":" + excludedArtifactId + " from "
                        + directGroupId + ":" + directArtifactId);
            }

            Element targetDep = null;
            for (Element dep : childElements(deps, "dependency")) {
                if (matchesCoord(dep, directGroupId, directArtifactId)) {
                    targetDep = dep;
                    break;
                }
            }
            if (targetDep == null) {
                throw new IOException("Direct dependency " + directGroupId + ":" + directArtifactId
                        + " not declared in <dependencies> of pom.xml; cannot insert <exclusion> for "
                        + excludedGroupId + ":" + excludedArtifactId);
            }

            Element exclusions = findDirectChild(targetDep, "exclusions");
            if (exclusions == null) {
                exclusions = doc.createElement("exclusions");
                targetDep.appendChild(exclusions);
            }
            for (Element ex : childElements(exclusions, "exclusion")) {
                if (matchesCoord(ex, excludedGroupId, excludedArtifactId)) {
                    return new PatchResult(
                            PatchMode.EXCLUSION_ADDED,
                            "<exclusion> " + excludedGroupId + ":" + excludedArtifactId
                                    + " already present under direct <dependency> "
                                    + directGroupId + ":" + directArtifactId
                    );
                }
            }

            Element ex = doc.createElement("exclusion");
            appendTextElement(doc, ex, "groupId", excludedGroupId);
            appendTextElement(doc, ex, "artifactId", excludedArtifactId);
            exclusions.appendChild(ex);

            writeDocument(doc, pomPath);
            return new PatchResult(
                    PatchMode.EXCLUSION_ADDED,
                    "Added <exclusion> " + excludedGroupId + ":" + excludedArtifactId
                            + " under direct <dependency> " + directGroupId + ":" + directArtifactId
            );
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse or transform pom.xml: " + e.getMessage(), e);
        }
    }

    private PatchResult updateDirectOrPropertyDependency(Document doc,
                                                         Element project,
                                                         String groupId,
                                                         String artifactId,
                                                         String classifier,
                                                         String type,
                                                         String targetVersion) throws IOException {
        Element deps = findDirectChild(project, "dependencies");
        if (deps == null) {
            return null;
        }
        for (Element dep : childElements(deps, "dependency")) {
            if (!matchesCoord(dep, groupId, artifactId, classifier, type)) {
                continue;
            }
            Element versionEl = findDirectChild(dep, "version");
            if (versionEl == null) {
                return null; // Managed version: fall through to dependencyManagement override
            }
            String current = versionEl.getTextContent().trim();
            if (!current.contains("${")) {
                versionEl.setTextContent(targetVersion);
                return new PatchResult(
                        PatchMode.DIRECT_VERSION_PIN,
                        "Pinned direct <dependency> " + formatCoord(groupId, artifactId, classifier, type) + " -> " + targetVersion
                );
            }

            var matcher = SIMPLE_PROPERTY.matcher(current);
            if (!matcher.matches()) {
                throw new IOException("Unsupported composite version expression '" + current
                        + "' for " + formatCoord(groupId, artifactId, classifier, type)
                        + "; cannot safely patch.");
            }
            String propName = matcher.group(1);
            if (isBuiltinProperty(propName)) {
                throw new IOException("Unsupported Maven built-in property expression '" + current
                        + "' for " + formatCoord(groupId, artifactId, classifier, type)
                        + "; cannot safely patch.");
            }

            // Detect sibling dependencies sharing this property so the report discloses it honestly.
            java.util.List<String> sharedBy = new java.util.ArrayList<>();
            for (Element other : childElements(deps, "dependency")) {
                Element ov = findDirectChild(other, "version");
                if (ov != null && current.equals(ov.getTextContent().trim())) {
                    Element og = findDirectChild(other, "groupId");
                    Element oa = findDirectChild(other, "artifactId");
                    if (og != null && oa != null) {
                        sharedBy.add(og.getTextContent().trim() + ":" + oa.getTextContent().trim());
                    }
                }
            }

            Element props = findDirectChild(project, "properties");
            boolean existed;
            if (props == null) {
                props = doc.createElement("properties");
                project.insertBefore(props, deps);
            }
            Element propEl = findDirectChild(props, propName);
            if (propEl != null) {
                propEl.setTextContent(targetVersion);
                existed = true;
            } else {
                appendTextElement(doc, props, propName, targetVersion);
                existed = false;
            }
            String note = (existed ? "Updated <properties><" + propName + ">" : "Added <properties><" + propName + "> override for inherited property")
                    + " -> " + targetVersion
                    + (sharedBy.size() > 1 ? " (shared by: " + String.join(", ", sharedBy) + ")" : "");
            return new PatchResult(PatchMode.PROPERTY_VERSION_PIN, note);
        }
        return null;
    }

    private static boolean isBuiltinProperty(String propName) {
        return propName.startsWith("project.")
                || propName.startsWith("pom.")
                || propName.startsWith("settings.")
                || propName.startsWith("env.")
                || propName.equals("basedir");
    }

    private static String formatCoord(String groupId, String artifactId, String classifier, String type) {
        StringBuilder sb = new StringBuilder(groupId).append(':').append(artifactId);
        if (classifier != null && !classifier.isBlank()) {
            sb.append(':').append(classifier);
        }
        if (type != null && !type.isBlank() && !"jar".equals(type)) {
            sb.append(" [").append(type).append(']');
        }
        return sb.toString();
    }

    private boolean upsertDependencyManagement(Document doc, Element project,
                                               String groupId, String artifactId,
                                               String classifier, String type,
                                               String targetVersion) {
        Element dm = findDirectChild(project, "dependencyManagement");
        if (dm == null) {
            dm = doc.createElement("dependencyManagement");
            Element deps = findDirectChild(project, "dependencies");
            if (deps != null) {
                project.insertBefore(dm, deps);
            } else {
                project.appendChild(dm);
            }
        }
        Element dmDeps = findDirectChild(dm, "dependencies");
        if (dmDeps == null) {
            dmDeps = doc.createElement("dependencies");
            dm.appendChild(dmDeps);
        }
        for (Element dep : childElements(dmDeps, "dependency")) {
            if (matchesCoord(dep, groupId, artifactId, classifier, type)) {
                Element versionEl = findDirectChild(dep, "version");
                if (versionEl == null) {
                    versionEl = doc.createElement("version");
                    dep.appendChild(versionEl);
                }
                versionEl.setTextContent(targetVersion);
                return true;
            }
        }

        Element dep = doc.createElement("dependency");
        appendTextElement(doc, dep, "groupId", groupId);
        appendTextElement(doc, dep, "artifactId", artifactId);
        if (classifier != null && !classifier.isBlank()) {
            appendTextElement(doc, dep, "classifier", classifier);
        }
        if (type != null && !type.isBlank() && !"jar".equals(type)) {
            appendTextElement(doc, dep, "type", type);
        }
        appendTextElement(doc, dep, "version", targetVersion);
        // Prepend so our counterfactual pin wins cleanly even if another entry exists later.
        Node first = dmDeps.getFirstChild();
        if (first != null) {
            dmDeps.insertBefore(dep, first);
        } else {
            dmDeps.appendChild(dep);
        }
        return true;
    }

    private static boolean matchesCoord(Element dep, String groupId, String artifactId) {
        return matchesCoord(dep, groupId, artifactId, "", "jar");
    }

    private static boolean matchesCoord(Element dep, String groupId, String artifactId, String classifier, String type) {
        Element g = findDirectChild(dep, "groupId");
        Element a = findDirectChild(dep, "artifactId");
        if (g == null || a == null
                || !groupId.equals(g.getTextContent().trim())
                || !artifactId.equals(a.getTextContent().trim())) {
            return false;
        }
        String reqCls = (classifier == null) ? "" : classifier.trim();
        Element clsEl = findDirectChild(dep, "classifier");
        String depCls = clsEl == null ? "" : clsEl.getTextContent().trim();
        if (!reqCls.equals(depCls)) {
            return false;
        }
        String reqType = (type == null || type.isBlank()) ? "jar" : type.trim();
        Element typeEl = findDirectChild(dep, "type");
        String depType = (typeEl == null || typeEl.getTextContent().isBlank()) ? "jar" : typeEl.getTextContent().trim();
        return reqType.equals(depType);
    }

    private static Element findDirectChild(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tagName.equals(n.getNodeName())) {
                return (Element) n;
            }
        }
        return null;
    }

    private static java.util.List<Element> childElements(Element parent, String tagName) {
        java.util.List<Element> list = new java.util.ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tagName.equals(n.getNodeName())) {
                list.add((Element) n);
            }
        }
        return list;
    }

    private static void appendTextElement(Document doc, Element parent, String tag, String value) {
        Element el = doc.createElement(tag);
        el.setTextContent(value);
        parent.appendChild(el);
    }

    private static void writeDocument(Document doc, Path path) throws Exception {
        TransformerFactory tf = TransformerFactory.newInstance();
        tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        Transformer transformer = tf.newTransformer();
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        try (OutputStream out = Files.newOutputStream(path)) {
            transformer.transform(new DOMSource(doc), new StreamResult(out));
        }
    }
}
