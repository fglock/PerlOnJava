package org.perlonjava.runtime.runtimetypes;

import java.util.ArrayList;
import java.util.IdentityHashMap;

/**
 * Runtime cleanup stack for my-variables when a Perl frame exits early.
 * <p>
 * Parallels the {@code local} mechanism (InterpreterState save/restore):
 * my-variables are registered at creation time, and cleaned up when an
 * exception or non-local control-flow return bypasses normal teardown via
 * {@link #unwindTo(int)}. On normal scope exit, existing
 * {@code scopeExitCleanup} bytecodes handle cleanup, and {@link #popMark(int)}
 * discards the registrations without cleanup.
 * <p>
 * This ensures DESTROY fires for blessed objects held in my-variables when
 * {@code die} propagates through a subroutine that lacks an enclosing
 * {@code eval} in the same frame.
 * <p>
 * No {@code blessedObjectExists} guard is used in {@link #pushMark()},
 * {@link #register(Object)}, or {@link #popMark(int)} because a my-variable
 * may be created (and registered) BEFORE the first {@code bless()} call in
 * the same subroutine. The per-call overhead is negligible: O(1) amortized
 * ArrayList operations per my-variable, inlined by HotSpot.
 * <p>
 * Thread model: single-threaded (matches MortalList).
 *
 * @see MortalList#evalExceptionScopeCleanup(Object)
 */
public class MyVarCleanupStack {

    private static ArrayList<Object> stack() {
        return PerlRuntime.current().executionState().myVarCleanupStack;
    }

    private static java.util.Map<Object, Integer> registeredCounts() {
        return PerlRuntime.current().executionState().registeredMyVarCounts;
    }

    /** True when the declaration scope for this lexical has not exited. */
    public static boolean isLive(Object var) {
        return isRegistered(var);
    }

    /**
     * True when {@code var} is currently registered as a lexical. Used by
     * lifecycle checks that need to distinguish an active lexical from a
     * stale Java reference. The identity-counted registration map keeps this
     * check O(1).
     */
    public static boolean isRegistered(Object var) {
        if (var == null) return false;
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        if (state.lastRegisteredMyVarQuery == var) {
            return state.lastRegisteredMyVarQueryResult;
        }
        boolean registered = state.registeredMyVarCounts.containsKey(var);
        // Cache positive hits only: their owning scope invalidates the cache
        // when it unregisters the lexical, and this avoids retaining transient
        // unregistered scalar cells in the runtime state.
        if (registered) {
            state.lastRegisteredMyVarQuery = var;
            state.lastRegisteredMyVarQueryResult = true;
        }
        return registered;
    }

    /** Acquire owners for active lexical cells that already hold a glob being blessed. */
    public static void retainBlessedGlobLexicals(RuntimeGlob glob, RuntimeScalar source) {
        java.util.Set<RuntimeScalar> visited = java.util.Collections.newSetFromMap(
                new IdentityHashMap<>());
        for (Object var : stack()) {
            if (!(var instanceof RuntimeScalar scalar)
                    || !visited.add(scalar)
                    || (scalar.type != RuntimeScalarType.GLOB
                        && scalar.type != RuntimeScalarType.GLOBREFERENCE)
                    || scalar.value != glob
                    || scalar.refCountOwned
                    || WeakRefRegistry.isweak(scalar)) {
                continue;
            }
            RuntimeScalar.acquireCountedOwnerForCurrentValue(
                    scalar, glob, scalar.countedOwnerKind(),
                    "ReferenceOperators.bless active glob lexical");
        }
        if (source == null || source.lexicalDisplayName == null) return;
        RuntimeCode activeCode = RuntimeCode.getActiveCodeAt(0);
        RuntimeBase lexical = RuntimeCode.findActiveLexical(
                activeCode, source.lexicalDisplayName);
        if (lexical instanceof RuntimeScalar scalar
                && scalar.value == glob
                && (scalar.type == RuntimeScalarType.GLOB
                    || scalar.type == RuntimeScalarType.GLOBREFERENCE)
                && !scalar.refCountOwned
                && !WeakRefRegistry.isweak(scalar)) {
            RuntimeScalar.acquireCountedOwnerForCurrentValue(
                    scalar, glob, scalar.countedOwnerKind(),
                    "ReferenceOperators.bless active named glob lexical");
        }
    }

