package org.perlonjava.backend.jvm;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.FindDeclarationVisitor;
import org.perlonjava.frontend.astnode.BlockNode;
import org.perlonjava.frontend.astnode.For3Node;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.runtime.runtimetypes.DynamicVariableManager;

public class Local {

    static int saveLocalLevel(EmitterContext ctx, MethodVisitor mv) {
        int dynamicIndex = ctx.symbolTable.allocateLocalVariable();
        mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                "getLocalLevel",
                "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)I",
                false);
        mv.visitVarInsn(Opcodes.ISTORE, dynamicIndex);
        return dynamicIndex;
    }

    static int localSetup(EmitterContext ctx, Node ast, MethodVisitor mv) {
        int level = saveLocalLevel(ctx, mv);
        if (DynamicVariableManager.tracksScopeContexts()) pushScopeMarker(ctx, mv);
        return level;
    }

    static void pushScopeMarker(EmitterContext ctx, MethodVisitor mv) {
        mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                "pushScopeMarker",
                "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)V",
                false);
    }

    static void localTeardown(int dynamicIndex, MethodVisitor mv, int stateSlot) {
        mv.visitVarInsn(Opcodes.ALOAD, stateSlot);
        mv.visitVarInsn(Opcodes.ILOAD, dynamicIndex);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                "teardownFrameToLocalLevel",
                "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;I)V",
                false);
    }

    static localRecord localSetup(EmitterContext ctx, Node ast, MethodVisitor mv, boolean enterScope) {
        // Check for local operators, defer statements, and package declarations - all
        // register dynamically scoped state that must be restored when this scope exits.
        boolean trackScope = ast instanceof BlockNode block
                && !block.getBooleanAnnotation("blockIsSubroutine")
                && !block.getBooleanAnnotation("isFileLevelBlock")
                && DynamicVariableManager.tracksScopeContexts();
        boolean needsCleanup = trackScope || FindDeclarationVisitor.containsLocalOrDefer(ast)
                || containsPackageDeclarationInScope(ast);
        int dynamicIndex = -1;
        if (needsCleanup) {
            dynamicIndex = saveLocalLevel(ctx, mv);
        }
        if (trackScope && enterScope) pushScopeMarker(ctx, mv);
        return new localRecord(needsCleanup, dynamicIndex, trackScope);
    }

    private static boolean containsPackageDeclarationInScope(Node ast) {
        BlockNode block = ast instanceof BlockNode blockNode ? blockNode
                : ast instanceof For3Node for3 && for3.body instanceof BlockNode body ? body
                : null;
        if (block == null || block.getBooleanAnnotation("unitClassDeclaration")) {
            return false;
        }
        for (Node element : block.elements) {
            if (element instanceof OperatorNode operator
                    && (operator.operator.equals("package") || operator.operator.equals("class"))) {
                return true;
            }
        }
        return false;
    }

    static void localTeardown(localRecord localRecord, MethodVisitor mv, int stateSlot) {
        if (localRecord.needsCleanup()) {
            mv.visitVarInsn(Opcodes.ALOAD, stateSlot);
            mv.visitVarInsn(Opcodes.ILOAD, localRecord.dynamicIndex());
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "popToLocalLevel",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;I)V",
                    false);
        }
    }

    record localRecord(boolean needsCleanup, int dynamicIndex, boolean trackScope) {
        localRecord(boolean needsCleanup, int dynamicIndex) {
            this(needsCleanup, dynamicIndex, false);
        }
    }
}
