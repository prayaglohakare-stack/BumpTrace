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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Inspects public/protected API surfaces of two JAR files using OW2 ASM.
 *
 * Distinguishes:
 *   1. Unmatched removed signatures (retained conservatively; not definitively proven breaking
 *      when superclasses live outside the JAR or descriptor/visibility changes may still be source-compatible).
 *   2. Classes matched as relocated/unshaded in post-update companion JARs.
 *   3. Methods moved from a subclass to a superclass inside {@code postJar}.
 *   4. Methods whose previous descriptor is still satisfied by a JVM bridge method (covariant return override).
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
                    0, 0, 0, List.of(), 0, List.of(), 0, 0
            );
        }

        try {
            Map<String, ClassSurface> preApi = readPublicApi(preJar);
            Map<String, ClassSurface> postApi = readPublicApi(postJar);
            CompanionIndex companionIndex = buildCompanionIndex(companionJars);

            List<ApiChange> changes = new ArrayList<>();
            List<RelocatedClass> relocated = new ArrayList<>();
            int movedToSuperclass = 0;
            int bridgeMatched = 0;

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

                // Class-level structural & modifier compatibility checks
                if (preCls.superName != null && postCls.superName != null
                        && !preCls.superName.equals(postCls.superName)) {
                    changes.add(new ApiChange(
                            ChangeType.SUPERCLASS_CHANGED,
                            dottedName,
                            "",
                            "",
                            "class " + dottedName + " superclass "
                                    + preCls.superName.replace('/', '.') + " -> "
                                    + postCls.superName.replace('/', '.')
                    ));
                }
                if (!preCls.interfaces.equals(postCls.interfaces)) {
                    Set<String> removedIfaces = new LinkedHashSet<>(preCls.interfaces);
                    removedIfaces.removeAll(postCls.interfaces);
                    if (!removedIfaces.isEmpty()) {
                        changes.add(new ApiChange(
                                ChangeType.INTERFACES_CHANGED,
                                dottedName,
                                "",
                                "",
                                "class " + dottedName + " removed interface(s): "
                                        + String.join(", ", removedIfaces.stream().map(s -> s.replace('/', '.')).toList())
                        ));
                    }
                }
                String clsModChange = describeIncompatibleModifierChange(preCls.access, postCls.access, true);
                if (clsModChange != null) {
                    changes.add(new ApiChange(
                            ChangeType.MODIFIER_CHANGED,
                            dottedName,
                            "",
                            "",
                            "class " + dottedName + " [" + clsModChange + "]"
                    ));
                }

                for (String methodKey : preCls.methods) {
                    if (postCls.methods.contains(methodKey)) {
                        Integer preAcc = preCls.methodAccess.get(methodKey);
                        Integer postAcc = postCls.methodAccess.get(methodKey);
                        if (preAcc != null && postAcc != null) {
                            String modChange = describeIncompatibleModifierChange(preAcc, postAcc, false);
                            if (modChange != null) {
                                int sep = methodKey.indexOf('|');
                                String name = methodKey.substring(0, sep);
                                String desc = methodKey.substring(sep + 1);
                                changes.add(new ApiChange(
                                        ChangeType.MODIFIER_CHANGED,
                                        dottedName,
                                        name,
                                        desc,
                                        formatMethodSignature(dottedName, name, desc) + " [" + modChange + "]"
                                ));
                            }
                        }
                        continue;
                    }
                    // Covariant return override: javac preserves JVM binary compatibility via a bridge method.
                    if (postCls.bridgeMethods.contains(methodKey)) {
                        bridgeMatched++;
                        continue;
                    }
                    // Constructors are never inherited; non-constructor methods may move to a superclass in postJar.
                    boolean isCtor = methodKey.startsWith("<init>|");
                    if (!isCtor && isPresentInSuperclass(postApi, postCls, methodKey)) {
                        movedToSuperclass++;
                        continue;
                    }
                    int sep = methodKey.indexOf('|');
                    String name = methodKey.substring(0, sep);
                    String desc = methodKey.substring(sep + 1);
                    changes.add(new ApiChange(
                            isCtor ? ChangeType.REMOVED_CONSTRUCTOR : ChangeType.REMOVED_METHOD,
                            dottedName,
                            name,
                            desc,
                            formatMethodSignature(dottedName, name, desc)
                    ));
                }

                // New abstract methods on interfaces break existing implementors (binary/source incompatible).
                if ((preCls.access & Opcodes.ACC_INTERFACE) != 0 && (postCls.access & Opcodes.ACC_INTERFACE) != 0) {
                    for (String methodKey : postCls.methods) {
                        if (!preCls.methods.contains(methodKey)) {
                            Integer postAcc = postCls.methodAccess.get(methodKey);
                            if (postAcc != null && (postAcc & Opcodes.ACC_ABSTRACT) != 0) {
                                int sep = methodKey.indexOf('|');
                                String name = methodKey.substring(0, sep);
                                String desc = methodKey.substring(sep + 1);
                                changes.add(new ApiChange(
                                        ChangeType.NEW_ABSTRACT_METHOD,
                                        dottedName,
                                        name,
                                        desc,
                                        formatMethodSignature(dottedName, name, desc) + " [added abstract method]"
                                ));
                            }
                        }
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
                    } else {
                        Integer preAcc = preCls.fieldAccess.get(fieldKey);
                        Integer postAcc = postCls.fieldAccess.get(fieldKey);
                        if (preAcc != null && postAcc != null) {
                            String modChange = describeIncompatibleModifierChange(preAcc, postAcc, false);
                            if (modChange != null) {
                                int sep = fieldKey.indexOf('|');
                                String name = fieldKey.substring(0, sep);
                                String desc = fieldKey.substring(sep + 1);
                                changes.add(new ApiChange(
                                        ChangeType.MODIFIER_CHANGED,
                                        dottedName,
                                        name,
                                        desc,
                                        dottedName + "." + name + " : " + Type.getType(desc).getClassName() + " [" + modChange + "]"
                                ));
                            }
                        }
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
                        .append(" of ").append(totalFound).append(" unmatched signature(s).");
            } else {
                note.append("Unmatched signatures reflect bytecode descriptors/visibility not matched in post JAR.");
            }
            if (totalRelocated > 0) {
                note.append(" ").append(totalRelocated)
                        .append(" class(es) matched as relocated/unshaded in companion JAR(s).");
            }
            if (movedToSuperclass > 0) {
                note.append(" ").append(movedToSuperclass)
                        .append(" method(s) matched in a superclass inside post JAR.");
            }
            if (bridgeMatched > 0) {
                note.append(" ").append(bridgeMatched)
                        .append(" method(s) matched via JVM bridge method (covariant override).");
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
                    totalRelocated, boundedRelocated,
                    movedToSuperclass, bridgeMatched
            );
        } catch (IOException e) {
            return new BytecodeDiffResult(
                    artifactGa, previousVersion, newVersion,
                    "ERROR", "Failed to read JAR bytecode: " + e.getMessage(),
                    0, 0, 0, List.of(), 0, List.of(), 0, 0
            );
        }
    }

    /**
     * Walks the declared superclass chain strictly within {@code postApi} (cycle-safe)
     * to check whether a non-static/public/protected method moved to a parent class inside the same JAR.
     * Note: external superclasses and interfaces outside the JAR are not resolved.
     */
    private static boolean isPresentInSuperclass(Map<String, ClassSurface> postApi,
                                                 ClassSurface startClass,
                                                 String methodKey) {
        Set<String> visited = new HashSet<>();
        visited.add(startClass.name);
        String nextSuper = startClass.superName;
        while (nextSuper != null && !"java/lang/Object".equals(nextSuper) && visited.add(nextSuper)) {
            ClassSurface sup = postApi.get(nextSuper);
            if (sup == null) {
                return false;
            }
            if (sup.methods.contains(methodKey) || sup.bridgeMethods.contains(methodKey)) {
                return true;
            }
            nextSuper = sup.superName;
        }
        return false;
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
                                surface.superName = superName;
                                surface.access = access;
                                if (interfaces != null) {
                                    for (String iface : interfaces) {
                                        surface.interfaces.add(iface);
                                    }
                                }
                            }
                        }

                        @Override
                        public MethodVisitor visitMethod(int access, String methodName, String descriptor,
                                                         String signature, String[] exceptions) {
                            if (!exported[0] || !isExported(access) || "<clinit>".equals(methodName)) {
                                return null;
                            }
                            if ((access & Opcodes.ACC_BRIDGE) != 0) {
                                surface.bridgeMethods.add(methodName + "|" + descriptor);
                                return null;
                            }
                            if ((access & Opcodes.ACC_SYNTHETIC) == 0) {
                                String key = methodName + "|" + descriptor;
                                surface.methods.add(key);
                                surface.methodAccess.put(key, access);
                            }
                            return null;
                        }

                        @Override
                        public FieldVisitor visitField(int access, String fieldName, String descriptor,
                                                       String signature, Object value) {
                            if (exported[0] && isExported(access)
                                    && (access & Opcodes.ACC_SYNTHETIC) == 0) {
                                String key = fieldName + "|" + descriptor;
                                surface.fields.add(key);
                                surface.fieldAccess.put(key, access);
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

    private static String describeIncompatibleModifierChange(int preAccess, int postAccess, boolean isClass) {
        List<String> diffs = new ArrayList<>();
        if ((preAccess & Opcodes.ACC_PUBLIC) != 0 && (postAccess & Opcodes.ACC_PROTECTED) != 0) {
            diffs.add("visibility: public -> protected");
        }
        if ((preAccess & Opcodes.ACC_STATIC) != (postAccess & Opcodes.ACC_STATIC)) {
            diffs.add((preAccess & Opcodes.ACC_STATIC) != 0 ? "static -> instance" : "instance -> static");
        }
        if ((preAccess & Opcodes.ACC_FINAL) == 0 && (postAccess & Opcodes.ACC_FINAL) != 0) {
            diffs.add("non-final -> final");
        }
        if (!isClass && (preAccess & Opcodes.ACC_ABSTRACT) != (postAccess & Opcodes.ACC_ABSTRACT)) {
            diffs.add((preAccess & Opcodes.ACC_ABSTRACT) != 0 ? "abstract -> concrete" : "concrete -> abstract");
        }
        if (isClass && (preAccess & Opcodes.ACC_ABSTRACT) == 0 && (postAccess & Opcodes.ACC_ABSTRACT) != 0) {
            diffs.add("concrete -> abstract");
        }
        return diffs.isEmpty() ? null : String.join("; ", diffs);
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
        private final Map<String, List<CompanionEntry>> bySuffix = new HashMap<>();

        void add(String artifactGa, String version, ClassSurface surface) {
            CompanionEntry entry = new CompanionEntry(artifactGa, version, surface);
            byFullName.putIfAbsent(surface.name, entry);
            String[] parts = surface.name.split("/");
            for (int start = 0; start <= parts.length - 2; start++) {
                String suffix = joinFrom(parts, start);
                bySuffix.computeIfAbsent(suffix, k -> new ArrayList<>()).add(entry);
            }
        }

        CompanionMatch findRelocation(String missingInternalName, ClassSurface preCls) {
            CompanionEntry exact = byFullName.get(missingInternalName);
            if (exact != null) {
                return new CompanionMatch(exact.artifactGa, exact.version, exact.surface,
                        membersMatch(preCls, exact.surface));
            }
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
            if (pre.methods.equals(post.methods) && pre.fields.equals(post.fields)) {
                return true;
            }
            return memberNames(pre).equals(memberNames(post));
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
        String superName;
        int access;
        final Set<String> interfaces = new LinkedHashSet<>();
        final Set<String> methods = new LinkedHashSet<>();
        final Map<String, Integer> methodAccess = new HashMap<>();
        final Set<String> bridgeMethods = new LinkedHashSet<>();
        final Set<String> fields = new LinkedHashSet<>();
        final Map<String, Integer> fieldAccess = new HashMap<>();
    }
}