    /**
     * Called at subroutine entry (in {@code RuntimeCode.apply()}).
     * Returns a mark position for later {@link #popMark(int)} or
     * {@link #unwindTo(int)}.
     *
     * @return mark position (always >= 0)
     */
    public static int pushMark() {
        return stack().size();
    }

    static int pushMark(ExecutionRuntimeState executionState) {
        return executionState.myVarCleanupStack.size();
    }

    /**
     * Called by emitted bytecode when a my-variable is created.
     * Registers the variable for potential exception cleanup.
     * <p>
     * Always registers unconditionally — the variable may later hold a
     * blessed reference even if no bless() has happened yet at the point
     * of the {@code my} declaration. The {@code scopeExitCleanup} methods
     * are idempotent, so double-cleanup (normal exit + exception) is safe.
     *
     * @param var the RuntimeScalar, RuntimeHash, or RuntimeArray object
     */
    public static void register(Object var) {
        stack().add(var);
        if (var != null) {
            registeredCounts().merge(var, 1, Integer::sum);
            PerlRuntime.current().executionState().lastRegisteredMyVarQuery = null;
        }
        if (var instanceof RuntimeScalar scalar) scalar.refreshUntrackedReferenceOwner();
        if (var instanceof RuntimeBase base) {
            RuntimeCode.noteMyVarRegistered(base);
        }
    }

    /**
     * Called by emitted bytecode at normal block scope exit AFTER
     * {@code scopeExitCleanup} has run. Removes the most recent entry
     * matching {@code var} (by object identity) so scope-exit and owner-slot
     * checks stop treating that lexical cell as live. Without this,
     * block-scoped my-variables stayed registered until the enclosing
     * subroutine returned.
     * <p>
     * Paired with {@link #register(Object)} — every register has a
     * matching unregister on normal exit, and a matching
     * {@link #unwindTo(int)} walk on exception exit.
     *
     * @param var the RuntimeScalar/Array/Hash previously registered
     */
    public static void unregister(Object var) {
        unregister(var, true);
    }

    /** Remove a registration after the exact named lexical owner was unbound. */
    public static void unregisterAfterActiveLexicalUnbind(Object var) {
        unregister(var, false);
    }

    private static void unregister(Object var, boolean releaseActiveOwner) {
        if (var == null) return;
        // Block-scoped my-vars pop in reverse declaration order, so
        // scan from the top of the stack for a fast amortized match.
        ArrayList<Object> stack = stack();
        for (int i = stack.size() - 1; i >= 0; i--) {
            if (stack.get(i) == var) {
                stack.remove(i);
                decRegisteredCount(var);
                if (var instanceof RuntimeBase base
                        && (base instanceof RuntimeArray || base instanceof RuntimeHash)
                        && !isRegistered(var)) {
                    // The scope cleanup normally clears this marker before
                    // unregistering. Keep the stack authoritative as well for
                    // callers that release a lexical slot directly.
                    base.localBindingExists = false;
                }
                if (releaseActiveOwner) {
                    releaseActiveAggregateOwnerAfterCleanup(var);
                } else if (var instanceof RuntimeBase base
                        && !MyVarCleanupStack.isRegistered(base)) {
                    RuntimeCode.releaseAllActiveLexicalOwners(base);
                    recheckProxyValueOwnersAfterLexicalRelease(base);
                }
                noteVarLeftScope(var);
                return;
            }
        }
    }

