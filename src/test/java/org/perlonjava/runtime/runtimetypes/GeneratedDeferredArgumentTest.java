package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.backend.jvm.CustomClassLoader;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
public class GeneratedDeferredArgumentTest implements Opcodes {
    private static boolean observe;
    private static boolean reached;

    public static RuntimeList probe(RuntimeArray parameter) {
        reached = true;
        assertNull(parameter, "generated call receives a deferred argument parameter");
        Object frame = PerlRuntime.current().executionState().argsStack.rawFrames().next();
        assertInstanceOf(RuntimeCode.CallArguments.class, frame);
        RuntimeCode.CallArguments staged = (RuntimeCode.CallArguments) frame;
        assertNull(staged.materializedArgumentsIfPresent());
        if (observe) {
            RuntimeArray arguments = RuntimeCode.getCurrentArgs();
            assertSame(arguments, staged.materializedArgumentsIfPresent());
            arguments.elements.get(0).set(29);
        }
        return new RuntimeList(new RuntimeScalar(17));
    }

    private static RuntimeScalar generatedCode() throws Throwable {
        String name = "org/perlonjava/generated/DeferredArgumentProbe";
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(V17, ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodVisitor ctor = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        String descriptor = "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;";
        MethodVisitor method = writer.visitMethod(ACC_PUBLIC, "apply", descriptor, null, null);
        method.visitCode();
        method.visitVarInsn(ALOAD, 1);
        method.visitMethodInsn(INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/GeneratedDeferredArgumentTest", "probe",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);
        method.visitInsn(ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        CustomClassLoader loader = new CustomClassLoader(GeneratedDeferredArgumentTest.class.getClassLoader());
        Class<?> type = loader.defineClass(name.replace('/', '.'), writer.toByteArray());
        Object target = type.getConstructor().newInstance();
        var handle = MethodHandles.publicLookup().findVirtual(type, "apply",
                MethodType.methodType(RuntimeList.class, RuntimeArray.class, int.class));
        return new RuntimeScalar(new RuntimeCode(handle, target, null));
    }

    @Test
    void generatedCallsMaterializeOnlyWhenObservedAndKeepAliases() throws Throwable {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar code = generatedCode();
            RuntimeScalar argument = new RuntimeScalar(3);
            for (boolean shouldObserve : new boolean[] { false, true }) {
                observe = shouldObserve;
                reached = false;
                RuntimeList result = RuntimeCode.applyAtLocation(code, null,
                        new RuntimeBase[] { argument }, RuntimeContextType.SCALAR,
                        "main", "generated-probe", 1);
                assertTrue(reached);
                assertEquals(17, result.scalar().getInt());
                assertEquals(shouldObserve ? 29 : 3, argument.getInt());
                assertTrue(runtime.executionState().argsStack.isEmpty());
            }
        }
    }
}
