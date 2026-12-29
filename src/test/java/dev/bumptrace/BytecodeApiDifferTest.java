package dev.bumptrace;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
import dev.bumptrace.bytecode.BytecodeApiDiffer.CompanionJar;
import dev.bumptrace.model.BytecodeDiffResult;
import dev.bumptrace.model.BytecodeDiffResult.ChangeType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class BytecodeApiDifferTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsRemovedConstructorAndMethodUsingAsm() throws IOException {
        Path v1 = buildSampleJar(tempDir.resolve("lib-1.0.jar"), true);
        Path v2 = buildSampleJar(tempDir.resolve("lib-2.0.jar"), false);

        BytecodeDiffResult res = new BytecodeApiDiffer().diffJars("com.example:lib", "1.0", "2.0", v1, v2);
        assertEquals("ANALYZED", res.status());
        assertEquals(1, res.prePublicClasses());
        assertEquals(1, res.postPublicClasses());
        assertEquals(2, res.totalChangesCount());
        assertEquals(0, res.totalRelocatedClasses());

        assertTrue(res.changes().stream().anyMatch(c ->
                c.type() == ChangeType.REMOVED_CONSTRUCTOR && c.signatureDisplay().contains("SampleParser()")));
        assertTrue(res.changes().stream().anyMatch(c ->
                c.type() == ChangeType.REMOVED_METHOD && c.signatureDisplay().contains("parseLegacy(")));
    }

    @Test
    void distinguishesRelocatedUnshadedClassesFromGenuineApiRemovals() throws IOException {
        // preJar: PublicApi (with legacy() method) + shaded internal/bytebuddy/Engine + genuinely removed Unrelated.class
        Path preJar = tempDir.resolve("core-1.0.jar");
        writeJar(preJar, List.of(
                classBytes("com/example/PublicApi", List.of("kept", "legacy")),
                classBytes("com/example/internal/bytebuddy/Engine", List.of("run")),
                classBytes("com/example/Unrelated", List.of("gone"))
        ));

        // postJar: PublicApi (legacy() removed), internal/bytebuddy/Engine unshaded out, Unrelated.class genuinely removed
        Path postJar = tempDir.resolve("core-2.0.jar");
        writeJar(postJar, List.of(
                classBytes("com/example/PublicApi", List.of("kept"))
        ));

        // companionJar: net/bytebuddy/Engine (the unshaded relocated target) + unrelated org/other/Helper
        Path bbJar = tempDir.resolve("byte-buddy-1.0.jar");
        writeJar(bbJar, List.of(
                classBytes("net/bytebuddy/Engine", List.of("run")),
                classBytes("org/other/Unrelated", List.of("different"))
        ));

        BytecodeDiffResult res = new BytecodeApiDiffer().diffJars(
                "com.example:core", "1.0", "2.0", preJar, postJar,
                List.of(new CompanionJar("net.bytebuddy:byte-buddy", "1.0", bbJar))
        );

        // Relocated Engine MUST be reported separately in relocatedClasses.
        assertEquals(1, res.totalRelocatedClasses());
        var rel = res.relocatedClasses().get(0);
        assertEquals("com.example.internal.bytebuddy.Engine", rel.originalClass());
        assertEquals("net.bytebuddy.Engine", rel.relocatedClass());
        assertEquals("net.bytebuddy:byte-buddy", rel.targetArtifactGa());
        assertTrue(rel.exactMemberMatch());

        // Genuine removals MUST NOT be suppressed!
        // 1) PublicApi.legacy() removed method
        // 2) com.example.Unrelated removed class (must NOT falsely match org.other.Unrelated by simple name)
        assertEquals(2, res.totalChangesCount());
        assertTrue(res.changes().stream().anyMatch(c ->
                c.type() == ChangeType.REMOVED_METHOD && c.signatureDisplay().contains("legacy(")));
        assertTrue(res.changes().stream().anyMatch(c ->
                c.type() == ChangeType.REMOVED_CLASS && c.ownerClass().equals("com.example.Unrelated")));
    }

    @Test
    void handlesMissingJarHonestly() {
        BytecodeDiffResult res = new BytecodeApiDiffer().diffJars("com.example:missing", "1.0", "2.0", null, null);
        assertEquals("UNAVAILABLE", res.status());
        assertTrue(res.changes().isEmpty());
        assertEquals(0, res.totalRelocatedClasses());
    }

    @Test
    void distinguishesMovedToSuperclassAndCovariantBridgeFromGenuineRemoval() throws Exception {
        Path v1Src = tempDir.resolve("src-v1");
        Path v2Src = tempDir.resolve("src-v2");
        Files.createDirectories(v1Src.resolve("demo"));
        Files.createDirectories(v2Src.resolve("demo"));

        // v1: Base declares covariant() -> CharSequence; Child declares moved(), overrides covariant() -> CharSequence, and deleted()
        Files.writeString(v1Src.resolve("demo/Base.java"), """
                package demo;
                public class Base {
                    public CharSequence covariant() { return "base"; }
                }
                """);
        Files.writeString(v1Src.resolve("demo/Child.java"), """
                package demo;
                public class Child extends Base {
                    public void moved() {}
                    @Override
                    public CharSequence covariant() { return "a"; }
                    public void deleted() {}
                }
                """);

        // v2: moved() promoted to Base; covariant() narrowed to String (javac emits bridge ()CharSequence); deleted() removed
        Files.writeString(v2Src.resolve("demo/Base.java"), """
                package demo;
                public class Base {
                    public void moved() {}
                    public CharSequence covariant() { return "base"; }
                }
                """);
        Files.writeString(v2Src.resolve("demo/Child.java"), """
                package demo;
                public class Child extends Base {
                    @Override
                    public String covariant() { return "b"; }
                }
                """);

        Path v1Jar = compileToJar(v1Src, tempDir.resolve("fixture-v1.jar"), List.of("demo/Base.java", "demo/Child.java"));
        Path v2Jar = compileToJar(v2Src, tempDir.resolve("fixture-v2.jar"), List.of("demo/Base.java", "demo/Child.java"));

        BytecodeDiffResult res = new BytecodeApiDiffer().diffJars("demo:fixture", "1.0", "2.0", v1Jar, v2Jar);
        assertEquals("ANALYZED", res.status());
        assertEquals(1, res.totalMovedToSuperclass(), "moved() promoted to Base should be tracked as moved to superclass");
        assertEquals(1, res.totalBridgeMatched(), "covariant() returning String emits a bridge method for ()CharSequence");
        assertEquals(1, res.totalChangesCount(), "Only genuinely deleted() should remain unmatched");
        assertEquals("deleted", res.changes().get(0).memberName());
    }

    private Path compileToJar(Path srcRoot, Path jarPath, List<String> relFiles) throws IOException {
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK compiler must be available for fixture tests");
        Path classesDir = srcRoot.resolve("out");
        Files.createDirectories(classesDir);

        List<String> args = new java.util.ArrayList<>();
        args.add("-d");
        args.add(classesDir.toString());
        for (String rel : relFiles) {
            args.add(srcRoot.resolve(rel).toString());
        }
        int rc = compiler.run(null, null, null, args.toArray(String[]::new));
        assertEquals(0, rc, "Fixture compilation failed");

        try (OutputStream out = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(out);
             var walk = Files.walk(classesDir)) {
            for (Path p : walk.filter(f -> f.toString().endsWith(".class")).toList()) {
                String entryName = classesDir.relativize(p).toString().replace('\\', '/');
                jos.putNextEntry(new JarEntry(entryName));
                jos.write(Files.readAllBytes(p));
                jos.closeEntry();
            }
        }
        return jarPath;
    }

    private Path buildSampleJar(Path jarPath, boolean includeLegacyApi) throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/SampleParser", null, "java/lang/Object", null);
        emitEmptyCtor(cw, "(Ljava/lang/String;)V");
        if (includeLegacyApi) {
            emitEmptyCtor(cw, "()V");
            emitVoidMethod(cw, "parseLegacy", "(Ljava/lang/String;)V");
        }
        cw.visitEnd();
        writeJar(jarPath, List.of(new NamedClass("com/example/SampleParser.class", cw.toByteArray())));
        return jarPath;
    }

    private record NamedClass(String entryName, byte[] bytes) {}

    private NamedClass classBytes(String internalName, List<String> publicMethods) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        emitEmptyCtor(cw, "()V");
        for (String m : publicMethods) {
            emitVoidMethod(cw, m, "()V");
        }
        cw.visitEnd();
        return new NamedClass(internalName + ".class", cw.toByteArray());
    }

    private void writeJar(Path jarPath, List<NamedClass> classes) throws IOException {
        try (OutputStream out = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(out)) {
            for (NamedClass nc : classes) {
                jos.putNextEntry(new JarEntry(nc.entryName()));
                jos.write(nc.bytes());
                jos.closeEntry();
            }
        }
    }

    private void emitEmptyCtor(ClassWriter cw, String desc) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", desc, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(1, 2);
        mv.visitEnd();
    }

    private void emitVoidMethod(ClassWriter cw, String name, String desc) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 2);
        mv.visitEnd();
    }
}
