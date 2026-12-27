package dev.bumptrace;

import dev.bumptrace.bytecode.BytecodeApiDiffer;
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
        assertEquals(2, res.changes().size());

        assertTrue(res.changes().stream().anyMatch(c ->
                c.type() == ChangeType.REMOVED_CONSTRUCTOR && c.signatureDisplay().contains("SampleParser()")));
        assertTrue(res.changes().stream().anyMatch(c ->
                c.type() == ChangeType.REMOVED_METHOD && c.signatureDisplay().contains("parseLegacy(")));
    }

    @Test
    void handlesMissingJarHonestly() {
        BytecodeDiffResult res = new BytecodeApiDiffer().diffJars("com.example:missing", "1.0", "2.0", null, null);
        assertEquals("UNAVAILABLE", res.status());
        assertTrue(res.changes().isEmpty());
    }

    private Path buildSampleJar(Path jarPath, boolean includeLegacyApi) throws IOException {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/SampleParser", null, "java/lang/Object", null);

        // Kept constructor: SampleParser(String)
        emitEmptyCtor(cw, "(Ljava/lang/String;)V");

        if (includeLegacyApi) {
            // Removed in v2: no-arg constructor and parseLegacy(String)
            emitEmptyCtor(cw, "()V");
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "parseLegacy", "(Ljava/lang/String;)V", null, null);
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 2);
            mv.visitEnd();
        }
        cw.visitEnd();

        try (OutputStream out = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(out)) {
            jos.putNextEntry(new JarEntry("com/example/SampleParser.class"));
            jos.write(cw.toByteArray());
            jos.closeEntry();
        }
        return jarPath;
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
}
