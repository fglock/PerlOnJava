package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.ControlFlowType;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.util.Set;

/**
 * Handles the emission of control flow bytecode instructions for Perl-like language constructs.
 * This class manages loop control operators (next, last, redo), subroutine returns, and goto statements.
 */
public class EmitControlFlow {
    private record FinallyGotoTarget(String name, Label label) {}

    static boolean deferGotoForFinally(EmitterContext ctx, String labelName, Label target) {
        if (ctx.javaClassInfo.finallyBlockDepth > 0) return false;
        JavaClassInfo.TryFinallyContext tryFinally = ctx.javaClassInfo.activeTryFinallyContext;
        if (tryFinally == null || tryFinally.internalLabels.contains(labelName)) return false;
        deferControlTransfer(ctx, tryFinally, "goto", new FinallyGotoTarget(labelName, target));
        return true;
    }

    private static boolean deferLoopControlForFinally(
            EmitterContext ctx, String operator, LoopLabels target) {
        JavaClassInfo.TryFinallyContext tryFinally = ctx.javaClassInfo.activeTryFinallyContext;
        if (tryFinally == null || !tryFinally.loopsAtEntry.contains(target)) return false;
        deferControlTransfer(ctx, tryFinally, operator, target);
        return true;
    }

    static boolean deferReturnMarkerForFinally(EmitterContext ctx) {
        JavaClassInfo.TryFinallyContext tryFinally = ctx.javaClassInfo.activeTryFinallyContext;
        if (tryFinally == null) return false;
        ctx.mv.visitVarInsn(Opcodes.ASTORE, tryFinally.returnValueSlot);
        deferControlTransfer(ctx, tryFinally, "return-marker", tryFinally.returnValueSlot);
        return true;
    }

    private static void deferControlTransfer(EmitterContext ctx,
            JavaClassInfo.TryFinallyContext tryFinally, String kind, Object target) {
        JavaClassInfo.TryFinallyContext.Transfer transfer =
                tryFinally.registerTransfer(kind, target);
        ctx.mv.visitLdcInsn(transfer.id());
        ctx.mv.visitVarInsn(Opcodes.ISTORE, tryFinally.transferTargetSlot);
        ctx.mv.visitJumpInsn(Opcodes.GOTO, tryFinally.finallyStart);
    }

    static void emitTryFinallyTransferDispatch(
            EmitterVisitor emitterVisitor, JavaClassInfo.TryFinallyContext source) {
        EmitterContext ctx = emitterVisitor.ctx;
        for (JavaClassInfo.TryFinallyContext.Transfer transfer : source.transfers) {
            Label skip = new Label();
            ctx.mv.visitVarInsn(Opcodes.ILOAD, source.transferTargetSlot);
            ctx.mv.visitLdcInsn(transfer.id());
            ctx.mv.visitJumpInsn(Opcodes.IF_ICMPNE, skip);
            switch (transfer.kind()) {
                case "goto" -> emitDeferredGoto(ctx, (FinallyGotoTarget) transfer.target());
                case "last", "next", "redo" -> emitDeferredLoopControl(
                        ctx, transfer.kind(), (LoopLabels) transfer.target());
                case "return-marker" -> emitDeferredReturnMarker(ctx, source);
                default -> throw new IllegalStateException(
                        "Unknown try/finally control transfer: " + transfer.kind());
            }
            ctx.mv.visitLabel(skip);
        }
    }

    private static void emitDeferredGoto(EmitterContext ctx, FinallyGotoTarget target) {
        if (deferGotoForFinally(ctx, target.name(), target.label())) return;
        emitAbandonedMethodInvocantHolds(ctx);
        ctx.mv.visitJumpInsn(Opcodes.GOTO, target.label());
    }

    private static void emitDeferredLoopControl(
            EmitterContext ctx, String operator, LoopLabels target) {
        if (deferLoopControlForFinally(ctx, operator, target)) return;
        emitAbandonedMethodInvocantHolds(ctx);
        boolean exitsLoop = operator.equals("last");
        emitLoopControlScopeCleanup(ctx, target, exitsLoop);
        emitMortalFlushAboveMark(ctx);
        emitLoopRegexStateRestore(ctx, target);
        Label destination = operator.equals("next") ? target.nextLabel
                : operator.equals("last") ? target.lastLabel : target.redoLabel;
        ctx.mv.visitJumpInsn(Opcodes.GOTO, destination);
    }

