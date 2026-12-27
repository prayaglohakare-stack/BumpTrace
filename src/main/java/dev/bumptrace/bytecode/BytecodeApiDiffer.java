package dev.bumptrace.bytecode;

import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.BytecodeDiffResult.ApiChange;
import dev.bumptrace.model.BytecodeDiffResult.ChangeType;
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
 */
public final class BytecodeApiDiffer {

    private static final int MAX_REPORTED_CHANGES = 250;

    public BytecodeDiffResult diffJars(String artifactGa,
                                       String previousVersion,
                                       String newVersion,
                                       Path preJar,
                                       Path postJar) {
        if (preJar == null || postJar == null) {
            return new BytecodeDiffResult(
                    artifactGa, previousVersion, newVersion,
                    "UNAVAILABLE",
                    "One or both JAR files could not be resolved for bytecode inspection.",
                    0, 0, 0, List.of()
            );
        }

        try {
            Map<String, ClassSurface> preApi = readPublicApi(preJar);
            Map<String, ClassSurface> postApi = readPublicApi(postJar);

            List<ApiChange> changes = new ArrayList<>();
            for (Map.Entry<String, ClassSurface> entry : preApi.entrySet()) {
                String internalName = entry.getKey();
                ClassSurface preCls = entry.getValue();
                ClassSurface postCls = postApi.get(internalName);
                String dottedName = internalName.replace('/', '.');

                if (postCls == null) {
                    changes.add(new ApiChange(
                            ChangeType.REMOVED_CLASS, dottedName, "", "", "class " + dottedName));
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

            int totalFound = changes.size();
            String note = totalFound > MAX_REPORTED_CHANGES
                    ? "Showing first " + MAX_REPORTED_CHANGES + " of " + totalFound + " removed public/protected API symbols."
                    : "Inspected all public/protected non-synthetic classes, constructors, methods, and fields via OW2 ASM.";
            List<ApiChange> bounded = totalFound > MAX_REPORTED_CHANGES
                    ? List.copyOf(changes.subList(0, MAX_REPORTED_CHANGES))
                    : List.copyOf(changes);

            return new BytecodeDiffResult(
                    artifactGa, previousVersion, newVersion,
                    "ANALYZED", note, preApi.size(), postApi.size(), totalFound, bounded
            );
        } catch (IOException e) {
            return new BytecodeDiffResult(
                    artifactGa, previousVersion, newVersion,
                    "ERROR", "Failed to read JAR bytecode: " + e.getMessage(),
                    0, 0, 0, List.of()
            );
        }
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

    private static final class ClassSurface {
        String name;
        final Set<String> methods = new LinkedHashSet<>();
        final Set<String> fields = new LinkedHashSet<>();
    }
}
