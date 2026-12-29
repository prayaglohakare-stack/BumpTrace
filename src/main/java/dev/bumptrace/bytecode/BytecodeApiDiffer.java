package dev.bumptrace.bytecode;

import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.BytecodeDiffResult.ApiChange;
import dev.bumptrace.model.BytecodeDiffResult.ChangeType;
import dev.bumptrace.model.BytecodeDiffResult.RelocatedClass;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Inspects public/protected API surfaces of two JAR files using OW2 ASM
 * to identify removed classes, constructors, methods, and fields.
 *
 * When companion JARs from the post-update classpath are supplied (e.g., newly added transitive JARs),
 * classes missing from {@code postJar} are checked for package relocation/unshading before being
 * reported as genuine API removals. Unmatched removals are NEVER suppressed.
 */
public final class BytecodeApiDiffer {

    private static final int MAX_REPORTED_CHANGES = 250;
    private static final List<String> RELOCATION_MARKERS = List.of(
            "/internal/", "/shaded/", "/repackaged/", "/relocated/", "/shadow/", "/vendor/"
    );

    public record CompanionJar(String artifactGa, String version, Path jarPath) {}

    public BytecodeDiffResult diffJars(String artifactGa,
                                       String previousVersion,
                                       String newVersion,
                                       Path preJar,
                                       Path postJar) {
        return diffJars(artifactGa, previousVersion, newVersion, preJar, postJar, List.of());
    }

    public BytecodeDiffResult diffJars(String artifactGa,
                                       String previousVersion,
                                       String newVersion,
                                       Path preJar,
                                       Path postJar,
                                       List<CompanionJar> companionJars) {
        if (preJar == null || postJar == null) {
            return new BytecodeDiffResult(
                    artifactGa, previousVersion, newVersion,
                    "UNAVAILABLE",
                    "One or both JAR files could not be resolved for bytecode inspection.",
                    0, 0, 0, List.of(), 0, List.of()
            );
        }

        try {
            Map<String, ClassSurface> preApi = readPublicApi(preJar);
            Map<String, ClassSurface> postApi = readPublicApi(postJar);
            CompanionIndex companionIndex = buildCompanionIndex(companionJars);

            List<ApiChange> changes = new ArrayList<>();
            List<RelocatedClass> relocated = new ArrayList<>();

            for (Map.Entry<String, ClassSurface> entry : preApi.entrySet()) {
                String internalName = entry.getKey();
                ClassSurface preCls = entry.getValue();
                ClassSurface postCls = postApi.get(internalName);
                String dottedName = internalName.replace('/', '.');

                if (postCls == null) {
                    CompanionMatch match = companionIndex.findRelocation(internalName, preCls);
                    if (match != null) {
                        relocated.add(new RelocatedClass(
                                dottedName,
                                match.surface.name.replace('/', '.'),
                                match.artifactGa,
                                match.version,
                                match.exactMemberMatch
                        ));
                    } else {
                        changes.add(new ApiChange(
                                ChangeType.REMOVED_CLASS, dottedName, "", "", "class " + dottedName));
                    }
                    continue;
                }

                for (String methodKey : preCls.methods) {
                    if (!postCls.methods.contains(methodKey)) {
                        int sep = methodKey.indexOf('|');
                        String name = methodKey.substring(0, sep);
                        String desc = methodKey.substring(sep + 1);
                        boolean isCtor = "<init>".equals(name);
                        changes.add(new ApiChange(
                                isCtor ? ChangeType.REMOVED_CONSTRUCTOR : ChangeType.REMOVED_METHOD,
                                dottedName,
                                name,
                                desc,
                                formatMethodSignature(dottedName, name, desc)
                        ));
                    }
                }

                for (String fieldKey : preCls.fields) {
                    if (!postCls.fields.contains(fieldKey)) {
                        int sep = fieldKey.indexOf('|');
                        String name = fieldKey.substring(0, sep);
                        String desc = fieldKey.substring(sep + 1);
                        changes.add(new ApiChange(
                                ChangeType.REMOVED_FIELD,
                                dottedName,
                                name,
                                desc,
                                dottedName + "." + name + " : " + Type.getType(desc).getClassName()
                        ));
                    }
                }
            }

            changes.sort(Comparator
                    .comparing(ApiChange::type)
                    .thenComparing(ApiChange::ownerClass)
                    .thenComparing(ApiChange::signatureDisplay));
            relocated.sort(Comparator
                    .comparing(RelocatedClass::targetArtifactGa)
                    .thenComparing(RelocatedClass::originalClass));

            int totalFound = changes.size();
            int totalRelocated = relocated.size();
            StringBuilder note = new StringBuilder();
            if (totalFound > MAX_REPORTED_CHANGES) {
                note.append("Showing first ").append(MAX_REPORTED_CHANGES)
                        .append(" of ").append(totalFound).append(" unmatched removed public/protected API symbol(s).");
            } else {
                note.append("Inspected all public/protected non-synthetic classes, constructors, methods, and fields via OW2 ASM.");
            }
            if (totalRelocated > 0) {
                note.append(" Identified ").append(totalRelocated)
                        .append(" class(es) relocated/unshaded into post-update companion JAR(s) and reported separately.");
            }
            List<ApiChange> boundedChanges = totalFound > MAX_REPORTED_CHANGES
                    ? List.copyOf(changes.subList(0, MAX_REPORTED_CHANGES))
                    : List.copyOf(changes);
            List<RelocatedClass> boundedRelocated = totalRelocated > MAX_REPORTED_CHANGES
                    ? List.copyOf(relocated.subList(0, MAX_REPORTED_CHANGES))
                    : List.copyOf(relocated);

            return new BytecodeDiffResult(
                    artifactGa, previousVersion, newVersion,
                    "ANALYZED", note.toString(),
                    preApi.size(), postApi.size(),
                    totalFound, boundedChanges,
                    totalRelocated, boundedRelocated
            );
        } catch (IOException e) {
            return new BytecodeDiffResult(
                    artifactGa, previousVersion, newVersion,
                    "ERROR", "Failed to read JAR bytecode: " + e.getMessage(),
                    0, 0, 0, List.of(), 0, List.of()
            );
        }
    }

