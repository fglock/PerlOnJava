package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.ConstantFoldingVisitor;
import org.perlonjava.frontend.analysis.BooleanCallContext;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.FindDeclarationVisitor;
import org.perlonjava.frontend.analysis.RegexUsageDetector;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The EmitStatement class is responsible for handling various control flow statements
 * and generating the corresponding bytecode using ASM.
 */
public class EmitStatement {

    /**
     * Emits bytecode to clean up and null out JVM local variable slots for
     * {@code my} variables going out of scope.
     * <p>
     * Must be called BEFORE {@code exitScope()} so the symbol table still has
     * the variable entries.
     * <p>
     * <b>Two-phase cleanup for anonymous filehandle globs:</b>
     * <ol>
     *   <li><b>Eager fd-number recycling (this method):</b> Before nulling each
     *       scalar slot, calls {@link RuntimeScalar#scopeExitCleanup} which
     *       unregisters the fileno from the fd table, returning it to the
     *       recycle pool for immediate reuse. This does NOT close the IO stream —
     *       only the fd number is freed. This is safe for shared handles because
     *       the IO stream stays open and functional.</li>
     *   <li><b>Deferred IO close via GC:</b> After nulling the slot, the
     *       RuntimeGlob becomes unreachable from this JVM frame. When all
     *       references are gone, the JVM GC enqueues the
     *       {@link java.lang.ref.PhantomReference} registered by
     *       {@link RuntimeIO#registerGlobForFdRecycling}, and
     *       {@link RuntimeIO#processAbandonedGlobs()} closes the actual IO.</li>
     * </ol>
     * <p>
     * <b>Design history — why we unregister the fd but do NOT close IO:</b>
     * <p>
     * An earlier version eagerly closed IO on anonymous globs at scope exit.
     * This was broken because PerlOnJava has no reference counting: there is
     * no way to know at scope exit whether other variables (array elements,
     * hash values, object fields, closures) still reference the same
     * RuntimeGlob. The eager close destroyed shared handles still in use:
     * <ul>
     *   <li>Test2::Formatter::TAP: {@code my $io = $handles->[$hid]} in a
     *       for loop — when $io went out of scope, the shared handle was
     *       closed, breaking all subsequent test output.</li>
     *   <li>Capture::Tiny: dup'd STDOUT/STDERR handles stored in a hash
     *       were closed when the gensym'd lexical was reassigned in a loop.</li>
     * </ul>
     * The current approach (unregister fd only) avoids these bugs: shared
     * handles keep their IO stream open. If the other reference later calls
     * {@code fileno()}, {@link RuntimeIO#assignFileno()} assigns a fresh fd.
     *
     * @param ctx        The emitter context with the MethodVisitor and symbol table
     * @param scopeIndex The scope boundary being exited
     */
    static void emitScopeExitNullStores(EmitterContext ctx, int scopeIndex) {
        emitScopeExitNullStores(ctx, scopeIndex, false);
    }

    /**
     * Same as {@link #emitScopeExitNullStores(EmitterContext, int)} but with
     * an option to flush the MortalList after cleanup.
     * <p>
     * When {@code flush} is true, flushes entries above the active function
     * boundary after cleanup. Callers that opened a mark at block entry use
     * the overload with {@code markAtScopeEntry=true} to pop and flush that
     * complete block extent, including temporaries created before cleanup.
     * <p>
     * {@code flush=true} is safe for bare blocks, loops, and control structures.
     * It must be {@code false} for subroutine body blocks where the implicit
     * return value may still be on the JVM operand stack — flushing would
     * destroy the return value before the caller captures it.
     *
     * @param ctx        The emitter context with the MethodVisitor and symbol table
     * @param scopeIndex The scope boundary being exited
     * @param flush      If true, emit scoped MortalList flush around null stores
     */
    static void emitScopeExitNullStores(EmitterContext ctx, int scopeIndex, boolean flush) {
        emitScopeExitNullStores(ctx, scopeIndex, flush, -1);
    }

    static void emitScopeExitNullStores(EmitterContext ctx, int scopeIndex, boolean flush, int returnedLvalueSlot) {
        emitScopeExitNullStores(ctx, scopeIndex, flush, returnedLvalueSlot, false, false);
    }

    static void emitScopeExitNullStores(EmitterContext ctx, int scopeIndex, boolean flush,
                                        int returnedLvalueSlot, boolean markAtScopeEntry) {
        emitScopeExitNullStores(ctx, scopeIndex, flush, returnedLvalueSlot, false,
                markAtScopeEntry);
    }

    static void emitLoopControlScopeExit(EmitterContext ctx, int scopeIndex) {
        emitLoopControlScopeExit(ctx, scopeIndex, true);
    }

    static void emitLoopControlScopeExit(EmitterContext ctx, int scopeIndex, boolean flush) {
        // A non-local loop exit ends locally declared cells even when an inner
        // closure captured them. scopeExitCleanup marks those cells exited and
        // defers their values until the closure releases them. Constructor
        // captures from an enclosing class retain their original `my`
        // declaration metadata, so exclude their known slots just like an
        // ordinary scope exit; they belong to the enclosing scope.
        emitScopeExitNullStores(ctx, scopeIndex, flush, -1, false, false);
    }