    /**
     * Replace the Java object backing a live lexical slot without ending the
     * lexical's Perl scope. The interpreter uses replace-on-assignment for
     * ordinary scalars, so leaving the old object on this stack would make
     * lifecycle checks observe the stale cell instead of the current slot.
     */
    public static void replace(Object oldVar, Object newVar) {
        if (oldVar == null || newVar == null || oldVar == newVar) return;
        ArrayList<Object> stack = stack();
        java.util.Map<Object, Integer> registeredCounts = registeredCounts();
        for (int i = stack.size() - 1; i >= 0; i--) {
            if (stack.get(i) == oldVar) {
                stack.set(i, newVar);
                decCount(registeredCounts, oldVar);
                registeredCounts.merge(newVar, 1, Integer::sum);
                PerlRuntime.current().executionState().lastRegisteredMyVarQuery = null;
                if (oldVar instanceof RuntimeScalar scalar) {
                    scalar.refreshUntrackedReferenceOwner();
                }
                if (newVar instanceof RuntimeScalar scalar) {
                    scalar.refreshUntrackedReferenceOwner();
                }
                return;
            }
        }
    }

    private static void decRegisteredCount(Object var) {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        decCount(state.registeredMyVarCounts, var);
        state.lastRegisteredMyVarQuery = null;
    }

    private static void decCount(java.util.Map<Object, Integer> counts, Object var) {
        Integer count = counts.get(var);
        if (count == null) return;
        if (count <= 1) counts.remove(var);
        else counts.put(var, count - 1);
    }