    private CompanionIndex buildCompanionIndex(List<CompanionJar> companionJars) throws IOException {
        CompanionIndex index = new CompanionIndex();
        if (companionJars == null || companionJars.isEmpty()) {
            return index;
        }
        for (CompanionJar cj : companionJars) {
            if (cj == null || cj.jarPath() == null) {
                continue;
            }
            Map<String, ClassSurface> api = readPublicApi(cj.jarPath());
            for (ClassSurface surface : api.values()) {
                index.add(cj.artifactGa(), cj.version(), surface);
            }
        }
        return index;
    }

    private Map<String, ClassSurface> readPublicApi(Path jarPath) throws IOException {
        Map<String, ClassSurface> surfaces = new LinkedHashMap<>();
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class")) {
                    continue;
                }
                // Skip module-info, package-info, and multi-release versioned duplicates under META-INF/versions
                if (name.equals("module-info.class") || name.endsWith("/module-info.class")
                        || name.endsWith("/package-info.class") || name.startsWith("META-INF/")) {
                    continue;
                }
                try (InputStream in = jar.getInputStream(entry)) {
                    ClassReader reader = new ClassReader(in);
                    ClassSurface surface = new ClassSurface();
                    boolean[] exported = {false};

                    reader.accept(new ClassVisitor(Opcodes.ASM9) {
                        @Override
                        public void visit(int version, int access, String clsName, String signature,
                                          String superName, String[] interfaces) {
                            if (isExported(access) && (access & Opcodes.ACC_SYNTHETIC) == 0) {
                                exported[0] = true;
                                surface.name = clsName;
                            }
                        }

                        @Override
                        public MethodVisitor visitMethod(int access, String methodName, String descriptor,
                                                         String signature, String[] exceptions) {
                            if (exported[0] && isExported(access)
                                    && (access & Opcodes.ACC_SYNTHETIC) == 0
                                    && (access & Opcodes.ACC_BRIDGE) == 0
                                    && !"<clinit>".equals(methodName)) {
                                surface.methods.add(methodName + "|" + descriptor);
                            }
                            return null;
                        }

                        @Override
                        public FieldVisitor visitField(int access, String fieldName, String descriptor,
                                                       String signature, Object value) {
                            if (exported[0] && isExported(access)
                                    && (access & Opcodes.ACC_SYNTHETIC) == 0) {
                                surface.fields.add(fieldName + "|" + descriptor);
                            }
                            return null;
                        }
                    }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

                    if (exported[0] && surface.name != null) {
                        surfaces.put(surface.name, surface);
                    }
                }
            }
        }
        return surfaces;
    }

    private static boolean isExported(int access) {
        return (access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0;
    }

    private static String formatMethodSignature(String dottedOwner, String methodName, String desc) {
        StringBuilder params = new StringBuilder();
        Type[] args = Type.getArgumentTypes(desc);
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                params.append(", ");
            }
            params.append(shortType(args[i]));
        }
        if ("<init>".equals(methodName)) {
            String simple = dottedOwner.substring(dottedOwner.lastIndexOf('.') + 1);
            return dottedOwner + "." + simple + "(" + params + ")";
        }
        return shortType(Type.getReturnType(desc)) + " " + dottedOwner + "." + methodName + "(" + params + ")";
    }

    private static String shortType(Type type) {
        String full = type.getClassName();
        return full.startsWith("java.lang.") ? full.substring("java.lang.".length()) : full;
    }

    private record CompanionEntry(String artifactGa, String version, ClassSurface surface) {}

    private record CompanionMatch(String artifactGa, String version, ClassSurface surface, boolean exactMemberMatch) {}

    private static final class CompanionIndex {
        private final Map<String, CompanionEntry> byFullName = new HashMap<>();
        // Maps trailing package+class suffixes (at least 2 segments, e.g., "bytebuddy/ByteBuddy") to companion entries.
        private final Map<String, List<CompanionEntry>> bySuffix = new HashMap<>();

        void add(String artifactGa, String version, ClassSurface surface) {
            CompanionEntry entry = new CompanionEntry(artifactGa, version, surface);
            byFullName.putIfAbsent(surface.name, entry);
            String[] parts = surface.name.split("/");
            // Require at least 2 segments (pkg/Class) to avoid spurious single-name collisions.
            for (int start = 0; start <= parts.length - 2; start++) {
                String suffix = joinFrom(parts, start);
                bySuffix.computeIfAbsent(suffix, k -> new ArrayList<>()).add(entry);
            }
        }

        CompanionMatch findRelocation(String missingInternalName, ClassSurface preCls) {
            // 1. Exact internal class name moved into a companion JAR (split/extracted module without shading).
            CompanionEntry exact = byFullName.get(missingInternalName);
            if (exact != null) {
                return new CompanionMatch(exact.artifactGa, exact.version, exact.surface,
                        membersMatch(preCls, exact.surface));
            }

            // 2. Relocated/unshaded class: check suffix after known relocation markers first, then longest suffix >= 2 segments.
            for (String marker : RELOCATION_MARKERS) {
                int idx = missingInternalName.indexOf(marker);
                if (idx >= 0) {
                    String candidateSuffix = missingInternalName.substring(idx + marker.length());
                    if (candidateSuffix.contains("/")) {
                        CompanionMatch m = bestMatchForSuffix(candidateSuffix, preCls);
                        if (m != null) {
                            return m;
                        }
                    }
                }
            }

            String[] parts = missingInternalName.split("/");
            // Require at least 2 segments (pkg/Class) to avoid matching unrelated classes by simple name.
            for (int start = 1; start <= parts.length - 2; start++) {
                String suffix = joinFrom(parts, start);
                CompanionMatch m = bestMatchForSuffix(suffix, preCls);
                if (m != null) {
                    return m;
                }
            }
            return null;
        }

        private CompanionMatch bestMatchForSuffix(String suffix, ClassSurface preCls) {
            List<CompanionEntry> entries = bySuffix.get(suffix);
            if (entries == null || entries.isEmpty()) {
                return null;
            }
            if (entries.size() == 1) {
                CompanionEntry e = entries.get(0);
                return new CompanionMatch(e.artifactGa, e.version, e.surface, membersMatch(preCls, e.surface));
            }
            // Ambiguous suffix: only match if exactly one candidate shares the exact member set.
            CompanionEntry uniqueExact = null;
            for (CompanionEntry e : entries) {
                if (membersMatch(preCls, e.surface)) {
                    if (uniqueExact != null) {
                        return null;
                    }
                    uniqueExact = e;
                }
            }
            return uniqueExact != null
                    ? new CompanionMatch(uniqueExact.artifactGa, uniqueExact.version, uniqueExact.surface, true)
                    : null;
        }

        private static boolean membersMatch(ClassSurface pre, ClassSurface post) {
            // Note: descriptors referencing shaded prefixes may differ after unshading, so compare member names when exact sets differ.
            if (pre.methods.equals(post.methods) && pre.fields.equals(post.fields)) {
                return true;
            }
            Set<String> preNames = memberNames(pre);
            Set<String> postNames = memberNames(post);
            return preNames.equals(postNames);
        }

        private static Set<String> memberNames(ClassSurface s) {
            Set<String> names = new LinkedHashSet<>();
            for (String m : s.methods) {
                names.add("M:" + m.substring(0, m.indexOf('|')));
            }
            for (String f : s.fields) {
                names.add("F:" + f.substring(0, f.indexOf('|')));
            }
            return names;
        }

        private static String joinFrom(String[] parts, int start) {
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < parts.length; i++) {
                if (i > start) {
                    sb.append('/');
                }
                sb.append(parts[i]);
            }
            return sb.toString();
        }
    }

    private static final class ClassSurface {
        String name;
        final Set<String> methods = new LinkedHashSet<>();
        final Set<String> fields = new LinkedHashSet<>();
    }
}