    private static void emitDeferredReturnMarker(
            EmitterContext ctx, JavaClassInfo.TryFinallyContext source) {
        JavaClassInfo.TryFinallyContext parent = ctx.javaClassInfo.activeTryFinallyContext;
        if (parent != null) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, source.returnValueSlot);
            ctx.mv.visitVarInsn(Opcodes.ASTORE, parent.returnValueSlot);
            deferControlTransfer(ctx, parent, "return-marker", parent.returnValueSlot);
            return;
        }
        ctx.mv.visitVarInsn(Opcodes.ALOAD, source.returnValueSlot);
        if (ctx.javaClassInfo.returnLabel != null) {
            ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
            emitAbandonedMethodInvocantHolds(ctx);
            emitMortalFlushAboveMark(ctx);
            ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
        } else {
            emitAbandonedMethodInvocantHolds(ctx);
            emitMortalFlushAboveMark(ctx);
            ctx.mv.visitInsn(Opcodes.ARETURN);
        }
    }

    // Feature flags for control flow implementation
    // Set to true to enable tagged return values for non-local control flow (Phase 2 - ACTIVE)
    private static final boolean ENABLE_TAGGED_RETURNS = true;

    // Set to true to enable debug output for control flow operations
    private static final boolean DEBUG_CONTROL_FLOW = false;

    private static boolean containsAggregateReferenceReturn(Node node) {
        if (node instanceof ListNode list) {
            if (list.elements.size() != 1) return false;
            return containsAggregateReferenceReturn(list.elements.getFirst());
        }
        if (node instanceof TernaryOperatorNode ternary) {
            return containsAggregateReferenceReturn(ternary.trueExpr)
                    || containsAggregateReferenceReturn(ternary.falseExpr);
        }
        return node instanceof OperatorNode refOp
                && refOp.operator.equals("\\")
                && refOp.operand instanceof OperatorNode aggregateOp
                && (aggregateOp.operator.equals("@") || aggregateOp.operator.equals("%"));
    }

    static void emitSubroutineExitCleanup(EmitterContext ctx) {
        emitAbandonedMethodInvocantHolds(ctx);
        java.util.List<Integer> scalarIndices =
                EmitStatement.withoutCaptured(ctx, ctx.symbolTable.getMyScalarIndicesInScope(0));
        scalarIndices = EmitStatement.withoutIntegerOnlyScalars(ctx, scalarIndices,
                ctx.symbolTable.getMyScalarNamesInScope(0));
        java.util.List<Integer> hashIndices =
                EmitStatement.withoutCaptured(ctx, ctx.symbolTable.getMyHashIndicesInScope(0));
        java.util.List<Integer> arrayIndices =
                EmitStatement.withoutCaptured(ctx, ctx.symbolTable.getMyArrayIndicesInScope(0));

        // Match Perl's scope-exit ordering: hash values, scalar pads, arrays.
        for (int idx : hashIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitLdcInsn(idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "scopeExitCleanupHash",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                    false);
        }
        for (int idx : scalarIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "deferDecrementIfNotCaptured",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                    false);
        }
        for (int idx : arrayIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitLdcInsn(idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "scopeExitCleanupArray",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                    false);
        }
    }

    static void emitAbandonedMethodInvocantHolds(EmitterContext ctx) {
        for (int holdSlot : ctx.javaClassInfo.activeMethodInvocantHoldSlots) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, holdSlot);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "releaseAbandonedMethodInvocantHold",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V", false);
        }
    }

    private static boolean isAtUnderscore(Node node) {
        if (node instanceof ListNode list
                && list.elements.size() == 1) {
            return isAtUnderscore(list.elements.getFirst());
        }
        return node instanceof OperatorNode op
                && op.operator.equals("@")
                && op.operand instanceof IdentifierNode id
                && id.name.equals("_");
    }

    private static void emitGotoArgsArray(EmitterVisitor emitterVisitor, Node argsNode) {
        EmitterContext ctx = emitterVisitor.ctx;
        if (isAtUnderscore(argsNode)) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, 1);
            EmitVariable.materializeArguments(ctx.mv);
            ctx.mv.visitLdcInsn(ctx.symbolTable.getCurrentPackage());
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "getGotoArgs",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;",
                    false);
            return;
        }
        argsNode.accept(emitterVisitor.with(RuntimeContextType.LIST));
        ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                "getTailCallArrayOfAlias",
                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;",
                false);
    }

    /**
     * Handles the 'next', 'last', and 'redo' operators for loop control.
     * - 'next' is equivalent to 'continue' in Java
     * - 'last' is equivalent to 'break' in Java
     * - 'redo' restarts the current loop iteration
     *
     * @param ctx  The current emitter context containing compilation state
     * @param node The operator node representing the control flow statement
     * @throws PerlCompilerException if the operator is used outside a loop block
     */
    static void handleNextOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        EmitterContext ctx = emitterVisitor.ctx;
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(next)");

        String operator = node.operator;
        
        // Check if we're inside a defer block - control flow out of defer is prohibited
        if ((ctx.javaClassInfo.isInDeferBlock
                || org.perlonjava.runtime.runtimetypes.DynamicVariableManager.isExecutingDefer())
                && !ctx.javaClassInfo.isInEvalString && !ctx.javaClassInfo.isInEvalBlock) {
            throwControlFlowBlockError(ctx, node, operator, "defer");
        }
        
        // Check if we're inside a finally block - control flow out of finally is prohibited
        if (ctx.javaClassInfo.finallyBlockDepth > 0) {
            throwControlFlowBlockError(ctx, node, operator, "finally");
        }

        // Initialize label string for labeled loops
        String labelStr = null;
        // Defensive: ensure operand is a ListNode (parser should always create ListNode here)
        ListNode labelNode;
        if (node.operand instanceof ListNode) {
            labelNode = (ListNode) node.operand;
        } else {
            // Wrap non-ListNode in a ListNode to handle edge cases
            labelNode = ListNode.makeList(node.operand);
        }
        if (!labelNode.elements.isEmpty()) {
            // Handle 'next' with a label.
            Node arg = labelNode.elements.getFirst();
            if (arg instanceof IdentifierNode) {
                // Extract the label name.
                labelStr = ((IdentifierNode) arg).name;
            } else {
                // Dynamic label: last EXPR, next EXPR, redo EXPR
                // Fall back to interpreter which supports dynamic label evaluation
                throw new PerlCompilerException(node.tokenIndex,
                        "Dynamic loop control EXPR requires interpreter fallback", ctx.errorUtil);
            }
        }

        // Find loop labels by name.
        LoopLabels loopLabels;
        boolean implicitGivenLast = node.getBooleanAnnotation("implicitGivenLast");
        boolean switchBreak = node.getBooleanAnnotation("switchBreak");
        Object switchControlOperator = node.getAnnotation("switchControlOperator");
        if (switchControlOperator instanceof String && ctx.javaClassInfo.isInEvalBlock) {
            // Eval's synthetic bare block must not consume a switch-only
            // marker. The generated eval method catches it and sets $@.
            loopLabels = null;
        } else if (implicitGivenLast || switchBreak
                || (switchControlOperator instanceof String && !ctx.javaClassInfo.isInEvalBlock)) {
            loopLabels = ctx.javaClassInfo.findInnermostImplicitWhenTarget();
        } else if (labelStr == null) {
            // Unlabeled next/last/redo target the nearest enclosing true loop.
            // This avoids mis-targeting bare/labeled blocks like SKIP: { ... }.
            loopLabels = ctx.javaClassInfo.findInnermostTrueLoopLabels();
        } else {
            loopLabels = ctx.javaClassInfo.findLoopLabelsByName(labelStr);
        }
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(next) operator: " + operator + " label: " + labelStr + " labels: " + loopLabels);

        // Check if we're trying to use next/last/redo in a pseudo-loop (do-while/bare block)
        if (loopLabels != null && !loopLabels.isTrueLoop && !implicitGivenLast && !switchBreak
                && !(switchControlOperator instanceof String)) {
            throw new PerlCompilerException(node.tokenIndex,
                    "Can't \"" + operator + "\" outside a loop block",
                    ctx.errorUtil);
        }

        if (loopLabels == null) {
            // Ordinary subroutines may target dynamically enclosing loops.
            // Smartmatch predicates retain their pseudo-block boundary.
            if (ctx.javaClassInfo.isSmartmatchPredicate) {
                throw PerlCompilerException.withSourceLocation(node.tokenIndex,
                        "Can't \"" + operator + "\" outside a loop block", ctx.errorUtil);
            }
            // Non-local control flow: return tagged RuntimeControlFlowList
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(next): Non-local control flow for " + operator + " " + labelStr);

            // Determine control flow type
            ControlFlowType type = operator.equals("next") ? ControlFlowType.NEXT
                    : operator.equals("last") ? ControlFlowType.LAST
                    : ControlFlowType.REDO;

            // Create RuntimeControlFlowList: new RuntimeControlFlowList(type, label, fileName, lineNumber)
            ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
            ctx.mv.visitInsn(Opcodes.DUP);
            ctx.mv.visitFieldInsn(Opcodes.GETSTATIC,
                    "org/perlonjava/runtime/runtimetypes/ControlFlowType",
                    type.name(),
                    "Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;");
            if (labelStr != null) {
                ctx.mv.visitLdcInsn(labelStr);
            } else {
                ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            }
            // Preserve logical source coordinates, including #line directives,
            // on the marker because it may be reported after this block has
            // unwound and its compiler/source map is no longer on the stack.
            var sourceLocation = ctx.errorUtil != null
                    ? ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex) : null;
            String sourceFile = sourceLocation != null ? sourceLocation.fileName()
                    : (ctx.compilerOptions.fileName != null ? ctx.compilerOptions.fileName : "(eval)");
            ctx.mv.visitLdcInsn(sourceFile);
            int lineNumber = sourceLocation != null ? sourceLocation.lineNumber() : 0;
            ctx.mv.visitLdcInsn(lineNumber);
            if (switchControlOperator instanceof String spelling) {
                ctx.mv.visitInsn(Opcodes.ACONST_NULL); // eval scope
                ctx.mv.visitLdcInsn(spelling);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                        "<init>",
                        "(Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)V",
                        false);
            } else {
            ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "<init>",
                    "(Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;Ljava/lang/String;Ljava/lang/String;I)V",
                    false);
            }

            // Return the tagged list via returnLabel so that local variable teardown
            // (popToLocalLevel) runs before the method exits. A direct ARETURN would
            // bypass the cleanup at returnLabel, leaving `local` variables un-restored.
            if (deferReturnMarkerForFinally(ctx)) return;
            if (ctx.javaClassInfo.returnLabel != null) {
                ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
                emitAbandonedMethodInvocantHolds(ctx);
                emitMortalFlushAboveMark(ctx);
                ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
            } else {
                emitAbandonedMethodInvocantHolds(ctx);
                emitMortalFlushAboveMark(ctx);
                ctx.mv.visitInsn(Opcodes.ARETURN);
            }
            return;
        }

        // A when-clause's implicit last carries the clause's final value out
        // of the synthetic given loop. Evaluate it in the enclosing given
        // expression's context: `given` is an expression, so a list-valued
        // when/default must remain a list when its caller expects one.
        // Ordinary last remains valueless and follows the path below.
        if (implicitGivenLast) {
            Object resultAnnotation = node.getAnnotation("implicitGivenResult");
            Node result = resultAnnotation instanceof Node ? (Node) resultAnnotation : null;
            if (result != null) {
                result.accept(emitterVisitor.with(loopLabels.context));
            } else {
                EmitOperator.emitUndef(ctx.mv);
            }
        }

        // Handle return values based on context
        boolean storesLastResult = operator.equals("last")
                && !implicitGivenLast && loopLabels.resultRegisterSlot >= 0;
        if (storesLastResult) {
            int resultContext = loopLabels.resultRegisterContext;
            Label scalarLastResult = null;
            if (resultContext == RuntimeContextType.RUNTIME) {
                scalarLastResult = new Label();
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "currentRawCallContext", "()I", false);
                ctx.mv.visitInsn(Opcodes.ICONST_2); // RuntimeContextType.LIST
                ctx.mv.visitJumpInsn(Opcodes.IF_ICMPNE, scalarLastResult);
            }
            if (resultContext == RuntimeContextType.LIST || resultContext == RuntimeContextType.RUNTIME) {
                ctx.mv.visitTypeInsn(Opcodes.NEW,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList");
                ctx.mv.visitInsn(Opcodes.DUP);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "<init>", "()V", false);
            } else {
                EmitOperator.emitUndef(ctx.mv);
            }
            ctx.mv.visitVarInsn(Opcodes.ASTORE, loopLabels.resultRegisterSlot);
            if (scalarLastResult != null) {
                Label resultStored = new Label();
                ctx.mv.visitJumpInsn(Opcodes.GOTO, resultStored);
                ctx.mv.visitLabel(scalarLastResult);
                EmitOperator.emitUndef(ctx.mv);
                ctx.mv.visitVarInsn(Opcodes.ASTORE, loopLabels.resultRegisterSlot);
                ctx.mv.visitLabel(resultStored);
            }
        } else if (loopLabels.context != RuntimeContextType.VOID) {
            if ((operator.equals("next") || operator.equals("last")) && !implicitGivenLast) {
                emitLoopControlExitValue(ctx, loopLabels);
            }
        }

        if (deferLoopControlForFinally(ctx, operator, loopLabels)) return;

        // Select the appropriate jump target based on the operator type
        Label label = operator.equals("next") ? loopLabels.nextLabel
                : operator.equals("last") ? loopLabels.lastLabel
                : loopLabels.redoLabel;
        emitAbandonedMethodInvocantHolds(ctx);
        emitLoopControlScopeCleanup(ctx, loopLabels, operator.equals("last"));
        emitMortalFlushAboveMark(ctx);
        emitLoopRegexStateRestore(ctx, loopLabels);
        ctx.mv.visitJumpInsn(Opcodes.GOTO, label);
    }

    private static void emitLoopControlScopeCleanup(
            EmitterContext ctx, LoopLabels loopLabels, boolean exitsLoop) {
        if (loopLabels.dynamicLocalLevelSlot >= 0) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
            ctx.mv.visitVarInsn(Opcodes.ILOAD, loopLabels.dynamicLocalLevelSlot);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "popToLocalLevel",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;I)V", false);
        }
        int cleanupScopeIndex = exitsLoop && loopLabels.lastCleanupScopeIndex >= 0
                ? loopLabels.lastCleanupScopeIndex
                : loopLabels.cleanupScopeIndex;
        if (cleanupScopeIndex >= 0) {
            EmitStatement.emitLoopControlScopeExit(ctx, cleanupScopeIndex);
        }
    }

    private static void emitLoopRegexStateRestore(EmitterContext ctx, LoopLabels loopLabels) {
        if (loopLabels.regexStateRestoreLocal >= 0) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, loopLabels.regexStateRestoreLocal);
            ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RegexState", "restore", "()V", false);
        }
    }

    static void emitLoopControlScopeCleanupForDispatcher(
            EmitterContext ctx, LoopLabels loopLabels, boolean exitsLoop) {
        if (loopLabels.cleanupMarkSlot >= 0) {
            ctx.mv.visitVarInsn(Opcodes.ILOAD, loopLabels.cleanupMarkSlot);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MyVarCleanupStack",
                    "unwindTo", "(I)V", false);
        }
        emitLoopControlScopeCleanup(ctx, loopLabels, exitsLoop);
        ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/MortalList",
                "flush",
                "()V",
                false);
        emitLoopRegexStateRestore(ctx, loopLabels);
    }

    /** Match the value expected at a value-producing block's next/last label. */
    static void emitLoopControlExitValue(EmitterContext ctx, LoopLabels loopLabels) {
        if (loopLabels.context == RuntimeContextType.VOID) {
            return;
        }
        if (loopLabels.context == RuntimeContextType.LIST) {
            ctx.mv.visitTypeInsn(Opcodes.NEW,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList");
            ctx.mv.visitInsn(Opcodes.DUP);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "<init>", "()V", false);
        } else {
            EmitOperator.emitUndef(ctx.mv);
        }
    }

    private static void emitMortalFlushAboveMark(EmitterContext ctx) {
        ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/MortalList",
                "flushAboveMark",
                "()V",
                false);
    }

    /**
     * Handles the 'return' operator for subroutine exits.
     * Processes both single and multiple return values, ensuring proper stack management.
     *
     * @param emitterVisitor The visitor handling the bytecode emission
     * @param node           The operator node representing the return statement
     */
    static void handleReturnOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        EmitterContext ctx = emitterVisitor.ctx;
        boolean copyScopeReturn = !ctx.javaClassInfo.isLvalueSubroutine
                || ctx.javaClassInfo.isTryExpressionWrapper;

        // Check if we're inside a defer block - return out of defer is prohibited
        if (ctx.javaClassInfo.isInDeferBlock) {
            throwControlFlowBlockError(ctx, node, "return", "defer");
        }
        
        // Check if we're inside a finally block - return out of finally is prohibited
        if (ctx.javaClassInfo.finallyBlockDepth > 0) {
            throwControlFlowBlockError(ctx, node, "return", "finally");
        }

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(return) in context " + emitterVisitor.ctx.contextType);
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(return) will visit " + node.operand + " in context " + emitterVisitor.ctx.with(RuntimeContextType.RUNTIME).contextType);

        boolean hasOperand = !(node.operand == null || (node.operand instanceof ListNode list && list.elements.isEmpty()));
        boolean protectsLexicalAggregate = containsAggregateReferenceReturn(node.operand);

        // A return expression must inherit the subroutine's actual calling
        // context.  In an :lvalue sub this keeps nested lvalue calls assignable
        // for assignment while treating them as ordinary rvalues when read.
        int returnContext = RuntimeContextType.RUNTIME;
        if (!hasOperand) {
            ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
            ctx.mv.visitInsn(Opcodes.DUP);
            ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "<init>",
                    "()V",
                    false);
        } else if (node.operand instanceof ListNode list && list.elements.size() == 1) {
            Node returnExpression = list.elements.getFirst();
            Node returnedCall = returnExpression;
            while (returnedCall instanceof ListNode returnedList
                    && returnedList.elements.size() == 1) {
                returnedCall = returnedList.elements.getFirst();
            }
            returnedCall.setAnnotation("inheritRawCallContext", true);
            returnExpression.accept(emitterVisitor.with(returnContext));
        } else {
            Node returnedCall = node.operand;
            while (returnedCall instanceof ListNode returnedList
                    && returnedList.elements.size() == 1) {
                returnedCall = returnedList.elements.getFirst();
            }
            returnedCall.setAnnotation("inheritRawCallContext", true);
            node.operand.accept(emitterVisitor.with(returnContext));
        }

        if (ctx.symbolTable.isFeatureCategoryEnabled("module_true")) {
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/ModuleOperators",
                    "markModuleTrueReturn", "()V", false);
        }

        // Clone scalar elements to prevent aliasing issues with local variable teardown.
        // Without this, returning a symbolic dereference like ${$name} with local *{$name}
        // would return the restored (empty) value instead of the value at return time.
        // Only needed when the subroutine uses 'local'.
        // An lvalue subroutine must retain the returned cell's identity.  In
        // particular, a foreach body localizes $_; cloning an explicit return
        // merely because that implicit local exists turns `return $slot` into
        // a detached scalar and makes the caller assign to the copy.
        if (ctx.javaClassInfo.usesLocal && !ctx.javaClassInfo.isLvalueSubroutine) {
            // First ensure we have a RuntimeList (the stack may have RuntimeScalar in some cases),
            // then clone the scalar elements.
            ctx.mv.visitMethodInsn(
                    Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                    "getList",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            ctx.mv.visitMethodInsn(
                    Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "cloneScalars",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
        }

        // Materialize direct references to lexical aggregates before cleanup.
        // The short-lived root installed below protects `return \@nodes` and
        // `return \%items` without extending lifetimes for ordinary object
        // returns, whose DESTROY timing must remain unchanged.
        if (protectsLexicalAggregate) {
            ctx.mv.visitVarInsn(Opcodes.ILOAD, 2);
            ctx.mv.visitInsn(copyScopeReturn ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "returnList",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;IZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
        }

        ctx.mv.visitVarInsn(Opcodes.ILOAD, 2);
        ctx.mv.visitInsn(copyScopeReturn ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode", "prepareScopeReturn",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;IZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                false);
        ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "materializeReturnedIoAliases",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                false);

        if (ctx.javaClassInfo.isMapGrepBlock) {
            // Non-local return from map/grep block: wrap the prepared return value in a
            // RuntimeControlFlowList(RETURN) marker so it propagates to the enclosing subroutine.
            // Stack: [returnValue : RuntimeBase]
            int tempSlot = ctx.javaClassInfo.acquireSpillSlot();
            boolean pooled = tempSlot >= 0;
            if (!pooled) {
                tempSlot = ctx.symbolTable.allocateLocalVariable();
            }
            ctx.mv.visitVarInsn(Opcodes.ASTORE, tempSlot);

            ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
            ctx.mv.visitInsn(Opcodes.DUP);
            ctx.mv.visitVarInsn(Opcodes.ALOAD, tempSlot);
            var sourceLocation = ctx.errorUtil != null
                    ? ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex) : null;
            String sourceFile = sourceLocation != null ? sourceLocation.fileName()
                    : (ctx.compilerOptions.fileName != null ? ctx.compilerOptions.fileName : "(eval)");
            ctx.mv.visitLdcInsn(sourceFile);
            int lineNumber = sourceLocation != null ? sourceLocation.lineNumber() : 0;
            ctx.mv.visitLdcInsn(lineNumber);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "<init>",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Ljava/lang/String;I)V",
                    false);

            if (pooled) {
                ctx.javaClassInfo.releaseSpillSlot();
            }
        }

        JavaClassInfo.TryFinallyContext tryFinally =
                ctx.javaClassInfo.activeTryFinallyContext;
        if (tryFinally != null) {
            // A return in a try/finally expression belongs to the containing
            // Perl subroutine, not the synthetic expression wrapper. Save it,
            // run finally, then unwind through RuntimeCode's non-local-return
            // boundary.
            emitAbandonedMethodInvocantHolds(ctx);
            ctx.mv.visitVarInsn(Opcodes.ASTORE, tryFinally.returnValueSlot);
            ctx.mv.visitInsn(Opcodes.ICONST_1);
            ctx.mv.visitVarInsn(Opcodes.ISTORE, tryFinally.returnPendingSlot);
            ctx.mv.visitJumpInsn(Opcodes.GOTO, tryFinally.finallyStart);
            return;
        }

        // Defer refCount decrements for blessed my-scalars in scope.
        // Explicit 'return' jumps to returnLabel, bypassing per-scope
        // emitScopeExitNullStores. Without this, local variables holding blessed
        // references keep refCount > 0 after the method returns, preventing DESTROY.
        // Spill the return value, emit cleanup, then reload.
        java.util.List<Integer> scalarIndices = EmitStatement.withoutCaptured(
                ctx, ctx.symbolTable.getMyScalarIndicesInScope(0));
        scalarIndices = EmitStatement.withoutIntegerOnlyScalars(ctx, scalarIndices,
                ctx.symbolTable.getMyScalarNamesInScope(0));
        java.util.List<Integer> hashIndices = EmitStatement.withoutCaptured(ctx, ctx.symbolTable.getMyHashIndicesInScope(0));
        java.util.List<Integer> arrayIndices = EmitStatement.withoutCaptured(ctx, ctx.symbolTable.getMyArrayIndicesInScope(0));
        if (!scalarIndices.isEmpty() || !hashIndices.isEmpty() || !arrayIndices.isEmpty()) {
            JavaClassInfo.SpillRef spillRef = ctx.javaClassInfo.acquireSpillRefOrAllocate(ctx.symbolTable);
            ctx.javaClassInfo.storeSpillRef(ctx.mv, spillRef);
            int protectedReturnRootSlot = -1;
            if (protectsLexicalAggregate) {
                // Array cleanup may replace spillRef with a prepared copy of
                // the return value. Keep the exact original root in a stable
                // local so the matching pop cannot leave it on the temp stack.
                protectedReturnRootSlot = ctx.symbolTable.allocateLocalVariable();
                ctx.javaClassInfo.loadSpillRef(ctx.mv, spillRef);
                ctx.mv.visitVarInsn(Opcodes.ASTORE, protectedReturnRootSlot);
                ctx.mv.visitVarInsn(Opcodes.ALOAD, protectedReturnRootSlot);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "pushTemporaryRoot",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                        false);
            }
            // Release hash values before scalar pads, matching Perl's destructor
            // order. Arrays remain last so aggregate teardown sees the same edge
            // sequence as ordinary scope exit.
            for (int idx : hashIndices) {
                ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                ctx.javaClassInfo.loadSpillRef(ctx.mv, spillRef);
                ctx.mv.visitLdcInsn(idx);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "scopeExitCleanupHash",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                        false);
            }
            // Captured scalar slots belong to the enclosing closure frame.
            // They can receive an anonymous socket while this callback runs,
            // but returning from the callback must not release that enclosing
            // pad's IO owner.  Only locals declared by this frame end here.
            if (scalarIndices.size() > 8) {
                ctx.mv.visitLdcInsn(scalarIndices.size());
                ctx.mv.visitTypeInsn(Opcodes.ANEWARRAY,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                int arrayIndex = 0;
                for (int idx : scalarIndices) {
                    ctx.mv.visitInsn(Opcodes.DUP);
                    ctx.mv.visitLdcInsn(arrayIndex++);
                    ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                    ctx.mv.visitInsn(Opcodes.AASTORE);
                }
                ctx.javaClassInfo.loadSpillRef(ctx.mv, spillRef);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "cleanupReturningScalars",
                        "([Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                        false);
            } else {
                for (int idx : scalarIndices) {
                    ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                    ctx.javaClassInfo.loadSpillRef(ctx.mv, spillRef);
                    ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "releaseIoOwnerPreservingReturned",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                            false);
                }
                for (int idx : scalarIndices) {
                    ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                    ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/MortalList",
                            "deferDecrementIfNotCaptured",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                            false);
                }
            }
            // Arrays are released after hash values and scalar pads.
            for (int idx : arrayIndices) {
                ctx.javaClassInfo.loadSpillRef(ctx.mv, spillRef);
                ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                ctx.mv.visitVarInsn(Opcodes.ILOAD, 2);
                ctx.mv.visitInsn(copyScopeReturn ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "prepareLocalArrayReturn",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;IZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                        false);
                ctx.javaClassInfo.storeSpillRef(ctx.mv, spillRef);
                ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                ctx.javaClassInfo.loadSpillRef(ctx.mv, spillRef);
                ctx.mv.visitLdcInsn(idx);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "scopeExitCleanupArray",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                        false);
            }
            if (protectsLexicalAggregate) {
                ctx.mv.visitVarInsn(Opcodes.ALOAD, protectedReturnRootSlot);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "popTemporaryRoot",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                        false);
            }
            ctx.javaClassInfo.loadSpillRef(ctx.mv, spillRef);
            ctx.javaClassInfo.releaseSpillRef(spillRef);
        }

        emitAbandonedMethodInvocantHolds(ctx);
        ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
        ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
    }

    /**
     * Handles 'goto &NAME' tail call optimization.
     * Creates a TAILCALL marker with the coderef and arguments.
     *
     * @param emitterVisitor The visitor handling the bytecode emission
     * @param subNode        The expression producing the target code reference
     * @param argsNode       The node representing the arguments
     * @param tokenIndex     The token index for error reporting
     * @param evalScope      The eval scope type ("eval-block", "eval-string", or null)
     */
    static void handleGotoSubroutine(EmitterVisitor emitterVisitor, Node subNode, Node argsNode, int tokenIndex, String evalScope) {
        EmitterContext ctx = emitterVisitor.ctx;

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(goto &sub): Emitting TAILCALL marker");

        Node codeReference = subNode instanceof OperatorNode op && op.operator.equals("&")
                && op.operand instanceof IdentifierNode && op.getAnnotation("parseTimeCodeRef") != null
                ? new OperatorNode("\\", op, tokenIndex) : subNode;
        codeReference.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        int codeRefSlot = ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledCodeRef = codeRefSlot >= 0;
        if (!pooledCodeRef) {
            codeRefSlot = ctx.symbolTable.allocateLocalVariable();
        }
        ctx.mv.visitVarInsn(Opcodes.ASTORE, codeRefSlot);

        // Preserve the actual @_ container for the synthetic `goto &SUB` args.
        // Graph uses `push @_, ...; goto &helper`; the tail-called helper then
        // `pop`s the sentinel, which must restore the caller-visible argument
        // count. For non-@_ argument expressions, keep the alias-array path.
        emitGotoArgsArray(emitterVisitor, argsNode);
        int argsSlot = ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledArgs = argsSlot >= 0;
        if (!pooledArgs) {
            argsSlot = ctx.symbolTable.allocateLocalVariable();
        }
        ctx.mv.visitVarInsn(Opcodes.ASTORE, argsSlot);

        // Create TAILCALL marker with eval scope for runtime check. The
        // caller's call-site trampoline handles the actual tail call, but this
        // subroutine's lexicals must be released before the marker propagates.

        ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
        ctx.mv.visitInsn(Opcodes.DUP);
        ctx.mv.visitVarInsn(Opcodes.ALOAD, codeRefSlot);
        ctx.mv.visitVarInsn(Opcodes.ALOAD, argsSlot);
        var sourceLocation = ctx.errorUtil != null
                ? ctx.errorUtil.getSourceLocationAccurate(tokenIndex) : null;
        ctx.mv.visitLdcInsn(sourceLocation != null ? sourceLocation.fileName()
                : (ctx.compilerOptions.fileName != null ? ctx.compilerOptions.fileName : "(eval)"));
        int lineNumber = sourceLocation != null ? sourceLocation.lineNumber() : 0;
        ctx.mv.visitLdcInsn(lineNumber);
        // Push evalScope (null if not in eval)
        if (evalScope != null) {
            ctx.mv.visitLdcInsn(evalScope);
        } else {
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
        }
        String namedTarget = subNode instanceof OperatorNode opNode
                && opNode.operand instanceof IdentifierNode id
                ? org.perlonjava.runtime.runtimetypes.NameNormalizer.normalizeVariableName(
                        id.name, ctx.symbolTable.getCurrentPackage()) : null;
        if (namedTarget != null) ctx.mv.visitLdcInsn(namedTarget); else ctx.mv.visitInsn(Opcodes.ACONST_NULL);
        ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                "<init>",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)V",
                false);

        // An eval BLOCK is an execution boundary. Resolve here while its
        // catch handler is active; returning the marker directly would let it
        // escape past the eval and report an internal tail-call error.
        if (evalScope != null) {
            emitterVisitor.pushCallContext();
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "resolveTailCalls",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
        }

        if (pooledArgs) {
            ctx.javaClassInfo.releaseSpillSlot();
        }
        if (pooledCodeRef) {
            ctx.javaClassInfo.releaseSpillSlot();
        }

        // Jump to returnLabel after releasing this subroutine's my-variable
        // refcount owners. The shared epilogue still handles dynamic `local`
        // teardown via DynamicVariableManager.
        ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
        emitSubroutineExitCleanup(ctx);
        ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
    }

    /**
     * Handles 'goto &{expr}' tail call with symbolic code dereference.
     * Evaluates the block to get the subroutine name, looks up the CODE reference,
     * and creates a TAILCALL marker.
     *
     * @param emitterVisitor The visitor handling the bytecode emission
     * @param blockNode      The block node containing the expression for the subroutine name
     * @param argsNode       The node representing the arguments
     * @param tokenIndex     The token index for error reporting
     * @param evalScope      The eval scope type ("eval-block", "eval-string", or null)
     */
    static void handleGotoSubroutineBlock(EmitterVisitor emitterVisitor, BlockNode blockNode, Node argsNode, int tokenIndex, String evalScope) {
        EmitterContext ctx = emitterVisitor.ctx;

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(goto &{expr}): Emitting TAILCALL marker");

        // Evaluate the block to get the subroutine name/reference
        blockNode.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        // Call codeDerefNonStrict to look up the CODE reference from the string/glob
        emitterVisitor.pushCurrentPackage();
        ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                "codeDerefNonStrict",
                "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);

        int codeRefSlot = ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledCodeRef = codeRefSlot >= 0;
        if (!pooledCodeRef) {
            codeRefSlot = ctx.symbolTable.allocateLocalVariable();
        }
        ctx.mv.visitVarInsn(Opcodes.ASTORE, codeRefSlot);

        // Build the args array. See handleGotoSubroutine for the @_ fast path.
        emitGotoArgsArray(emitterVisitor, argsNode);
        int argsSlot = ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledArgs = argsSlot >= 0;
        if (!pooledArgs) {
            argsSlot = ctx.symbolTable.allocateLocalVariable();
        }
        ctx.mv.visitVarInsn(Opcodes.ASTORE, argsSlot);

        // Create TAILCALL marker with eval scope for runtime check
        ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
        ctx.mv.visitInsn(Opcodes.DUP);
        ctx.mv.visitVarInsn(Opcodes.ALOAD, codeRefSlot);
        ctx.mv.visitVarInsn(Opcodes.ALOAD, argsSlot);
        var sourceLocation = ctx.errorUtil != null
                ? ctx.errorUtil.getSourceLocationAccurate(tokenIndex) : null;
        ctx.mv.visitLdcInsn(sourceLocation != null ? sourceLocation.fileName()
                : (ctx.compilerOptions.fileName != null ? ctx.compilerOptions.fileName : "(eval)"));
        int lineNumber = sourceLocation != null ? sourceLocation.lineNumber() : 0;
        ctx.mv.visitLdcInsn(lineNumber);
        // Push evalScope (null if not in eval)
        if (evalScope != null) {
            ctx.mv.visitLdcInsn(evalScope);
        } else {
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
        }
        ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                "<init>",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Ljava/lang/String;ILjava/lang/String;)V",
                false);

        if (pooledArgs) {
            ctx.javaClassInfo.releaseSpillSlot();
        }
        if (pooledCodeRef) {
            ctx.javaClassInfo.releaseSpillSlot();
        }

        // Jump to returnLabel after releasing this subroutine's my-variable
        // refcount owners. The shared epilogue still handles dynamic `local`
        // teardown via DynamicVariableManager.
        ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
        emitSubroutineExitCleanup(ctx);
        ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
    }

    /**
     * Handles goto statements with labels (both static and computed).
     * Validates label existence and manages stack cleanup before jumping.
     * Supports: goto LABEL, goto EXPR (computed labels)
     *
     * @param emitterVisitor The visitor handling the bytecode emission
     * @param node           The operator node representing the goto statement
     * @throws PerlCompilerException if the label is missing or invalid
     */
    static void handleGotoLabel(EmitterVisitor emitterVisitor, OperatorNode node) {
        EmitterContext ctx = emitterVisitor.ctx;

        // A static goto may branch within its own finally body. Computed
        // targets and labels outside the active finally still leave the body
        // and are prohibited.
        if (ctx.javaClassInfo.finallyBlockDepth > 0) {
            String localTarget = null;
            if (node.operand instanceof ListNode args && !args.elements.isEmpty()
                    && args.elements.getFirst() instanceof IdentifierNode target) {
                localTarget = target.name;
            }
            Set<String> activeFinallyLabels = ctx.javaClassInfo.finallyLabelScopes.peek();
            if (localTarget == null || activeFinallyLabels == null
                    || !activeFinallyLabels.contains(localTarget)) {
                throwControlFlowBlockError(ctx, node, "goto", "finally");
            }
        }

        // Parse the goto argument
        String labelName = null;

        if (node.operand instanceof ListNode labelNode && !labelNode.elements.isEmpty()) {
            Node arg = labelNode.elements.getFirst();

            // In statement position the parser represents bare __SUB__ as an
            // identifier. Normalize it to the operator form consumed by the
            // tail-call path below instead of treating it as a goto label.
            if (arg instanceof IdentifierNode identifier && identifier.name.equals("__SUB__")) {
                arg = new OperatorNode("__SUB__", null, identifier.tokenIndex);
            }

            // A goto in defer may branch within its own closure, but may not
            // tail-call or compute a target that can escape that closure.
            if ((ctx.javaClassInfo.isInDeferBlock
                    || org.perlonjava.runtime.runtimetypes.DynamicVariableManager.isExecutingDefer())
                    && !(arg instanceof IdentifierNode)) {
                throwControlFlowBlockError(ctx, node, "goto", "defer");
            }

            // Check if it's a static label (IdentifierNode)
            if (arg instanceof IdentifierNode) {
                labelName = ((IdentifierNode) arg).name;
            } else {
                // Check if this is goto &NAME or goto &{expr} - a subroutine call form
                // The parser produces: BinaryOperatorNode "(" with left=OperatorNode "&" (for &NAME)
                // or left=BlockNode (for &{expr}) and right=args
                if (arg instanceof BinaryOperatorNode callNode && callNode.operator.equals("(")) {
                    Node callTarget = callNode.left;

                    // Determine eval scope for runtime check (Perl checks undefined sub before eval context)
                    boolean isGotoSub = (callTarget instanceof OperatorNode opNode2 && opNode2.operator.equals("&"))
                            || callTarget instanceof BlockNode
                            || (callTarget instanceof OperatorNode opNode3 && opNode3.operator.equals("$"));
                    String evalScope = null;
                    if (isGotoSub) {
                        if (ctx.javaClassInfo.isInEvalBlock) evalScope = "eval-block";
                        else if (ctx.javaClassInfo.isInEvalString) evalScope = "eval-string";
                    }

                    if (callTarget instanceof OperatorNode opNode && opNode.operator.equals("&")) {
                        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(goto): Detected goto &NAME tail call");
                        handleGotoSubroutine(emitterVisitor, opNode, callNode.right, node.tokenIndex, evalScope);
                        return;
                    }
                    // Handle goto &{expr} - symbolic code dereference
                    // BlockNode contains an expression that evaluates to a subroutine name
                    if (callTarget instanceof BlockNode blockNode) {
                        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(goto): Detected goto &{expr} tail call");
                        handleGotoSubroutineBlock(emitterVisitor, blockNode, callNode.right, node.tokenIndex, evalScope);
                        return;
                    }
                    // Handle goto &$sub - variable code dereference
                    // The parser transforms &$sub into $sub(@_), so callTarget is OperatorNode("$", ...)
                    if (callTarget instanceof OperatorNode opNode && opNode.operator.equals("$")) {
                        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(goto): Detected goto &$var tail call");
                        // Create a BlockNode wrapper so handleGotoSubroutineBlock can handle it
                        java.util.List<Node> elements = new java.util.ArrayList<>();
                        elements.add(callTarget);
                        BlockNode blockWrapper = new BlockNode(elements, node.tokenIndex);
                        handleGotoSubroutineBlock(emitterVisitor, blockWrapper, callNode.right, node.tokenIndex, evalScope);
                        return;
                    }
                }

                // Check if this is goto \&NAME - backslash-reference to a subroutine
                // The parser produces: OperatorNode("\", OperatorNode("&", ...))
                // Perl semantics: goto \&sub passes current @_ to the target
                if (arg instanceof OperatorNode refOp && refOp.operator.equals("\\")) {
                    String evalScope4 = null;
                    if (ctx.javaClassInfo.isInEvalBlock) evalScope4 = "eval-block";
                    else if (ctx.javaClassInfo.isInEvalString) evalScope4 = "eval-string";
                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(goto): Detected goto \\&NAME tail call");
                    ListNode argsNode = new ListNode(node.tokenIndex);
                    OperatorNode atUnderscore = new OperatorNode("@",
                            new IdentifierNode("_", node.tokenIndex), node.tokenIndex);
                    argsNode.elements.add(atUnderscore);
                    handleGotoSubroutine(emitterVisitor, refOp, argsNode, node.tokenIndex, evalScope4);
                    return;
                }

                // Check if this is a tail call (goto EXPR where EXPR is a coderef)
                // This handles: goto __SUB__, goto $coderef, etc.
                if (arg instanceof OperatorNode opNode && opNode.operator.equals("__SUB__")) {
                    // Determine eval scope for runtime check
                    String evalScope3 = null;
                    if (ctx.javaClassInfo.isInEvalBlock) evalScope3 = "eval-block";
                    else if (ctx.javaClassInfo.isInEvalString) evalScope3 = "eval-string";
                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(goto): Detected goto __SUB__ tail call");
                    // Create a ListNode with @_ as the argument
                    ListNode argsNode = new ListNode(opNode.tokenIndex);
                    OperatorNode atUnderscore = new OperatorNode("@",
                            new IdentifierNode("_", opNode.tokenIndex), opNode.tokenIndex);
                    argsNode.elements.add(atUnderscore);
                    handleGotoSubroutine(emitterVisitor, opNode, argsNode, node.tokenIndex, evalScope3);
                    return;
                }

                // `goto sub { ... }` tail-calls the anonymous coderef with
                // the current argument array.  It is distinct from a dynamic
                // label expression even though both begin with a non-label
                // AST node.
                if (arg instanceof SubroutineNode subroutineNode) {
                    if (ctx.javaClassInfo.isSortComparator) {
                        ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                                "sortTailCallOutsideError",
                                "()Lorg/perlonjava/runtime/runtimetypes/PerlCompilerException;",
                                false);
                        ctx.mv.visitInsn(Opcodes.ATHROW);
                        return;
                    }
                    ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "checkSortTailCall", "()V", false);
                    String evalScope3 = null;
                    if (ctx.javaClassInfo.isInEvalBlock) evalScope3 = "eval-block";
                    else if (ctx.javaClassInfo.isInEvalString) evalScope3 = "eval-string";
                    ListNode argsNode = new ListNode(subroutineNode.tokenIndex);
                    argsNode.elements.add(new OperatorNode("@",
                            new IdentifierNode("_", subroutineNode.tokenIndex), subroutineNode.tokenIndex));
                    handleGotoSubroutine(emitterVisitor, subroutineNode, argsNode,
                            node.tokenIndex, evalScope3);
                    return;
                }

                // Dynamic label (goto EXPR) - expression evaluated at runtime
                // JVM backend can't dispatch dynamic goto labels (the GOTO marker propagates
                // out of all scopes and silently exits). Fall back to interpreter which
                // supports GOTO_DYNAMIC with label-to-PC lookup.
                throw new PerlCompilerException(node.tokenIndex,
                        "Dynamic goto EXPR requires interpreter fallback", ctx.errorUtil);
            }
        }

        if ((ctx.javaClassInfo.isInDeferBlock
                || org.perlonjava.runtime.runtimetypes.DynamicVariableManager.isExecutingDefer())
                && (labelName == null
                        || ctx.javaClassInfo.findGotoLabelsByName(labelName) == null)) {
            throwControlFlowBlockError(ctx, node, "goto", "defer");
        }

        // Ensure label is provided for static goto
        if (labelName == null) {
            // Bare `goto` without arguments - emit runtime die like Perl 5
            // Fall through to interpreter which handles this properly via GOTO_DYNAMIC
            throw new PerlCompilerException(node.tokenIndex,
                    "Dynamic goto EXPR requires interpreter fallback", ctx.errorUtil);
        }

        // All goto-analysis collections are null when the code has no goto constructs.
        // ensureGotoCollections() is called by emitBlock before any collection is written,
        // so null here means no analysis was performed and all checks return false/empty.
        boolean hasGotoAnalysis = ctx.javaClassInfo.gotoLabelsInsideGiven != null;
        boolean gotoIntoGiven = hasGotoAnalysis && ctx.javaClassInfo.gotoLabelsInsideGiven.contains(labelName)
                && !node.getBooleanAnnotation("insideGivenBlock");
        boolean gotoIntoBinaryOrListExpression = hasGotoAnalysis && ctx.javaClassInfo
                .gotoLabelsInsideBinaryOrListExpression.contains(labelName);
        Set<Integer> targetConditional = hasGotoAnalysis ? ctx.javaClassInfo.gotoConditionalLabelContexts.get(labelName) : null;
        Set<Integer> sourceConditional = hasGotoAnalysis ? ctx.javaClassInfo.gotoConditionalSourceContexts.get(node.tokenIndex) : null;
        boolean sameConditional = hasGotoAnalysis && ctx.javaClassInfo.gotoSimpleConditionalBranchLabels.contains(labelName)
                && targetConditional != null && sourceConditional != null
                && targetConditional.stream().anyMatch(sourceConditional::contains);
        if (gotoIntoGiven || gotoIntoBinaryOrListExpression
                || (hasGotoAnalysis && ctx.javaClassInfo.gotoLabelsInsideConstruct.contains(labelName) && !sameConditional)) {
            if (gotoIntoGiven) {
                // Perl reports the destination label's location.  Raise at
                // compile time so an eval preserves that source location,
                // rather than a synthetic instruction in the enclosing file.
                Integer targetToken = ctx.javaClassInfo.gotoGivenLabelTokenIndices.get(labelName);
                throw PerlCompilerException.withSourceLocation(
                        targetToken != null ? targetToken : node.tokenIndex,
                        "Can't \"goto\" into a \"given\" block", ctx.errorUtil);
            }
            String errorMessage = gotoIntoBinaryOrListExpression
                    ? "Can't \"goto\" into a binary or list expression"
                    : "Use of \"goto\" to jump into a construct is no longer permitted";
            var location = ctx.errorUtil != null
                    ? ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex) : null;
            String fileName = location != null ? location.fileName()
                    : (ctx.compilerOptions.fileName != null ? ctx.compilerOptions.fileName : "(eval)");
            int lineNumber = location != null ? location.lineNumber() : 0;
            ctx.mv.visitTypeInsn(Opcodes.NEW,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
            ctx.mv.visitInsn(Opcodes.DUP);
            ctx.mv.visitLdcInsn(errorMessage);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>",
                    "(Ljava/lang/String;)V", false);
            ctx.mv.visitTypeInsn(Opcodes.NEW,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
            ctx.mv.visitInsn(Opcodes.DUP);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>", "()V", false);
            ctx.mv.visitLdcInsn(fileName);
            ctx.mv.visitLdcInsn(lineNumber);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/WarnDie", "die",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                            + "Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                    false);
            ctx.mv.visitTypeInsn(Opcodes.CHECKCAST,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList");
            ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
            emitAbandonedMethodInvocantHolds(ctx);
            ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
            return;
        }

        // For static label, check if it's local
        GotoLabels targetLabel = ctx.javaClassInfo.findGotoLabelsByName(labelName);
        if (!ctx.javaClassInfo.isInDeferBlock
                && ctx.javaClassInfo.gotoLabelsInsideDefer != null
                && ctx.javaClassInfo.gotoLabelsInsideDefer.contains(labelName)) {
            var location = ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex);
            emitRuntimeControlFlowError(ctx, "Can't \"goto\" into a \"defer\" block at "
                    + location.fileName() + " line " + location.lineNumber() + ".");
            return;
        }
        if (targetLabel == null) {
            if (ctx.javaClassInfo.isSmartmatchPredicate) {
                throw PerlCompilerException.withSourceLocation(node.tokenIndex,
                        "Can't find label " + labelName, ctx.errorUtil);
            }
            if (ctx.javaClassInfo.gotoLabelsInsideLoop != null
                    && ctx.javaClassInfo.gotoLabelsInsideLoop.contains(labelName)) {
                // A label in a foreach body is not a valid destination from
                // outside that body: its iterator/control-block setup has not
                // run. This applies equally to source-level and eval gotos.
                // Emit die so an enclosing eval can still catch it and set $@.
                Integer destinationToken = ctx.javaClassInfo.gotoLoopLabelTokenIndices.get(labelName);
                int locationToken = destinationToken != null ? destinationToken : node.tokenIndex;
                var location = ctx.errorUtil != null
                        ? ctx.errorUtil.getSourceLocationAccurate(locationToken) : null;
                String fileName = location != null ? location.fileName()
                        : (ctx.compilerOptions.fileName != null ? ctx.compilerOptions.fileName : "(eval)");
                int lineNumber = location != null ? location.lineNumber() : 0;
                ctx.mv.visitTypeInsn(Opcodes.NEW,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                ctx.mv.visitInsn(Opcodes.DUP);
                ctx.mv.visitLdcInsn("Can't \"goto\" into the middle of a foreach loop");
                ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>",
                        "(Ljava/lang/String;)V", false);
                ctx.mv.visitTypeInsn(Opcodes.NEW,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                ctx.mv.visitInsn(Opcodes.DUP);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>", "()V", false);
                ctx.mv.visitLdcInsn(fileName);
                ctx.mv.visitLdcInsn(lineNumber);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/operators/WarnDie", "die",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;"
                                + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                + "Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                        false);
                // die normally throws, but its declared return path must still
                // be valid for ASM frame computation and custom die handlers.
                ctx.mv.visitTypeInsn(Opcodes.CHECKCAST,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList");
                ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
                ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
                return;
            }
            // Label not in current JVM scope - use RuntimeControlFlowList to signal
            // goto to the caller, same mechanism as dynamic goto
            var sourceLocation = ctx.errorUtil != null
                    ? ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex) : null;
            String fileName = sourceLocation != null ? sourceLocation.fileName()
                    : (ctx.compilerOptions.fileName != null ? ctx.compilerOptions.fileName : "(eval)");
            int lineNumber = sourceLocation != null ? sourceLocation.lineNumber() : 0;

            ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
            ctx.mv.visitInsn(Opcodes.DUP);
            ctx.mv.visitFieldInsn(Opcodes.GETSTATIC,
                    "org/perlonjava/runtime/runtimetypes/ControlFlowType",
                    "GOTO",
                    "Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;");
            ctx.mv.visitLdcInsn(labelName);
            ctx.mv.visitLdcInsn(fileName);
            ctx.mv.visitLdcInsn(lineNumber);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "<init>",
                    "(Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;Ljava/lang/String;Ljava/lang/String;I)V",
                    false);

            if (deferReturnMarkerForFinally(ctx)) return;
            ctx.mv.visitVarInsn(Opcodes.ASTORE, ctx.javaClassInfo.returnValueSlot);
            ctx.mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);
            return;
        }

        // Local goto: use fast GOTO (existing code)

        // Emit the goto instruction
        if (deferGotoForFinally(ctx, labelName, targetLabel.gotoLabel)) return;
        emitAbandonedMethodInvocantHolds(ctx);
        ctx.mv.visitJumpInsn(Opcodes.GOTO, targetLabel.gotoLabel);
    }

    private static void throwControlFlowBlockError(EmitterContext ctx, OperatorNode node,
            String operator, String blockType) {
        var location = ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex);
        throw new PerlCompilerException("Can't \"" + operator + "\" out of a \""
                + blockType + "\" block at " + location.fileName() + " line "
                + location.lineNumber() + ".\n");
    }

    private static void emitRuntimeControlFlowError(EmitterContext ctx, String message) {
        ctx.mv.visitTypeInsn(Opcodes.NEW,
                "org/perlonjava/runtime/runtimetypes/PerlCompilerException");
        ctx.mv.visitInsn(Opcodes.DUP);
        ctx.mv.visitLdcInsn(message);
        ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/PerlCompilerException", "<init>",
                "(Ljava/lang/String;)V", false);
        ctx.mv.visitInsn(Opcodes.ATHROW);
    }
}
