package org.perlonjava.runtime.runtimetypes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The DynamicVariableManager class is responsible for managing a stack of dynamic variables.
 * It allows pushing and popping of variables to maintain and restore their states dynamically.
 * This is useful in scenarios where variables need to be temporarily overridden and later restored
 * to their original states.
 */
public class DynamicVariableManager {
    private static final ThreadLocal<Integer> DEFER_EXECUTION_DEPTH =
            ThreadLocal.withInitial(() -> 0);

    private static final AtomicLong NEXT_SCOPE_CONTEXT = new AtomicLong(-1);

    private static final class ScopeMarker implements DynamicState {
        long context;
        final List<ScopeCallback> outerCallbacks = new ArrayList<>();

        @Override public void dynamicSaveState() {}
        @Override public void dynamicRestoreState() {}
        @Override public Object dynamicSuspendState() { return null; }
    }

    private static final class ScopeCallback implements DynamicState {
        private final RuntimeScalar callback;

        ScopeCallback(RuntimeScalar callback) {
            this.callback = new RuntimeScalar(callback);
        }

        @Override public void dynamicSaveState() {}

        @Override
        public void dynamicRestoreState() {
            RuntimeCode.apply(callback, new RuntimeArray(), RuntimeContextType.VOID);
        }

        @Override public Object dynamicSuspendState() { return null; }
    }

    /** Whether generated code in this interpreter needs Scope::Upper contexts. */
    public static boolean tracksScopeContexts() {
        return GlobalVariable.isGlobalCodeRefDefined("Scope::Upper::reap");
    }

    /** Mark a Perl scope after its dynamic-local level has been saved. */
    public static void pushScopeMarker(ExecutionRuntimeState executionState) {
        variableStack(executionState).addLast(new ScopeMarker());
    }

    /** Capture the identity of an active scope rather than its current depth. */
    public static long scopeContext(int depth) {
        if (depth < 0) throw new IllegalArgumentException("Invalid scope depth: " + depth);
        for (var scopes = variableStack().descendingIterator(); scopes.hasNext();) {
            if (!(scopes.next() instanceof ScopeMarker marker)) continue;
            if (depth-- == 0) {
                if (marker.context == 0) marker.context = NEXT_SCOPE_CONTEXT.getAndDecrement();
                return marker.context;
            }
        }
        throw new IllegalArgumentException("Scope::Upper target scope is not tracked");
    }

    /** Schedule a callback in the selected active scope without moving saved levels. */
    public static void registerScopeCallback(long context, RuntimeScalar callback) {
        ScopeMarker child = null;
        for (var scopes = variableStack().descendingIterator(); scopes.hasNext();) {
            if (!(scopes.next() instanceof ScopeMarker marker)) continue;
            if (marker.context == context) {
                ScopeCallback action = new ScopeCallback(callback);
                if (child == null) {
                    variableStack().addLast(action);
                } else {
                    // Transfer the action when control crosses the boundary
                    // back into the target scope, after the child's locals.
                    child.outerCallbacks.add(action);
                }
                return;
            }
            child = marker;
        }
        throw new IllegalArgumentException("Scope::Upper target scope is no longer active");
    }

    public record SuspendedState(
            DynamicState state, Object token, List<PerlOwnerSlot> ownerSlots) {}
    public record CapturedFrame<T>(T result, List<SuspendedState> states) {}

    static final class FrameCapture {
        final int localLevel;
        List<SuspendedState> states;

        FrameCapture(int localLevel) {
            this.localLevel = localLevel;
        }
    }
    // A stack to hold the dynamic states of variables.
    // Using ArrayDeque instead of Stack for better performance (no synchronization overhead).
    private static Deque<DynamicState> variableStack() {
        return PerlRuntime.current().executionState().dynamicVariableStack;
    }

    private static Deque<DynamicState> variableStack(ExecutionRuntimeState state) {
        return state.dynamicVariableStack;
    }

    private static Deque<FrameCapture> frameCaptures() {
        return PerlRuntime.current().executionState().dynamicFrameCaptures;
    }

    private static Deque<FrameCapture> frameCaptures(ExecutionRuntimeState state) {
        return state.dynamicFrameCaptures;
    }

    /**
     * Returns the current local level, which is the size of the variable stack.
     * This indicates how many dynamic states are currently being managed.
     *
     * @return the number of dynamic states in the stack.
     */
    public static int getLocalLevel() {
        return variableStack().size();
    }