    private static void emitScopeExitNullStores(
            EmitterContext ctx, int scopeIndex, boolean flush,
            int returnedLvalueSlot, boolean includeCaptured, boolean markAtScopeEntry) {
        // Gather variable indices for this scope first, to determine if cleanup is needed.
        java.util.List<Integer> scalarIndices = includeCaptured
                ? ctx.symbolTable.getMyScalarIndicesInScope(scopeIndex)
                : withoutCaptured(ctx, ctx.symbolTable.getMyScalarIndicesInScope(scopeIndex));
        java.util.List<Integer> hashIndices = includeCaptured
                ? ctx.symbolTable.getMyHashIndicesInScope(scopeIndex)
                : withoutCaptured(ctx, ctx.symbolTable.getMyHashIndicesInScope(scopeIndex));
        java.util.List<Integer> arrayIndices = includeCaptured
                ? ctx.symbolTable.getMyArrayIndicesInScope(scopeIndex)
                : withoutCaptured(ctx, ctx.symbolTable.getMyArrayIndicesInScope(scopeIndex));

        java.util.Map<Integer, String> scalarNames =
                ctx.symbolTable.getMyScalarNamesInScope(scopeIndex);
        java.util.List<Integer> scalarCleanupIndices = withoutIntegerOnlyScalars(
                ctx, scalarIndices, scalarNames);
        // Record value-owning my-variable indices and scalar pad names for eval
        // exception cleanup. Integer-only scalars cannot retain a reference or
        // handle, so the catch handler does not need to release their values.
        if (ctx.javaClassInfo.evalCleanupLocals != null) {
            ctx.javaClassInfo.evalCleanupLocals.addAll(scalarCleanupIndices);
            ctx.javaClassInfo.evalCleanupLocals.addAll(hashIndices);
            ctx.javaClassInfo.evalCleanupLocals.addAll(arrayIndices);
            if (ctx.javaClassInfo.evalCleanupScalarNames != null) {
                ctx.javaClassInfo.evalCleanupScalarNames.putAll(scalarNames);
            }
        }

        // Fast path: when CleanupNeededVisitor proved the sub has no
        // bless / weaken / local / nested-sub / defer / user-sub-call
        // activity, the MyVarCleanupStack.unregister emission (Phase E)
        // is dead code — MyVarCleanupStack is only populated when
        // WeakRefRegistry.weakRefsExist is true, which only ever
        // becomes true after a weaken() is called somewhere. If this
        // sub couldn't have weakened anything (the visitor proved it),
        // skip the per-variable unregister loop.
        //
        // The integer-only analysis may remove proven plain scalar locals
        // from Phase 1. Keep cleanup for every other scalar, including
        // blessed refs that entered this sub via @_ or return values; those
        // preserve DBIC txn_scope_guard and DESTROY-on-untie behavior.
        // Hash/array cleanup and the MortalList flush remain unchanged.
        //
        // JPERL_FORCE_CLEANUP=1 forces cleanupNeeded=true at the
        // EmitterMethodCreator level for correctness debugging.
        //
        // Phase R (classic_experiment_finding.md): we EXTEND the existing
        // skipMyVarCleanup gate to also suppress MyVarCleanupStack.register
        // emission on `my` declarations in EmitVariable. Integer-only
        // scalars separately skip value cleanup; other cleanup phases stay
        // enabled for values that can own references or handles.
        boolean skipMyVarCleanup = !ctx.javaClassInfo.cleanupNeeded;

        // Only emit flush when there are variables that need cleanup.
        // Scopes with no my-variables (e.g., while/for loop bodies with no declarations)
        // skip the Phase 1/1b cleanup but still flush: pending entries from inner sub
        // scope exits (e.g., Foo->new()->method() chain temporaries) may need processing.
        boolean needsCleanup = !scalarCleanupIndices.isEmpty()
                || !hashIndices.isEmpty() || !arrayIndices.isEmpty();

        if (needsCleanup && returnedLvalueSlot >= 0) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, returnedLvalueSlot);
            ctx.mv.visitVarInsn(Opcodes.ILOAD, 2);
            ctx.mv.visitInsn(ctx.javaClassInfo.isLvalueSubroutine ? Opcodes.ICONST_0 : Opcodes.ICONST_1);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode", "prepareScopeReturn",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;IZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                    false);
            ctx.mv.visitVarInsn(Opcodes.ASTORE, returnedLvalueSlot);
        }

        // Perl releases hash values before scalar pads and arrays at scope exit.
        // DESTROY methods can observe objects released earlier in this sequence.
        for (int idx : hashIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            if (returnedLvalueSlot >= 0) {
                ctx.mv.visitVarInsn(Opcodes.ALOAD, returnedLvalueSlot);
                ctx.mv.visitLdcInsn(idx);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "scopeExitCleanupHash",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                        false);
                continue;
            }
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitLdcInsn(idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "scopeExitCleanupHash",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                    false);
        }

        // Run scopeExitCleanup for scalar variables after hash values.
        // This defers refCount decrements for blessed references with DESTROY,
        // and handles IO fd recycling for anonymous filehandle globs.
        for (int idx : scalarCleanupIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            if (returnedLvalueSlot >= 0) {
                ctx.mv.visitVarInsn(Opcodes.ALOAD, returnedLvalueSlot);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "scopeExitCleanupPreservingReturnedLvalue",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                        false);
            } else {
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "scopeExitCleanup",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                        false);
            }
        }
        // The JVM keeps one RuntimeScalar cell for refaliased lexical names.
        // Retire the exact pad binding as that name leaves scope; ordinary
        // unregister only sees the shared cell identity and cannot distinguish
        // it from another still-live lexical name for the same cell.
        for (int idx : scalarIndices) {
            String name = scalarNames.get(idx);
            if (name == null) continue;
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitLdcInsn(name);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "unbindCurrentActiveLexical",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Ljava/lang/String;)V",
                    false);
        }
        // Arrays are released after hash values and scalar pads.
        for (int idx : arrayIndices) {
            if (returnedLvalueSlot >= 0) {
                ctx.mv.visitVarInsn(Opcodes.ALOAD, returnedLvalueSlot);
                ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                ctx.mv.visitVarInsn(Opcodes.ILOAD, 2);
                ctx.mv.visitInsn(ctx.javaClassInfo.isLvalueSubroutine
                        ? Opcodes.ICONST_0 : Opcodes.ICONST_1);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "prepareLocalArrayReturn",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;IZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                        false);
                ctx.mv.visitVarInsn(Opcodes.ASTORE, returnedLvalueSlot);
                ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                ctx.mv.visitVarInsn(Opcodes.ALOAD, returnedLvalueSlot);
                ctx.mv.visitLdcInsn(idx);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "scopeExitCleanupArray",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                        false);
                continue;
            }
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitLdcInsn(idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "scopeExitCleanupArray",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                    false);
        }
        // Phase 2: Null all my variable slots to help GC collect associated objects.
        // For anonymous filehandle globs, this makes them unreachable so the
        // PhantomReference-based fd recycling in RuntimeIO can close the IO stream.
        java.util.List<Integer> allIndices = includeCaptured
                ? ctx.symbolTable.getMyVariableIndicesInScope(scopeIndex)
                : withoutCaptured(ctx, ctx.symbolTable.getMyVariableIndicesInScope(scopeIndex));
        // Deregister each my-variable before nulling its local slot. Otherwise
        // the cleanup stack retains a stale lexical cell after its Perl scope
        // ends and lifecycle checks can treat it as live.
        //
        // When skipMyVarCleanup is true (CleanupNeededVisitor proved this
        // sub never uses bless/weaken/user-sub-calls/etc.), the stack is
        // guaranteed empty for this sub's lexicals, so the unregister
        // loop is dead code. Skipping it is the win this fast path buys.
        if (!skipMyVarCleanup) {
            for (int idx : allIndices) {
                ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MyVarCleanupStack",
                        "unregister",
                        "(Ljava/lang/Object;)V",
                        false);
            }
        }
        for (int idx : allIndices) {
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitVarInsn(Opcodes.ASTORE, idx);
        }
        // Drain mortal decrements owned by the current function, including entries
        // left by nested subroutine scope exits. Keep entries below the function's
        // mark intact: those belong to the caller and may be return values still
        // awaiting capture in a surrounding expression. A full flush here can, for
        // example, destroy the first constructor result while evaluating the second
        // element of a caller's list assignment.
        //
        // Flush when requested (non-sub, non-do blocks) even without my-variables,
        // because pending entries may exist from inner sub scope exits.
        if (flush) {
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    markAtScopeEntry ? "popScopeMarkAndFlush" : "flushAboveMark",
                    "()V",
                    false);
        }
    }

    private static Set<Integer> myVariableIndexSet(EmitterContext ctx, int scopeIndex) {
        return new HashSet<>(ctx.symbolTable.getMyVariableIndicesInScope(scopeIndex));
    }

    private static List<Integer> indicesAddedSince(List<Integer> indices, Set<Integer> before) {
        if (indices.isEmpty()) {
            return indices;
        }
        List<Integer> added = new ArrayList<>();
        for (int idx : indices) {
            if (!before.contains(idx)) {
                added.add(idx);
            }
        }
        return added;
    }

    private static ConditionMyCleanup conditionMyCleanupSince(EmitterContext ctx, int scopeIndex, Set<Integer> before) {
        if (scopeIndex < 0) {
            return ConditionMyCleanup.empty();
        }

        List<Integer> scalarIndices = indicesAddedSince(
                withoutCaptured(ctx, ctx.symbolTable.getMyScalarIndicesInScope(scopeIndex)), before);
        List<Integer> hashIndices = indicesAddedSince(
                withoutCaptured(ctx, ctx.symbolTable.getMyHashIndicesInScope(scopeIndex)), before);
        List<Integer> arrayIndices = indicesAddedSince(
                withoutCaptured(ctx, ctx.symbolTable.getMyArrayIndicesInScope(scopeIndex)), before);
        List<Integer> allIndices = indicesAddedSince(
                withoutCaptured(ctx, ctx.symbolTable.getMyVariableIndicesInScope(scopeIndex)), before);

        return new ConditionMyCleanup(scalarIndices, hashIndices, arrayIndices, allIndices);
    }

    private static void emitConditionMyCleanup(EmitterContext ctx, ConditionMyCleanup cleanup) {
        if (cleanup.isEmpty()) {
            return;
        }

        for (int idx : cleanup.scalarIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "scopeExitCleanup",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                    false);
        }
        for (int idx : cleanup.hashIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitLdcInsn(idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "scopeExitCleanupHash",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                    false);
        }
        for (int idx : cleanup.arrayIndices) {
            ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitLdcInsn(idx);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "scopeExitCleanupArray",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)V",
                    false);
        }

        if (ctx.javaClassInfo.cleanupNeeded) {
            for (int idx : cleanup.allIndices) {
                ctx.mv.visitVarInsn(Opcodes.ALOAD, idx);
                ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MyVarCleanupStack",
                        "unregister",
                        "(Ljava/lang/Object;)V",
                        false);
            }
        }
        for (int idx : cleanup.allIndices) {
            ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            ctx.mv.visitVarInsn(Opcodes.ASTORE, idx);
        }
        ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/MortalList",
                "flushAboveMark",
                "()V",
                false);
    }

    private static final class ConditionMyCleanup {
        private static final ConditionMyCleanup EMPTY = new ConditionMyCleanup(
                List.of(), List.of(), List.of(), List.of());

        final List<Integer> scalarIndices;
        final List<Integer> hashIndices;
        final List<Integer> arrayIndices;
        final List<Integer> allIndices;

        ConditionMyCleanup(List<Integer> scalarIndices, List<Integer> hashIndices,
                           List<Integer> arrayIndices, List<Integer> allIndices) {
            this.scalarIndices = scalarIndices;
            this.hashIndices = hashIndices;
            this.arrayIndices = arrayIndices;
            this.allIndices = allIndices;
        }

        static ConditionMyCleanup empty() {
            return EMPTY;
        }

        boolean isEmpty() {
            return allIndices.isEmpty();
        }
    }

    static java.util.List<Integer> withoutCaptured(EmitterContext ctx, java.util.List<Integer> indices) {
        if (indices.isEmpty() || ctx.javaClassInfo.capturedVariableIndices.isEmpty()) {
            return indices;
        }
        java.util.List<Integer> filtered = new java.util.ArrayList<>(indices.size());
        for (int idx : indices) {
            if (!ctx.javaClassInfo.isCapturedVariableIndex(idx)) {
                filtered.add(idx);
            }
        }
        return filtered;
    }

    static java.util.List<Integer> withoutIntegerOnlyScalars(
            EmitterContext ctx, java.util.List<Integer> indices,
            java.util.Map<Integer, String> scalarNames) {
        java.util.Set<String> integerOnly = ctx.javaClassInfo.integerOnlyLexicalNames;
        if (indices.isEmpty() || integerOnly.isEmpty()) return indices;
        java.util.List<Integer> filtered = new java.util.ArrayList<>(indices.size());
        for (int idx : indices) {
            String scalarName = scalarNames.get(idx);
            String lexicalName = scalarName != null && scalarName.startsWith("$")
                    ? scalarName.substring(1) : null;
            if (lexicalName == null || !integerOnly.contains(lexicalName)) filtered.add(idx);
        }
        return filtered;
    }

    /**
     * Emits bytecode to check for pending signals (like SIGALRM from alarm()).
     * This is a lightweight check - just a volatile boolean read if no signals are pending.
     * Should be called at safe execution points like loop entries.
     *
     * @param mv The MethodVisitor to emit bytecode to.
     */
    public static void emitSignalCheck(MethodVisitor mv) {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/PerlSignalQueue",
                "checkPendingSignals",
                "()V",
                false);
    }

    /**
     * Emits bytecode for an if statement, including support for 'unless'.
     * Performs dead code elimination when the condition is a compile-time constant.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The if node representing the if statement.
     */
    public static void emitIf(EmitterVisitor emitterVisitor, IfNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("IF start: " + node.operator);

        // Try to evaluate the condition at compile time for dead code elimination
        String currentPackage = emitterVisitor.ctx.symbolTable.getCurrentPackage();
        Boolean constantValue = constantIfConditionValue(node, currentPackage);

        // If we have a constant condition, we can eliminate dead code
        if (constantValue != null) {
            if (CompilerOptions.DEBUG_ENABLED) {
                emitterVisitor.ctx.logDebug("IF constant folding: condition is " + constantValue);
            }

            if (constantValue) {
                // Condition is constant true - emit only the then branch
                // Still need to set up scope and labels for potential nested constructs
                List<String> branchLabels = new ArrayList<>();
                EmitBlock.collectIfChainLabels(node, branchLabels);
                int branchLabelsPushed = EmitBlock.pushNewGotoLabels(emitterVisitor.ctx.javaClassInfo, branchLabels);

                int scopeIndex = emitterVisitor.ctx.symbolTable.enterScope();
                node.thenBranch.accept(branchVisitor(emitterVisitor, node.thenBranch));
                emitConditionalScopeExit(emitterVisitor.ctx, scopeIndex);
                emitterVisitor.ctx.symbolTable.exitScope(scopeIndex);

                for (int i = 0; i < branchLabelsPushed; i++) {
                    emitterVisitor.ctx.javaClassInfo.popGotoLabels();
                }
            } else {
                // Condition is constant false - emit only the else branch
                if (node.elseBranch != null) {
                    List<String> branchLabels = new ArrayList<>();
                    EmitBlock.collectIfChainLabels(node, branchLabels);
                    int branchLabelsPushed = EmitBlock.pushNewGotoLabels(emitterVisitor.ctx.javaClassInfo, branchLabels);

                    int scopeIndex = emitterVisitor.ctx.symbolTable.enterScope();
                    node.elseBranch.accept(branchVisitor(emitterVisitor, node.elseBranch));
                    emitConditionalScopeExit(emitterVisitor.ctx, scopeIndex);
                    emitterVisitor.ctx.symbolTable.exitScope(scopeIndex);

                    for (int i = 0; i < branchLabelsPushed; i++) {
                        emitterVisitor.ctx.javaClassInfo.popGotoLabels();
                    }
                } else {
                    // No else branch - Perl returns the condition value when
                    // no branch is taken.
                    if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                        node.condition.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                    }
                }
            }

            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("IF end (constant folded)");
            return;
        }

        // Non-constant condition - emit normal if/else code
        List<String> branchLabels = new ArrayList<>();
        EmitBlock.collectIfChainLabels(node, branchLabels);
        int branchLabelsPushed = EmitBlock.pushNewGotoLabels(emitterVisitor.ctx.javaClassInfo, branchLabels);
        List<GotoLabels> pendingBranchLabels =
                EmitBlock.markPendingEntry(emitterVisitor.ctx.javaClassInfo, branchLabelsPushed);

        // Enter a new scope in the symbol table
        int scopeIndex = emitterVisitor.ctx.symbolTable.enterScope();

        // Create labels for the else and end branches
        Label elseLabel = new Label();
        Label endLabel = new Label();

        // When there's no else branch and we need a result value, DUP the condition
        // so the condition value is returned when no branch is taken (Perl semantics).
        boolean needConditionValue = (node.elseBranch == null && emitterVisitor.ctx.contextType != RuntimeContextType.VOID);

        // An elsif is an else-branch AST child rather than an EmitBlock statement,
        // so publish its own COP while compiling its condition. This prevents a
        // call in a chained elsif condition from inheriting the previous branch's
        // line.
        int savedConditionStatementToken = emitterVisitor.ctx.javaClassInfo.statementTokenIndex;
        Object annotatedStatementStart = node.getAnnotation("statementStartIndex");
        if (annotatedStatementStart instanceof Integer token && token > 0) {
            emitterVisitor.ctx.javaClassInfo.statementTokenIndex = token;
        }
        // Visit the condition node in scalar context
        int conditionLocalLevel = -1;
        if (FindDeclarationVisitor.containsLocalOrDefer(node.condition)) {
            conditionLocalLevel = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD,
                    emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "getLocalLevel",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)I", false);
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ISTORE, conditionLocalLevel);
        }
        BooleanCallContext.markDirectCall(node.condition);
        node.condition.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        emitterVisitor.ctx.javaClassInfo.statementTokenIndex = savedConditionStatementToken;

        if (needConditionValue) {
            emitterVisitor.ctx.mv.visitInsn(Opcodes.DUP);
        }

        // Convert the result to a boolean
        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                EmitOperator.booleanConversionMethod(emitterVisitor, "getBoolean"), "()Z", false);

        // A local used as an if condition is scoped to the condition
        // expression, not to either branch of the if statement.
        if (conditionLocalLevel != -1) {
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD,
                    emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ILOAD, conditionLocalLevel);
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "popToLocalLevel",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;I)V", false);
        }

        // Jump to the else label if the condition is false
        emitterVisitor.ctx.mv.visitJumpInsn(node.operator.equals("unless") ? Opcodes.IFNE : Opcodes.IFEQ, elseLabel);

        // Visit the then branch (condition was true for if, false for unless)
        if (needConditionValue) {
            emitterVisitor.ctx.mv.visitInsn(Opcodes.POP); // discard DUPed condition value
        }
        EmitBlock.releasePendingEntry(pendingBranchLabels, node.thenBranch);
        node.thenBranch.accept(branchVisitor(emitterVisitor, node.thenBranch));

        // Jump to the end label after executing the then branch
        emitterVisitor.ctx.mv.visitJumpInsn(Opcodes.GOTO, endLabel);

        // Visit the else label
        emitterVisitor.ctx.mv.visitLabel(elseLabel);

        // Visit the else branch if it exists
        if (node.elseBranch != null) {
            EmitBlock.releasePendingEntry(pendingBranchLabels, node.elseBranch);
            node.elseBranch.accept(branchVisitor(emitterVisitor, node.elseBranch));
        } else if (!needConditionValue) {
            // VOID context, no value needed on stack
        }
        // else: needConditionValue is true, DUPed condition value is already on stack

        // Visit the end label
        emitterVisitor.ctx.mv.visitLabel(endLabel);

        // Exit the scope in the symbol table
        emitConditionalScopeExit(emitterVisitor.ctx, scopeIndex);
        emitterVisitor.ctx.symbolTable.exitScope(scopeIndex);

        for (int i = 0; i < branchLabelsPushed; i++) {
            emitterVisitor.ctx.javaClassInfo.popGotoLabels();
        }

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("IF end");
    }

    /** The conditional's result must own returned references before its lexicals end. */
    private static void emitConditionalScopeExit(EmitterContext ctx, int scopeIndex) {
        if (ctx.contextType != RuntimeContextType.VOID
                && !ctx.symbolTable.getMyVariableIndicesInScope(scopeIndex).isEmpty()) {
            if (ctx.contextType == RuntimeContextType.RUNTIME) {
                ctx.mv.visitVarInsn(Opcodes.ILOAD, 2);
            } else {
                ctx.mv.visitLdcInsn(ctx.contextType);
            }
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode", "prepareScopeResult",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                    false);
            // Native magic cleanup can flush its own releases. Keep result
            // owners below this mark until the caller receives the expression.
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList", "pushMark", "()V", false);
            emitScopeExitNullStores(ctx, scopeIndex, false);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList", "popAndFlush", "()V", false);
            return;
        }
        emitScopeExitNullStores(ctx, scopeIndex, ctx.contextType == RuntimeContextType.VOID);
    }

    /** Return the branch that emitIf will retain, or null when both branches remain dynamic. */
    static Boolean constantIfConditionValue(IfNode node, String currentPackage) {
        Boolean constantValue = ConstantFoldingVisitor.getConstantConditionValue(
                node.condition, currentPackage);

        // Localization in a condition has expression scope. Keep such
        // conditions on the normal emission path so the temporary dynamic
        // binding can be torn down immediately after boolean conversion.
        if (FindDeclarationVisitor.containsLocalOrDefer(node.condition)) {
            constantValue = null;
        }

        if (constantValue != null && "unless".equals(node.operator)) {
            constantValue = !constantValue;
        }
        return constantValue;
    }

    private static EmitterVisitor branchVisitor(EmitterVisitor emitterVisitor, Node branch) {
        // A final if in a subroutine runs in RUNTIME context. Its ordinary
        // branches must retain that context, but a branch ending in a nested
        // bare block needs scalar context so the nested block produces the
        // enclosing subroutine's return value. Map/grep callbacks retain the
        // context chosen by their operator even through nested bare blocks.
        if (emitterVisitor.ctx.contextType == RuntimeContextType.RUNTIME
                && !emitterVisitor.ctx.javaClassInfo.isMapGrepBlock
                && isNestedBareBlock(branch)) {
            return emitterVisitor.with(RuntimeContextType.SCALAR);
        }
        return emitterVisitor;
    }

    private static boolean isNestedBareBlock(Node branch) {
        if (!(branch instanceof BlockNode block) || block.elements.isEmpty()) {
            return false;
        }
        Node finalNode = block.elements.getLast();
        return finalNode instanceof For3Node nested
                && nested.isSimpleBlock
                && nested.labelName == null;
    }

    /**
     * Emits bytecode for a for-loop with initialization, condition, and increment (C-style for loop).
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The for-loop node representing the loop.
     */
    public static void emitFor3(EmitterVisitor emitterVisitor, For3Node node) {
        if (node.isDoWhile) {
            emitDoWhile(emitterVisitor, node);
        } else {
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR3 start");
            MethodVisitor mv = emitterVisitor.ctx.mv;

            EmitterVisitor voidVisitor = emitterVisitor.with(RuntimeContextType.VOID); // some parts have context VOID

            // Enter a new scope in the symbol table
            int scopeIndex = -1;
            if (node.useNewScope) {
                scopeIndex = emitterVisitor.ctx.symbolTable.enterScope();
            }

            // Create labels for the start of the loop and the end of the loop
            Label startLabel = new Label();
            Label endLabel = new Label();
            Label continueLabel = new Label();

            int regexStateLocal = -1;
            if (!node.isSimpleBlock && node.useNewScope && RegexUsageDetector.containsRegexOperation(node)) {
                regexStateLocal = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RegexState");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RegexState", "<init>", "()V", false);
                mv.visitVarInsn(Opcodes.ASTORE, regexStateLocal);
                if (node.body != null) {
                    node.body.setAnnotation("skipRegexSaveRestore", true);
                }
            }

            // Visit the initialization node (executed once at the start)
            if (node.initialization != null) {
                node.initialization.accept(voidVisitor);
            }

            // Set up local variable cleanup for the loop/block scope.
            // This ensures that `local` variables are restored when exiting via `last`,
            // which jumps to endLabel and bypasses the body block's own localTeardown.
            // This mirrors EmitForeach.emitFor1() which has an outer localSetup/localTeardown
            // wrapping the loop body with teardown AFTER the loopEnd label.
            Local.localRecord for3LocalRecord = Local.localSetup(emitterVisitor.ctx, node, mv, true);

            // For while/for loops in non-void context, allocate a register to save
            // the condition value so the false condition is returned on normal exit.
            boolean needWhileConditionResult = !node.isSimpleBlock
                    && node.condition != null
                    && emitterVisitor.ctx.contextType != RuntimeContextType.VOID;
            int conditionResultReg = -1;
            if (needWhileConditionResult) {
                conditionResultReg = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                EmitOperator.emitUndef(mv);
                mv.visitVarInsn(Opcodes.ASTORE, conditionResultReg);
            }

            // Visit the start label (this is where the loop condition and body are)
            mv.visitLabel(startLabel);

            // Check for pending signals (alarm, etc.) at loop entry
            emitSignalCheck(mv);

            ConditionMyCleanup conditionMyCleanup = ConditionMyCleanup.empty();

            // Visit the condition node in scalar context
            if (node.condition != null) {
                Set<Integer> conditionMyBefore = node.useNewScope
                        ? myVariableIndexSet(emitterVisitor.ctx, scopeIndex)
                        : Set.of();
                node.condition.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                if (node.useNewScope) {
                    conditionMyCleanup = conditionMyCleanupSince(emitterVisitor.ctx, scopeIndex, conditionMyBefore);
                }

                if (needWhileConditionResult) {
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitVarInsn(Opcodes.ASTORE, conditionResultReg);
                }

                // Convert the result to a boolean
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                        EmitOperator.booleanConversionMethod(emitterVisitor, "getBoolean"), "()Z", false);

                // Jump to the end label if the condition is false (exit the loop)
                mv.visitJumpInsn(Opcodes.IFEQ, endLabel);

                if (needWhileConditionResult) {
                    // Clear register to undef so 'last' returns undef, not condition value
                    EmitOperator.emitUndef(mv);
                    mv.visitVarInsn(Opcodes.ASTORE, conditionResultReg);
                }
            }

            // Add redo label
            Label redoLabel = new Label();
            mv.visitLabel(redoLabel);

            // For simple blocks (bare blocks like { ... }) in non-void context,
            // use register spilling to capture the result: allocate a local variable,
            // tell the block to store its last element's value there, then load it after endLabel.
            // This ensures consistent stack state across all code paths (including last/next jumps).
            // Apply for SCALAR/LIST/LVALUE/RUNTIME contexts - bare blocks always return their value in Perl.
            // Note: Only apply to UNLABELED bare blocks. Labeled blocks like TODO: { ... } should
            // not return their value (this would break Test::More's TODO handling).
            boolean needsReturnValue = node.isSimpleBlock
                    && node.labelName == null  // Only bare blocks, not labeled blocks
                    && (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR
                        || emitterVisitor.ctx.contextType == RuntimeContextType.LIST
                        || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE
                        || emitterVisitor.ctx.contextType == RuntimeContextType.RUNTIME);
            int resultReg = -1;
            int nonLocalLastResultSlot = -1;

            if (node.useNewScope) {
                // Register next/redo/last labels
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR3 label: " + node.labelName);
                // A simple-block For3Node (isSimpleBlock=true) is used to model bare/labeled
                // blocks like `{ ... }` and `LABEL: { ... }` (including `... } continue { ... }`).
                // In Perl, blocks (labeled or not) are valid targets for unlabeled last/next/redo.
                // They act as loops that execute once. SKIP: { last SKIP; } patterns use labeled
                // last, so making labeled blocks targetable by unlabeled last is safe.
                emitterVisitor.ctx.javaClassInfo.pushLoopLabels(
                        node.labelName,
                        continueLabel,
                        redoLabel,
                        endLabel,
                        RuntimeContextType.VOID,
                        true,
                        true);
                LoopLabels loopLabels = emitterVisitor.ctx.javaClassInfo.getInnermostLoopLabels();
                if (node.isSimpleBlock && node.labelName != null) {
                    // A matched non-local last must override the ordinary value
                    // produced by the block exit. Keep this separate so ordinary
                    // labeled-block completion keeps its existing behavior.
                    nonLocalLastResultSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    mv.visitInsn(Opcodes.ACONST_NULL);
                    mv.visitVarInsn(Opcodes.ASTORE, nonLocalLastResultSlot);
                    loopLabels.nonLocalLastResultSlot = nonLocalLastResultSlot;
                }
                loopLabels.regexStateRestoreLocal = regexStateLocal;
                loopLabels.cleanupScopeIndex = scopeIndex + 1;
                loopLabels.lastCleanupScopeIndex = scopeIndex + 1;
                loopLabels.dynamicLocalLevelSlot = Local.saveLocalLevel(emitterVisitor.ctx, mv);
                loopLabels.cleanupMarkSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MyVarCleanupStack",
                        "pushMark", "()I", false);
                mv.visitVarInsn(Opcodes.ISTORE, loopLabels.cleanupMarkSlot);

                // Visit the loop body
                if (needsReturnValue) {
                    // Allocate a local variable for the result
                    resultReg = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    loopLabels.resultRegisterSlot = resultReg;
                    loopLabels.resultRegisterContext = emitterVisitor.ctx.contextType;
                    // Initialize it to undef (in case last/next is called before last statement)
                    EmitOperator.emitUndef(mv);
                    mv.visitVarInsn(Opcodes.ASTORE, resultReg);
                    // Tell the block to store its last element's value in this register
                    node.body.setAnnotation("resultRegister", resultReg);
                    node.body.setAnnotation("resultRegisterContext", emitterVisitor.ctx.contextType);
                    // Visit body in VOID context (consistent stack state)
                    node.body.accept(voidVisitor);
                    // NOTE: Don't load the result here! We load it after endLabel so that
                    // all paths (normal, last, next) converge with empty stack, then load.
                } else {
                    node.body.accept(voidVisitor);
                }

            } else {
                // Within a `while` modifier, next/redo/last labels are not active
                // Visit the loop body
                node.body.accept(voidVisitor);
            }

            // Add continue label
            mv.visitLabel(continueLabel);

            if (!node.isSimpleBlock) {
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "flushStatementBoundary", "()V", false);
            }

            // Execute continue block if it exists
            if (node.continueBlock != null) {
                node.continueBlock.accept(voidVisitor);
            }

            if (node.useNewScope) {
                // Cleanup loop labels
                // The labels are also active inside the continue block
                emitterVisitor.ctx.javaClassInfo.popLoopLabels();
            }

            // Visit the increment node (executed after the loop body)
            if (node.increment != null) {
                node.increment.accept(voidVisitor);
            }

            if (!node.isSimpleBlock) {
                emitConditionMyCleanup(emitterVisitor.ctx, conditionMyCleanup);
                // Jump back to the start label to continue the loop
                mv.visitJumpInsn(Opcodes.GOTO, startLabel);
            }

            // Visit the end label (this is where the loop ends)
            mv.visitLabel(endLabel);

            if (regexStateLocal >= 0) {
                mv.visitVarInsn(Opcodes.ALOAD, regexStateLocal);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RegexState", "restore", "()V", false);
            }

            // Restore local variables that were saved before the loop/block.
            // This catches `last` exits which bypass the body block's own localTeardown.
            Local.localTeardown(for3LocalRecord, mv,
                    emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);

            // Exit the scope in the symbol table
            if (node.useNewScope) {
                emitScopeExitNullStores(emitterVisitor.ctx, scopeIndex,
                        !(node.isSimpleBlock && needsReturnValue));
                emitterVisitor.ctx.symbolTable.exitScope(scopeIndex);
            }

            // If the context is not VOID, push a value to the stack
            // For simple blocks with resultReg, load the captured result
            // For while/for loops with conditionResultReg, load the condition value
            // Otherwise, push undef
            if (needsReturnValue && resultReg >= 0) {
                // Load the result from the register (all paths converge here with empty stack)
                mv.visitVarInsn(Opcodes.ALOAD, resultReg);
            } else if (needWhileConditionResult && conditionResultReg >= 0) {
                // Load the false condition value (or undef if 'last' was used)
                mv.visitVarInsn(Opcodes.ALOAD, conditionResultReg);
            } else if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                if (nonLocalLastResultSlot >= 0) {
                    Label ordinaryBlockResult = new Label();
                    Label blockResultReady = new Label();
                    mv.visitVarInsn(Opcodes.ALOAD, nonLocalLastResultSlot);
                    mv.visitJumpInsn(Opcodes.IFNULL, ordinaryBlockResult);
                    mv.visitVarInsn(Opcodes.ALOAD, nonLocalLastResultSlot);
                    mv.visitJumpInsn(Opcodes.GOTO, blockResultReady);
                    mv.visitLabel(ordinaryBlockResult);
                    EmitOperator.emitUndef(mv);
                    mv.visitLabel(blockResultReady);
                } else {
                    EmitOperator.emitUndef(emitterVisitor.ctx.mv);
                }
            }

            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR end");
        }
    }

    /**
     * Emits bytecode for a do-while loop.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The for-loop node representing the do-while loop.
     */
    static void emitDoWhile(EmitterVisitor emitterVisitor, For3Node node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("DO-WHILE start");
        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Perl's do-while body and trailing condition share match variables
        // with the surrounding scope. Unlike a while/for loop, a successful
        // match in the condition remains visible after the loop.
        if (node.body != null) {
            node.body.setAnnotation("skipRegexSaveRestore", true);
        }

        // Enter a new scope in the symbol table
        int scopeIndex = emitterVisitor.ctx.symbolTable.enterScope();

        // Create labels
        Label startLabel = new Label();
        Label continueLabel = new Label();
        Label endLabel = new Label();
        Label redoLabel = new Label();

        // Register loop labels as pseudo-loop (isTrueLoop = false)
        // This allows us to throw proper compile errors for last/next/redo in do-while
        emitterVisitor.ctx.javaClassInfo.pushLoopLabels(
                node.labelName,
                continueLabel,
                redoLabel,
                endLabel,
                RuntimeContextType.VOID,
                false); // isTrueLoop = false (do-while is not a true loop)

        // Start of the loop body
        mv.visitLabel(redoLabel);
        mv.visitLabel(startLabel);

        // Check for pending signals (alarm, etc.) at loop entry
        emitSignalCheck(mv);

        // Visit the loop body
        node.body.accept(emitterVisitor.with(RuntimeContextType.VOID));

        // Check RuntimeControlFlowRegistry for non-local control flow
        // Use the loop labels we created earlier (don't look them up)
        LoopLabels loopLabels = new LoopLabels(
                node.labelName,
                continueLabel,
                redoLabel,
                endLabel,
                RuntimeContextType.VOID,
                false);
        emitRegistryCheck(mv, loopLabels, redoLabel, continueLabel, endLabel);

        // Continue label (for next iteration)
        mv.visitLabel(continueLabel);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/MortalList",
                "flushStatementBoundary", "()V", false);

        // Check if condition is a compile-time constant (e.g., "do {} until TRUE_CONST")
        String currentPackage = emitterVisitor.ctx.symbolTable.getCurrentPackage();
        Boolean constantCondition = ConstantFoldingVisitor.getConstantConditionValue(node.condition, currentPackage);

        if (constantCondition != null) {
            if (constantCondition) {
                // Condition is constant true — infinite loop, jump back unconditionally
                mv.visitJumpInsn(Opcodes.GOTO, startLabel);
            }
            // else: condition is constant false — don't jump back, body runs exactly once
        } else {
            // Non-constant condition — emit normal runtime evaluation
            node.condition.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                    EmitOperator.booleanConversionMethod(emitterVisitor, "getBoolean"), "()Z", false);
            mv.visitJumpInsn(Opcodes.IFNE, startLabel);
        }

        // End of loop
        mv.visitLabel(endLabel);

        // Pop loop labels
        emitterVisitor.ctx.javaClassInfo.popLoopLabels();

        // Exit the scope in the symbol table
        emitScopeExitNullStores(emitterVisitor.ctx, scopeIndex, true);
        emitterVisitor.ctx.symbolTable.exitScope(scopeIndex);

        // If the context is not VOID, push "undef" to the stack
        if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
            EmitOperator.emitUndef(emitterVisitor.ctx.mv);
        }

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("DO-WHILE end");
    }

    public static void emitTryCatch(EmitterVisitor emitterVisitor, TryNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("emitTryCatch start");

        MethodVisitor mv = emitterVisitor.ctx.mv;

        // `try` localizes $@ independently of ordinary eval.  The catch
        // parameter receives the thrown value, while code in catch sees an
        // empty $@ and the caller's value is restored after finally.
        int errorLocalLevel = Local.saveLocalLevel(emitterVisitor.ctx, mv);
        mv.visitLdcInsn("main::@");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/GlobalRuntimeScalar",
                "makeLocal",
                "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);
        mv.visitInsn(Opcodes.POP);

        // To keep ASM frame computation stable, ensure try/catch paths merge into finally
        // with identical operand stack state. We do this by storing the result of the
        // try or catch block into a temporary local slot and reloading it after finally.
        int resultSlot = -1;
        if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
            resultSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            EmitOperator.emitUndef(mv);
            mv.visitVarInsn(Opcodes.ASTORE, resultSlot);
        }

        JavaClassInfo.TryFinallyContext tryFinallyContext = null;
        if (node.finallyBlock != null) {
            int returnValueSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            int returnPendingSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            int transferTargetSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ISTORE, returnPendingSlot);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ISTORE, transferTargetSlot);
            Set<String> internalLabels = new HashSet<>(EmitBlock.collectLabels(node.tryBlock));
            for (var clause : node.catchClauses) {
                internalLabels.addAll(EmitBlock.collectLabels(clause.catchBlock));
            }
            tryFinallyContext = new JavaClassInfo.TryFinallyContext(
                    null, returnValueSlot, returnPendingSlot, transferTargetSlot,
                    internalLabels,
                    new HashSet<>(emitterVisitor.ctx.javaClassInfo.loopLabelStack),
                    new ArrayList<>(),
                    emitterVisitor.ctx.javaClassInfo.activeTryFinallyContext);
        }

        // Labels for try-catch-finally
        Label tryStart = new Label();
        Label tryEnd = new Label();
        Label catchBlock = new Label();
        Label finallyStart = new Label();
        Label finallyEnd = new Label();

        if (tryFinallyContext != null) {
            tryFinallyContext = new JavaClassInfo.TryFinallyContext(
                    finallyStart, tryFinallyContext.returnValueSlot,
                    tryFinallyContext.returnPendingSlot, tryFinallyContext.transferTargetSlot,
                    tryFinallyContext.internalLabels, tryFinallyContext.loopsAtEntry,
                    tryFinallyContext.transfers, tryFinallyContext.parent);
            emitterVisitor.ctx.javaClassInfo.activeTryFinallyContext = tryFinallyContext;
        }

        int jvmFrameDepthSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "jvmFrameDepth",
                "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, jvmFrameDepthSlot);

        int exceptionSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        int caughtValueSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, caughtValueSlot);
        boolean needsUnmatchedRethrow = node.catchClauses.isEmpty()
                || node.catchClauses.stream()
                .anyMatch(clause -> clause.filterExpression != null);
        int unmatchedExceptionSlot = needsUnmatchedRethrow
                ? emitterVisitor.ctx.symbolTable.allocateLocalVariable() : -1;
        if (unmatchedExceptionSlot >= 0) {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, unmatchedExceptionSlot);
        }

        // Define the try-catch block before visiting labels for maximum ASM compatibility
        mv.visitTryCatchBlock(tryStart, tryEnd, catchBlock, "java/lang/Throwable");

        // Start of try block
        mv.visitLabel(tryStart);
        final int tryRangeOuter = emitterVisitor.ctx.javaClassInfo.enterProtectedRange();
        node.tryBlock.accept(emitterVisitor);
        if (resultSlot >= 0) {
            mv.visitVarInsn(Opcodes.ASTORE, resultSlot);
        }
        emitterVisitor.ctx.javaClassInfo.exitProtectedRange(tryRangeOuter);
        mv.visitLabel(tryEnd);

        // Jump to finally block if try completes without exception
        mv.visitJumpInsn(Opcodes.GOTO, finallyStart);

        // Exception handler
        mv.visitLabel(catchBlock);
        mv.visitVarInsn(Opcodes.ASTORE, exceptionSlot);

        mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
        mv.visitVarInsn(Opcodes.ILOAD, jvmFrameDepthSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "unwindJvmFramesToDepth",
                "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;I)V", false);

        // Preserve the exception payload while ordered filters select a clause.
        mv.visitVarInsn(Opcodes.ALOAD, exceptionSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/ErrorMessageUtil",
                "exceptionValue",
                "(Ljava/lang/Throwable;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        mv.visitVarInsn(Opcodes.ASTORE, caughtValueSlot);

        boolean lastClauseCanFallThrough = false;
        for (int clauseIndex = 0; clauseIndex < node.catchClauses.size(); clauseIndex++) {
            var clause = node.catchClauses.get(clauseIndex);
            Label nextClause = new Label();
            Label cleanup = new Label();
            int matchSlot = clause.filterExpression != null
                    ? emitterVisitor.ctx.symbolTable.allocateLocalVariable() : -1;
            int catchScopeIndex = clause.catchParameter != null
                    ? emitterVisitor.ctx.symbolTable.enterScope() : -1;
            if (clause.catchParameter != null) {
                    // Bind the exception before evaluating the filter.
                    mv.visitVarInsn(Opcodes.ALOAD, caughtValueSlot);
                    OperatorNode catchParameter = new OperatorNode(
                            "my", clause.catchParameter, clause.tokenIndex);
                    catchParameter.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                    mv.visitInsn(Opcodes.SWAP);
                    mv.visitMethodInsn(
                            Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "set",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                    mv.visitInsn(Opcodes.POP);

                    mv.visitLdcInsn("main::@");
                    mv.visitLdcInsn("");
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "setGlobalVariable",
                            "(Ljava/lang/String;Ljava/lang/String;)V", false);
            } else {
                    mv.visitLdcInsn("main::@");
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "getGlobalVariable",
                            "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                    mv.visitVarInsn(Opcodes.ALOAD, caughtValueSlot);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "set",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                    mv.visitInsn(Opcodes.POP);
            }

            if (clause.filterExpression != null) {
                clause.filterExpression.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                        EmitOperator.booleanConversionMethod(emitterVisitor, "getBoolean"),
                        "()Z", false);
                mv.visitVarInsn(Opcodes.ISTORE, matchSlot);
                mv.visitVarInsn(Opcodes.ILOAD, matchSlot);
                mv.visitJumpInsn(Opcodes.IFEQ, cleanup);
            }

            clause.catchBlock.accept(emitterVisitor);
            if (resultSlot >= 0) mv.visitVarInsn(Opcodes.ASTORE, resultSlot);
            mv.visitLabel(cleanup);
            if (catchScopeIndex >= 0) {
                emitScopeExitNullStores(emitterVisitor.ctx, catchScopeIndex, true);
                emitterVisitor.ctx.symbolTable.exitScope(catchScopeIndex);
            }

            if (clause.filterExpression != null) {
                mv.visitVarInsn(Opcodes.ILOAD, matchSlot);
                mv.visitJumpInsn(Opcodes.IFEQ, nextClause);
                mv.visitJumpInsn(Opcodes.GOTO, finallyStart);
                mv.visitLabel(nextClause);
                lastClauseCanFallThrough = clauseIndex == node.catchClauses.size() - 1;
            } else {
                mv.visitJumpInsn(Opcodes.GOTO, finallyStart);
                lastClauseCanFallThrough = false;
                break;
            }
        }

        if (node.catchClauses.isEmpty()) {
            mv.visitVarInsn(Opcodes.ALOAD, exceptionSlot);
            mv.visitVarInsn(Opcodes.ASTORE, unmatchedExceptionSlot);
            mv.visitJumpInsn(Opcodes.GOTO, finallyStart);
        } else if (lastClauseCanFallThrough) {
            mv.visitVarInsn(Opcodes.ALOAD, exceptionSlot);
            mv.visitVarInsn(Opcodes.ASTORE, unmatchedExceptionSlot);
            mv.visitJumpInsn(Opcodes.GOTO, finallyStart);
        }

        if (tryFinallyContext != null) {
            emitterVisitor.ctx.javaClassInfo.activeTryFinallyContext = tryFinallyContext.parent;
        }

        // Finally block
        mv.visitLabel(finallyStart);
        Label preserveCaughtValue = unmatchedExceptionSlot >= 0 ? new Label() : null;
        if (preserveCaughtValue != null) {
            mv.visitVarInsn(Opcodes.ALOAD, unmatchedExceptionSlot);
            mv.visitJumpInsn(Opcodes.IFNONNULL, preserveCaughtValue);
        }
        mv.visitVarInsn(Opcodes.ALOAD, caughtValueSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                "scopeExitCleanup",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, caughtValueSlot);
        if (preserveCaughtValue != null) {
            mv.visitLabel(preserveCaughtValue);
        }
        Label finallyBodyStart = node.finallyBlock != null ? new Label() : null;
        Label finallyBodyEnd = node.finallyBlock != null ? new Label() : null;
        Label finallyDieHandler = node.finallyBlock != null && unmatchedExceptionSlot >= 0
                ? new Label() : null;
        Label finallyBodyComplete = node.finallyBlock != null ? new Label() : null;
        if (finallyDieHandler != null) {
            mv.visitTryCatchBlock(finallyBodyStart, finallyBodyEnd, finallyDieHandler,
                    "org/perlonjava/runtime/runtimetypes/PerlDieException");
        }
        if (node.finallyBlock != null) {
            // Track the current finally body so local goto targets are allowed
            // while transfers out of finally remain compile-time errors.
            JavaClassInfo javaClassInfo = emitterVisitor.ctx.javaClassInfo;
            javaClassInfo.finallyBlockDepth++;
            if (javaClassInfo.finallyLabelScopes == null) javaClassInfo.finallyLabelScopes = new ArrayDeque<>();
            javaClassInfo.finallyLabelScopes.push(EmitBlock.collectLabels(node.finallyBlock));
            try {
                mv.visitLabel(finallyBodyStart);
                node.finallyBlock.accept(emitterVisitor.with(RuntimeContextType.VOID));
                mv.visitLabel(finallyBodyEnd);
            } finally {
                javaClassInfo.finallyLabelScopes.pop();
                javaClassInfo.finallyBlockDepth--;
            }
            if (finallyDieHandler != null) {
                mv.visitJumpInsn(Opcodes.GOTO, finallyBodyComplete);
                mv.visitLabel(finallyDieHandler);
                int finallyExceptionSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                mv.visitVarInsn(Opcodes.ASTORE, finallyExceptionSlot);
                Label rethrowFinallyException = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, unmatchedExceptionSlot);
                mv.visitJumpInsn(Opcodes.IFNULL, rethrowFinallyException);

                mv.visitVarInsn(Opcodes.ALOAD, finallyExceptionSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/ErrorMessageUtil",
                        "exceptionValue",
                        "(Ljava/lang/Throwable;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
                mv.visitFieldInsn(Opcodes.GETSTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                        "scalarEmptyString",
                        "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/operators/WarnDie",
                        "warn",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;"
                                + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)"
                                + "Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                        false);
                mv.visitInsn(Opcodes.POP);
                mv.visitJumpInsn(Opcodes.GOTO, finallyBodyComplete);

                mv.visitLabel(rethrowFinallyException);
                mv.visitVarInsn(Opcodes.ALOAD, finallyExceptionSlot);
                mv.visitInsn(Opcodes.ATHROW);
                mv.visitLabel(finallyBodyComplete);
            }
        }
        Local.localTeardown(errorLocalLevel, mv,
                emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
        mv.visitLabel(finallyEnd);

        if (tryFinallyContext != null) {
            Label normalCompletion = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, tryFinallyContext.returnPendingSlot);
            mv.visitJumpInsn(Opcodes.IFEQ, normalCompletion);
            mv.visitTypeInsn(Opcodes.NEW,
                    "org/perlonjava/runtime/runtimetypes/PerlNonLocalReturnException");
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, tryFinallyContext.returnValueSlot);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/PerlNonLocalReturnException",
                    "<init>", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V", false);
            mv.visitInsn(Opcodes.ATHROW);
            mv.visitLabel(normalCompletion);
            EmitControlFlow.emitTryFinallyTransferDispatch(emitterVisitor, tryFinallyContext);
        }

        if (unmatchedExceptionSlot >= 0) {
            Label noUnmatchedException = new Label();
            mv.visitVarInsn(Opcodes.ALOAD, unmatchedExceptionSlot);
            mv.visitJumpInsn(Opcodes.IFNULL, noUnmatchedException);
            mv.visitVarInsn(Opcodes.ALOAD, unmatchedExceptionSlot);
            mv.visitInsn(Opcodes.ATHROW);
            mv.visitLabel(noUnmatchedException);
        }

        if (resultSlot >= 0) {
            mv.visitVarInsn(Opcodes.ALOAD, resultSlot);
        }

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("emitTryCatch end");
    }

    /**
     * Emits bytecode for a defer statement.
     *
     * <p>A defer block is compiled as a closure (anonymous subroutine) that captures
     * the current lexical scope. At runtime, the closure is wrapped in a DeferBlock
     * and pushed onto the DynamicVariableManager stack. When the enclosing scope exits
     * (via popToLocalLevel in the finally block), the defer block's code is executed.</p>
     *
     * <p>The defer block captures the enclosing subroutine's {@code @_} at registration
     * time, so the block sees the same {@code @_} as the enclosing scope (per Perl semantics).</p>
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The defer node representing the defer statement.
     */
    public static void emitDefer(EmitterVisitor emitterVisitor, org.perlonjava.frontend.astnode.DeferNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("emitDefer start");

        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Compile the defer block as a closure (anonymous subroutine)
        // This captures lexical variables at the point where defer is encountered
        // The SubroutineNode compilation returns a RuntimeScalar (code reference)
        org.perlonjava.frontend.astnode.SubroutineNode closureNode =
            new org.perlonjava.frontend.astnode.SubroutineNode(
                null, null, null, node.block, false, node.tokenIndex);
        // Mark this subroutine as a defer block - control flow restrictions apply
        closureNode.setAnnotation("isDeferBlock", true);
        closureNode.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        // Stack: RuntimeScalar (the code reference)

        // Load the current @_ to capture it for the defer block
        // @_ is at local variable slot 1 in subroutines (declared as "our" in symbol table)
        // This ensures the defer block sees the same @_ as the enclosing scope
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        EmitVariable.materializeArguments(mv);
        // Stack: RuntimeScalar, RuntimeArray (@_)

        // Create a new DeferBlock with the code reference and captured @_
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/DeferBlock");
        mv.visitInsn(Opcodes.DUP_X2);
        mv.visitInsn(Opcodes.DUP_X2);
        mv.visitInsn(Opcodes.POP);
        // Stack: DeferBlock, DeferBlock, RuntimeScalar, RuntimeArray
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/DeferBlock",
                "<init>",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;)V",
                false);
        // Stack: DeferBlock

        // Push the DeferBlock onto the dynamic variable stack
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                "pushLocalVariable",
                "(Lorg/perlonjava/runtime/runtimetypes/DynamicState;)V",
                false);
        // Stack: empty

        // A defer statement used as the final statement of a value-producing
        // block contributes undef.  Keep the implicit subroutine return path
        // stack-balanced so scope-exit cleanup can spill and inspect it.
        if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
            EmitOperator.emitUndef(mv);
        }

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("emitDefer end");
    }

    /**
     * Emit bytecode to check RuntimeControlFlowRegistry and handle any registered control flow.
     * This is called after loop body execution to catch non-local control flow markers.
     *
     * @param mv         The MethodVisitor
     * @param loopLabels The current loop's labels
     * @param redoLabel  The redo target
     * @param nextLabel  The next/continue target
     * @param lastLabel  The last/exit target
     */
    private static void emitRegistryCheck(MethodVisitor mv, LoopLabels loopLabels,
                                          Label redoLabel, Label nextLabel, Label lastLabel) {
        // ULTRA-SIMPLE pattern to avoid ASM issues:
        // Call a single helper method that does ALL the checking and returns an action code

        String labelName = loopLabels.labelName;
        if (labelName != null) {
            mv.visitLdcInsn(labelName);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }

        // Call: int action = RuntimeControlFlowRegistry.checkLoopAndGetAction(String labelName)
        // Returns: 0=none, 1=last, 2=next, 3=redo
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowRegistry",
                "checkLoopAndGetAction",
                "(Ljava/lang/String;)I",
                false);

        // Use TABLESWITCH for clean bytecode.
        // IMPORTANT: action 0 means "no marker" and must *not* jump.
        Label noAction = new Label();
        mv.visitTableSwitchInsn(
                0,  // min (NONE)
                3,  // max (REDO)
                noAction,  // default
                noAction,  // 0: NONE
                lastLabel, // 1: LAST
                nextLabel, // 2: NEXT
                redoLabel  // 3: REDO
        );

        mv.visitLabel(noAction);
    }
}