    private static void noteVarLeftScope(Object var) {
        if (var instanceof RuntimeScalar scalar) {
            PerlOwnerSlot valueOwner = scalar.untrackedReferenceOwnerSlot();
            RuntimeBase referent = valueOwner == null ? null : valueOwner.referent();
            scalar.finalizeUntrackedValueAfterScopeExit(referent);
        }
        if (var instanceof RuntimeBase base && WeakRefRegistry.hasWeakRefsTo(base)) {
            requestWeakCleanupAfterScopeExit(base);
        } else if (var instanceof RuntimeScalar scalar
                && (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                && scalar.value instanceof RuntimeBase base
                && WeakRefRegistry.hasWeakRefsTo(base)) {
            requestWeakCleanupAfterScopeExit(base);
        }
    }

    private static void requestWeakCleanupAfterScopeExit(RuntimeBase base) {
        MortalList.finalizeClearedAggregateOwnerAfterScopeExit(base);
    }

    /**
     * Called when a Perl frame exits before its ordinary scope cleanup runs.
     * This includes exception propagation and non-local returns.
     * Runs {@link MortalList#evalExceptionScopeCleanup(Object)} for all
     * registered-but-not-yet-cleaned variables since the mark, in LIFO order.
     * <p>
     * Variables that were already cleaned up by normal scope exit have their
     * cleanup methods as no-ops (idempotent).
     *
     * @param mark the mark position from {@link #pushMark()}
     */
    public static void unwindTo(int mark) {
        ArrayList<Object> stack = stack();
        unwindTo(mark, stack);
    }

    static void unwindTo(int mark, ExecutionRuntimeState executionState) {
        unwindTo(mark, executionState.myVarCleanupStack);
    }

    private static void unwindTo(int mark, ArrayList<Object> stack) {
        for (int i = stack.size() - 1; i >= mark; i--) {
            Object var = stack.removeLast();
            if (var != null) {
                decRegisteredCount(var);
                MortalList.evalExceptionScopeCleanup(var);
                releaseActiveAggregateOwnerAfterCleanup(var);
                noteVarLeftScope(var);
            }
        }
    }

    private static void releaseActiveAggregateOwnerAfterCleanup(Object var) {
        if (!(var instanceof RuntimeBase base)
                || (!(base instanceof RuntimeArray) && !(base instanceof RuntimeHash)
                    && !(base instanceof RuntimeScalar scalar
                        && scalar.referencedByScalarReference))) return;
        // Multiple lexical names may alias the same cell. Keep its pad owners
        // while any such lexical registration remains; the last registration
        // retires all pad bindings left by normal or exceptional scope exit.
        if (!MyVarCleanupStack.isRegistered(base)) {
            RuntimeCode.releaseAllActiveLexicalOwners(base);
            recheckProxyValueOwnersAfterLexicalRelease(base);
        }
    }

    private static void recheckProxyValueOwnersAfterLexicalRelease(RuntimeBase base) {
        if (base instanceof RuntimeArray || base instanceof RuntimeHash) {
            // Scope cleanup runs before the stack entry is removed, so a
            // proxy-backed scalar can still see this aggregate as live during
            // that first pass. Recheck after registration and active lexical
            // owners have both been retired.
            base.recheckUntrackedScalarValueOwnersIfUnowned();
        }
    }

    /**
     * Called on normal exit in {@code RuntimeCode.apply()}.
     * Discards registrations without running cleanup (normal scope-exit
     * bytecodes already handled it).
     *
     * @param mark the mark position from {@link #pushMark()}
     */
    public static void popMark(int mark) {
        ArrayList<Object> stack = stack();
        popMark(mark, stack);
    }

    static void popMark(int mark, ExecutionRuntimeState executionState) {
        popMark(mark, executionState.myVarCleanupStack);
    }

    private static void popMark(int mark, ArrayList<Object> stack) {
        while (stack.size() > mark) {
            Object var = stack.removeLast();
            if (var != null) {
                decRegisteredCount(var);
                if (var instanceof RuntimeScalar scalar && scalar.refCountOwned
                        && scalar.countedOwnerSlot() != null
                        && scalar.countedOwnerSlot().kind() == PerlOwnerSlot.Kind.ARRAY_ELEMENT
                        && scalar.containerOwner instanceof RuntimeArray args
                        && scalar.countedOwnerSlot().countedAggregateOwner() == args
                        && !RuntimeCode.snapshotArgsStack().contains(args)
                        && !args.hasCurrentPerlStorageOwner()
                        && !scalar.hasStorageOwnerForVoidDiscard()
                        && !RuntimeCode.isCurrentArgumentAlias(scalar)
                        && !scalar.hasActiveMortalReturnValueOwner()) {
                    // A value-cell edge transported through an exited
                    // temporary @_ array can outlive both that array and its
                    // lexical registration. Retire only that exact edge here.
                    MortalList.deferDecrementIfTracked(scalar);
                }
                if (var instanceof RuntimeBase base
                        && (base instanceof RuntimeArray || base instanceof RuntimeHash)
                        && !isRegistered(var)) {
                    base.localBindingExists = false;
                }
                releaseActiveAggregateOwnerAfterCleanup(var);
                noteVarLeftScope(var);
            }
        }
    }

    /**
     * Finalize stream-socket ownership for all lexicals registered by the
     * current function before its normal-return registrations are discarded.
     */
    public static void releaseOrTransferSocketOwnersOnReturn(int mark, RuntimeBase returned) {
        ArrayList<Object> stack = stack();
        for (int i = stack.size() - 1; i >= mark; i--) {
            Object var = stack.get(i);
            if (var instanceof RuntimeScalar scalar) {
                RuntimeScalar.releaseOrTransferSocketIoOwnerOnReturn(scalar, returned);
            }
        }
    }

    /**
     * Acquire IO ownership for current scalar-cell aliases and registered
     * lexical aliases of a glob after its IO slot becomes live.
     *
     * <p>The glob's owner ledger finds scalar and aggregate storage. The cleanup
     * stack supplements it for registered lexicals whose referent has not
     * entered selective counting.</p>
     */
    public static void retainLiveIoGlobOwners(RuntimeGlob glob) {
        if (glob == null) return;
        IdentityHashMap<RuntimeScalar, Boolean> seen = new IdentityHashMap<>();
        for (PerlOwnerSlot slot : glob.ownerSlotSnapshot()) {
            RuntimeScalar scalar = null;
            if (slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                RuntimeScalar candidate = slot.untrackedScalarOwner();
                if (candidate != null
                        && candidate.untrackedReferenceOwnerSlot() == slot
                        && candidate.value == glob
                        && candidate.type == RuntimeScalarType.GLOBREFERENCE
                        && !WeakRefRegistry.isweak(candidate)) {
                    scalar = candidate;
                }
            } else if (PerlOwnerSlot.isCountedKind(slot.kind())) {
                RuntimeScalar candidate = slot.countedScalarOwner();
                if (candidate != null
                        && candidate.value == glob
                        && candidate.type == RuntimeScalarType.GLOBREFERENCE
                        && !WeakRefRegistry.isweak(candidate)) {
                    boolean current = switch (slot.kind()) {
                        case ARRAY_ELEMENT, HASH_ELEMENT ->
                                candidate.isCurrentAggregateElementOwner(glob, slot);
                        default -> candidate.isCurrentCountedScalarOwner(glob, slot);
                    };
                    if (current) scalar = candidate;
                }
            }
            if (scalar != null && seen.put(scalar, Boolean.TRUE) == null) {
                RuntimeScalar.retainUnstashedIoForDurableSlot(scalar);
            }
        }
        for (Object var : stack()) {
            if (var instanceof RuntimeScalar scalar
                    && scalar.type == RuntimeScalarType.GLOBREFERENCE
                    && scalar.value == glob
                    && seen.put(scalar, Boolean.TRUE) == null) {
                RuntimeScalar.retainUnstashedIoForDurableSlot(scalar);
            }
        }
    }

    /** Acquire leases for current aliases and the explicit destination scalar. */
    public static void retainLiveIoGlobOwners(RuntimeGlob glob, RuntimeScalar handle) {
        retainLiveIoGlobOwners(glob);
        RuntimeScalar.retainUnstashedIoForDurableSlot(handle);
    }

    /**
     * Count every currently-live lexical alias when an open glob is blessed.
     * Open handles can enter as {@code GLOB} scalars, which ordinary reference
     * assignment tracking does not count. Blessing makes their shared glob a
     * DESTROY-bearing referent, so each lexical alias must keep that referent
     * alive until its own scope cleanup.
     */
    public static void retainBlessedGlobAliases(RuntimeGlob glob, RuntimeBase referent) {
        if (glob == null || referent == null) return;
        IdentityHashMap<RuntimeScalar, Boolean> seen = new IdentityHashMap<>();
        for (Object var : stack()) {
            if (var instanceof RuntimeScalar scalar
                    && (scalar.type == RuntimeScalarType.GLOB
                        || scalar.type == RuntimeScalarType.GLOBREFERENCE)
                    && scalar.value == glob
                    && !WeakRefRegistry.isweak(scalar)
                    && !scalar.refCountOwned
                    && seen.put(scalar, Boolean.TRUE) == null) {
                RuntimeScalar.acquireCountedOwnerForCurrentValue(
                        scalar, referent, scalar.countedOwnerKind(),
                        "MyVarCleanupStack.retainBlessedGlobAliases (lexical alias)");
            }
        }
        for (RuntimeBase value : RuntimeCode.snapshotAllActiveLexicals().values()) {
            if (value instanceof RuntimeScalar scalar
                    && (scalar.type == RuntimeScalarType.GLOB
                        || scalar.type == RuntimeScalarType.GLOBREFERENCE)
                    && scalar.value == glob
                    && !WeakRefRegistry.isweak(scalar)
                    && !scalar.refCountOwned
                    && seen.put(scalar, Boolean.TRUE) == null) {
                RuntimeScalar.acquireCountedOwnerForCurrentValue(
                        scalar, referent, scalar.countedOwnerKind(),
                        "MyVarCleanupStack.retainBlessedGlobAliases (active lexical)");
            }
        }
        for (RuntimeScalar scalar : GlobalVariable.scalarSlots().values()) {
            if (scalar != null
                    && (scalar.type == RuntimeScalarType.GLOB
                    || scalar.type == RuntimeScalarType.GLOBREFERENCE)
                    && scalar.value == glob
                    && !WeakRefRegistry.isweak(scalar)
                    && !scalar.refCountOwned
                    && seen.put(scalar, Boolean.TRUE) == null) {
                RuntimeScalar.acquireCountedOwnerForCurrentValue(
                        scalar, referent, scalar.countedOwnerKind(),
                        "MyVarCleanupStack.retainBlessedGlobAliases (package alias)");
            }
        }
    }
}