    /** Return the local level from the execution state captured by generated code. */
    public static int getLocalLevel(ExecutionRuntimeState state) {
        return variableStack(state).size();
    }

    /** Return whether a package scalar currently has an active local() frame. */
    public static boolean isGlobalScalarLocalized(String fullName) {
        for (DynamicState state : variableStack()) {
            if (state instanceof GlobalRuntimeScalar scalar
                    && scalar.localizes(fullName)) {
                return true;
            }
        }
        return false;
    }

    /** Return active package-scalar localizations by dynamic binding identity. */
    public static Map<String, RuntimeScalar> activeLocalizedGlobalScalars() {
        Map<String, RuntimeScalar> localized = new LinkedHashMap<>();
        for (DynamicState state : variableStack()) {
            if (!(state instanceof GlobalRuntimeScalar scalar)) continue;
            RuntimeScalar value = scalar.activeLocalizedValue();
            if (value != null) localized.put(scalar.localizedName(), value);
        }
        return localized;
    }

    /**
     * Pushes a new dynamic variable onto the stack. This method saves the current state
     * of the variable before pushing it onto the stack, allowing it to be restored later.
     *
     * @param variable the dynamic state to be pushed onto the stack.
     */
    public static RuntimeBase pushLocalVariable(RuntimeBase variable) {
        // Save the current state of the variable and push it onto the stack.
        variable.dynamicSaveState();
        variableStack().addLast(variable);
        return variable;
    }

    public static RuntimeScalar pushLocalVariable(RuntimeScalar variable) {
        // Save the current state of the variable and push it onto the stack.
        variable.dynamicSaveState();
        variableStack().addLast(variable);
        return variable;
    }

    public static RuntimeGlob pushLocalVariable(RuntimeGlob variable) {
        return pushLocalGlob(variable, null);
    }

    public static RuntimeGlob pushLocalGlob(RuntimeGlob variable, RuntimeScalar initializer) {
        // dynamicSaveState() creates a new glob in globalIORefs for the local scope.
        variable.dynamicSaveState(initializer);
        variableStack().addLast(variable);
        // Return the NEW glob from globalIORefs (installed by dynamicSaveState),
        // not the old one. This ensures `local *FH` returns the fresh local glob,
        // so that \do { local *FH } captures a unique glob per call (Perl 5 parity).
        return GlobalVariable.getGlobalIO(variable.globName);
    }

    public static void pushLocalVariable(DynamicState variable) {
        variable.dynamicSaveState();
        variableStack().addLast(variable);
    }

    static void pushLocalVariable(ExecutionRuntimeState executionState, DynamicState variable) {
        variable.dynamicSaveState();
        variableStack(executionState).addLast(variable);
    }

    public static void enterDeferExecution() {
        DEFER_EXECUTION_DEPTH.set(DEFER_EXECUTION_DEPTH.get() + 1);
    }

    public static void leaveDeferExecution() {
        int depth = DEFER_EXECUTION_DEPTH.get() - 1;
        if (depth <= 0) DEFER_EXECUTION_DEPTH.remove();
        else DEFER_EXECUTION_DEPTH.set(depth);
    }

    public static boolean isExecutingDefer() {
        return DEFER_EXECUTION_DEPTH.get() > 0;
    }

    /**
     * Pops dynamic variables from the stack until the stack size matches the specified target local level.
     * This is useful for restoring the stack to a previous state by removing any variables added after that state.
     *
     * <p>This method is exception-safe: if a DynamicState (e.g., a DeferBlock) throws an exception
     * during restoration, the method continues processing remaining items on the stack. The last
     * exception thrown is re-thrown after all cleanup is complete. This implements Perl's defer
     * semantics where the last exception "wins".</p>
     *
     * @param targetLocalLevel the target size of the stack after popping variables.
     */
    public static void popToLocalLevel(int targetLocalLevel) {
        popToLocalLevel(PerlRuntime.current().executionState(), targetLocalLevel);
    }

    public static void popToLocalLevel(
            ExecutionRuntimeState executionState, int targetLocalLevel) {
        // Ensure the target level is non-negative and does not exceed the current stack size
        Deque<DynamicState> variableStack = variableStack(executionState);
        if (targetLocalLevel < 0 || targetLocalLevel > variableStack.size()) {
            throw new IllegalArgumentException("Invalid target local level: " + targetLocalLevel);
        }

        // Track the last exception so we can re-throw after all cleanup
        Throwable pendingException = null;
        List<ScopeCallback> retainedScopeCallbacks = null;

        // Pop variables until the stack size matches the target local level
        while (variableStack.size() > targetLocalLevel) {
            DynamicState variable = variableStack.removeLast();
            if (variable instanceof ScopeMarker marker && !marker.outerCallbacks.isEmpty()) {
                if (isLeavingEnclosingScope(variableStack, targetLocalLevel)) {
                    // Continue unwinding the parent, including registrations
                    // that would otherwise be installed on return to it.
                    variableStack.addAll(marker.outerCallbacks);
                } else {
                    if (retainedScopeCallbacks == null) retainedScopeCallbacks = new ArrayList<>();
                    retainedScopeCallbacks.addAll(marker.outerCallbacks);
                }
                marker.outerCallbacks.clear();
            }
            try {
                variable.dynamicRestoreState();
            } catch (Throwable t) {
                // For defer blocks: last exception wins (Perl semantics)
                // Continue cleanup even if an exception occurs
                pendingException = t;
            }
        }

        if (retainedScopeCallbacks != null) variableStack.addAll(retainedScopeCallbacks);

        // Re-throw the last exception after all cleanup is done
        if (pendingException != null) {
            if (pendingException instanceof RuntimeException re) {
                throw re;
            } else if (pendingException instanceof Error e) {
                throw e;
            } else {
                throw new RuntimeException(pendingException);
            }
        }
    }

    private static boolean isLeavingEnclosingScope(Deque<DynamicState> stack, int targetLevel) {
        int position = stack.size();
        for (var states = stack.descendingIterator(); states.hasNext();) {
            --position;
            if (states.next() instanceof ScopeMarker) return position >= targetLevel;
        }
        return true;
    }

    /**
     * Performs an outer subroutine-frame teardown.  Regex executable callbacks
     * may temporarily take ownership of the dynamic states that survive the
     * callback body, so Joni can commit or abandon them with the match path.
     * Ordinary calls retain the normal pop-and-restore behavior.
     */
    public static void teardownFrameToLocalLevel(int targetLocalLevel) {
        teardownFrameToLocalLevel(PerlRuntime.current().executionState(), targetLocalLevel);
    }

    public static void teardownFrameToLocalLevel(
            ExecutionRuntimeState executionState, int targetLocalLevel) {
        FrameCapture capture = frameCaptures(executionState).peekLast();
        if (capture != null && capture.localLevel == targetLocalLevel
                && capture.states == null) {
            capture.states = suspendAbove(executionState, targetLocalLevel);
            return;
        }
        popToLocalLevel(executionState, targetLocalLevel);
    }

    /** Execute one subroutine call while retaining its surviving local() states. */
    public static <T> CapturedFrame<T> captureFrameLocals(Supplier<T> action) {
        FrameCapture capture = new FrameCapture(getLocalLevel());
        Deque<FrameCapture> captures = frameCaptures();
        captures.addLast(capture);
        boolean completed = false;
        try {
            T result = action.get();
            completed = true;
            return new CapturedFrame<>(result,
                    capture.states == null ? List.of() : capture.states);
        } finally {
            if (captures.peekLast() != capture) {
                if (completed) {
                    throw new IllegalStateException(
                            "Dynamic frame capture closed out of order");
                }
                // A deep executable-regex recursion can exhaust the Java stack
                // while descendant callbacks are themselves unwinding.  Their
                // Java frames are already gone by the time this outer finally
                // runs, but the VM may have been unable to finish each metadata
                // cleanup.  Drop only descendants of this failed capture so an
                // internal lifecycle assertion cannot replace Perl's original
                // exception (notably "Infinite recursion via empty pattern").
                if (captures.contains(capture)) {
                    while (captures.peekLast() != capture) {
                        captures.removeLast();
                    }
                }
            }
            if (captures.peekLast() == capture) {
                captures.removeLast();
            }
            if (!completed && getLocalLevel() > capture.localLevel) {
                popToLocalLevel(capture.localLevel);
            }
        }
    }

    /**
     * Detach states belonging to a suspended interpreter frame.  Unlike
     * {@link #popToLocalLevel(int)}, this returns the states in their original
     * bottom-to-top order so they can be reinstated on a later callback.
     */
    public static List<SuspendedState> suspendAbove(int targetLocalLevel) {
        return suspendAbove(PerlRuntime.current().executionState(), targetLocalLevel);
    }

    private static List<SuspendedState> suspendAbove(
            ExecutionRuntimeState executionState, int targetLocalLevel) {
        Deque<DynamicState> variableStack = variableStack(executionState);
        if (targetLocalLevel < 0 || targetLocalLevel > variableStack.size()) {
            throw new IllegalArgumentException("Invalid target local level: " + targetLocalLevel);
        }
        List<SuspendedState> result = new ArrayList<>();
        while (variableStack.size() > targetLocalLevel) {
            DynamicState state = variableStack.removeLast();
            List<PerlOwnerSlot> ownerSlots = new ArrayList<>(2);
            Object token;
            try {
                RuntimeBase currentOwner = state.suspendedOwnerValue();
                retainSuspendedOwner(currentOwner, ownerSlots);
                token = state.dynamicSuspendState();
                if (token instanceof RuntimeBase tokenOwner && tokenOwner != currentOwner) {
                    retainSuspendedOwner(tokenOwner, ownerSlots);
                }
            } catch (Throwable failure) {
                // A suspension callback may fail after earlier states have
                // already been detached. Restore the current and remaining
                // stack states, then retire every temporary owner acquired
                // for this incomplete frame capture.
                variableStack.addLast(state);
                try {
                    popToLocalLevel(executionState, targetLocalLevel);
                } catch (Throwable cleanupFailure) {
                    failure = cleanupFailure;
                }
                try {
                    releaseSuspendedOwners(ownerSlots);
                } catch (Throwable releaseFailure) {
                    failure = releaseFailure;
                }
                rethrow(releaseSuspendedOwners(result, 0, failure));
                return List.of();
            }
            result.add(0, new SuspendedState(state, token, List.copyOf(ownerSlots)));
        }
        return result;
    }

    private static void retainSuspendedOwner(
            RuntimeBase referent, List<PerlOwnerSlot> ownerSlots) {
        if (referent == null) return;
        PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.SUSPENDED_FRAME);
        owner.acquireSuspendedFrameIdentity(referent);
        ownerSlots.add(owner);
    }

    private static void releaseSuspendedOwners(List<PerlOwnerSlot> ownerSlots) {
        Throwable pendingException = null;
        for (int i = ownerSlots.size() - 1; i >= 0; i--) {
            try {
                ownerSlots.get(i).release();
            } catch (Throwable failure) {
                pendingException = failure;
            }
        }
        rethrow(pendingException);
    }

    private static Throwable releaseSuspendedOwners(
            List<SuspendedState> states, int firstState, Throwable pendingException) {
        for (int i = states.size() - 1; i >= firstState; i--) {
            try {
                releaseSuspendedOwners(states.get(i).ownerSlots());
            } catch (Throwable failure) {
                pendingException = failure;
            }
        }
        return pendingException;
    }

    /**
     * Reinstall detached states in their original stack order. A restore can
     * invoke Perl callbacks, so a failure stops later restores, unwinds the
     * current and already reattached states, and releases the remaining
     * suspended owners before the failure is propagated.
     */
    public static void resumeSuspended(List<SuspendedState> states) {
        if (states == null) return;
        Deque<DynamicState> variableStack = variableStack();
        int originalLocalLevel = variableStack.size();
        for (int i = 0; i < states.size(); i++) {
            SuspendedState suspended = states.get(i);
            try {
                suspended.state().dynamicResumeState(suspended.token());
            } catch (Throwable failure) {
                // Implementations save the callback's current state before
                // applying the suspended value, so include the failing state
                // in the normal unwind as well.
                variableStack.addLast(suspended.state());
                try {
                    popToLocalLevel(originalLocalLevel);
                } catch (Throwable cleanupFailure) {
                    failure = cleanupFailure;
                }
                rethrow(releaseSuspendedOwners(states, i, failure));
                return;
            }
            variableStack.addLast(suspended.state());
            try {
                releaseSuspendedOwners(suspended.ownerSlots());
            } catch (Throwable failure) {
                try {
                    popToLocalLevel(originalLocalLevel);
                } catch (Throwable cleanupFailure) {
                    failure = cleanupFailure;
                }
                rethrow(releaseSuspendedOwners(states, i + 1, failure));
                return;
            }
        }
    }

    private static void rethrow(Throwable failure) {
        if (failure == null) return;
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new RuntimeException(failure);
    }
}
