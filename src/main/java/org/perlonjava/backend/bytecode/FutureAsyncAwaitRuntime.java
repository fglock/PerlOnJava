package org.perlonjava.backend.bytecode;

import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runtime bridge to the Future::AsyncAwait::Awaitable method contract. */
public final class FutureAsyncAwaitRuntime {
    private static final RuntimeScalar EMPTY_CURRENT_SUB = new RuntimeScalar("");
    private FutureAsyncAwaitRuntime() {
    }

    /** True while an async sub's interpreter-owned frame is executing. */
    public static boolean isExecutingAsyncSub() {
        return RuntimeCode.hasActiveFutureAsyncAwaitSub();
    }

    static boolean isReady(RuntimeScalar future) {
        return call(future, "AWAIT_IS_READY", new RuntimeArray(), RuntimeContextType.SCALAR)
                .scalar().getBoolean();
    }

    static RuntimeBase get(RuntimeScalar future, int context) {
        RuntimeList result = call(future, "AWAIT_GET", new RuntimeArray(), context);
        if (context == RuntimeContextType.VOID) {
            return new RuntimeList();
        }
        if (context == RuntimeContextType.LIST) {
            return result;
        }
        return result.scalar();
    }

    /** Execute a file-scope await through the Awaitable blocking-wait contract. */
    public static RuntimeBase wait(RuntimeBase future, int context) {
        RuntimeScalar awaited = future instanceof RuntimeScalar scalar
                ? scalar : future.scalar();
        RuntimeList result = call(awaited, "AWAIT_WAIT", new RuntimeArray(), context);
        if (context == RuntimeContextType.VOID) {
            return new RuntimeList();
        }
        if (context == RuntimeContextType.LIST) {
            return result;
        }
        return result.scalar();
    }

    static RuntimeList wrapInitialResult(int effectiveContext, int requestedContext,
                                         RuntimeList result, String futureClass) {
        RuntimeScalar outer;
        if (result instanceof InterpreterSuspension suspension) {
            outer = futureClass == null
                    ? call(suspension.awaited, "AWAIT_CLONE", new RuntimeArray(),
                            RuntimeContextType.SCALAR).scalar()
                    : call(new RuntimeScalar(futureClass), "new", new RuntimeArray(),
                            RuntimeContextType.SCALAR).scalar();
            AwaitState state = new AwaitState(outer);
            attach(suspension, state);
        } else {
            outer = completedFuture(result, futureClass);
        }
        return RuntimeCode.coerceScalarCallResult(new RuntimeList(outer),
                effectiveContext, requestedContext);
    }

    static RuntimeList failedInitialResult(Throwable error, int effectiveContext,
                                           int requestedContext, String futureClass) {
        RuntimeScalar outer = call(new RuntimeScalar(futureClass(futureClass)), "AWAIT_NEW_FAIL",
                new RuntimeArray(exceptionValue(error)), RuntimeContextType.SCALAR).scalar();
        return RuntimeCode.coerceScalarCallResult(new RuntimeList(outer),
                effectiveContext, requestedContext);
    }

    private static RuntimeScalar completedFuture(RuntimeList result, String futureClass) {
        return call(new RuntimeScalar(futureClass(futureClass)), "AWAIT_NEW_DONE",
                new RuntimeArray(result), RuntimeContextType.SCALAR).scalar();
    }

    private static String futureClass(String configured) {
        return configured == null ? "Future" : configured;
    }

    private static void attach(InterpreterSuspension suspension, AwaitState state) {
        RuntimeScalar outer = state.outer();
        if (outer == null) {
            state.terminal.set(true);
            try {
                warnLostReturningFuture(suspension.frame);
            } finally {
                try {
                    suspension.releaseAwaitedOwner();
                } finally {
                    cleanupAbandonedFrame(suspension.frame);
                }
            }
            return;
        }
        PerlRuntime runtime = PerlRuntime.current();
        suspension.frame.registerSuspendedContinuation(runtime.executionState());

        AtomicBoolean callbackEntered = new AtomicBoolean();
        try {
            // Future::AsyncAwait requires cancellation to flow from the Future returned by
            // the async sub to the Future currently being awaited.  Do this for every
            // suspension segment, since a resumed frame may await a different Future.
            call(outer, "AWAIT_CHAIN_CANCEL",
                    new RuntimeArray(suspension.awaited), RuntimeContextType.VOID);

            RuntimeCode callback = new RuntimeCode((callbackArgs, callbackContext) -> {
            callbackEntered.set(true);
            // Capture the callback's dynamic warning handler before enqueueing.
            // Nested Future completions can defer this resume until after the
            // readiness callback (and its localized %SIG scope) has returned.
            RuntimeScalar callbackWarningHandler = retainCurrentWarningHandler();
            enqueue(() -> {
                try {
                    resume(suspension, state, callbackWarningHandler);
                } finally {
                    if (!state.terminal.get()) {
                        state.callbackActive.set(false);
                    }
                    if (callbackWarningHandler != null) {
                        RuntimeScalar.scopeExitCleanup(callbackWarningHandler);
                    }
                }
            });
            return new RuntimeList();
            }, null).bindCallbackTo(runtime);
            call(suspension.awaited, "AWAIT_ON_READY",
                    new RuntimeArray(new RuntimeScalar(callback)), RuntimeContextType.VOID);
        } catch (RuntimeException | Error attachFailure) {
            if (!callbackEntered.get()) {
                state.terminal.set(true);
                try {
                    suspension.releaseAwaitedOwner();
                } finally {
                    cleanupAbandonedFrame(suspension.frame);
                }
            }
            throw attachFailure;
        }
    }

    private static void resume(InterpreterSuspension suspension, AwaitState state,
                               RuntimeScalar callbackWarningHandler) {
        // A Future implementation may invoke a readiness callback more than once,
        // and cancellation may race with that callback.  The returned Future owns
        // the terminal transition; the first terminal path wins.
        if (state.terminal.get()) {
            return;
        }
        if (!state.callbackActive.compareAndSet(false, true)) {
            return;
        }
        RuntimeScalar outer = state.outer();
        if (outer == null) {
            state.terminal.set(true);
            try {
                warnLostReturningFuture(suspension.frame, callbackWarningHandler);
            } finally {
                state.callbackActive.set(false);
                try {
                    suspension.releaseAwaitedOwner();
                } finally {
                    cleanupAbandonedFrame(suspension.frame);
                }
            }
            return;
        }
        RuntimeList result;
        try {
            if (isCancelled(outer)) {
                resumeCancellation(suspension.frame);
            } else {
                try {
                    if (isCancelled(outer)) {
                        resumeCancellation(suspension.frame);
                    } else {
                        suspension.setResult(get(suspension.awaited, suspension.context));
                    }
                } catch (Throwable error) {
                    suspension.frame.resumeException = error;
                }
            }
        } finally {
            suspension.releaseAwaitedOwner();
        }
        try {
            result = resumeWithCallState(suspension.frame);
        } catch (Throwable error) {
            completeFailure(state, suspension.frame, error, callbackWarningHandler);
            return;
        }

        if (result instanceof InterpreterSuspension next) {
            if (state.outerAfterResume() == null) {
                state.terminal.set(true);
                try {
                    warnLostReturningFuture(suspension.frame, callbackWarningHandler);
                } finally {
                    try {
                        next.releaseAwaitedOwner();
                    } finally {
                        cleanupAbandonedFrame(next.frame);
                    }
                }
                return;
            }
            try {
                attach(next, state);
            } catch (Throwable error) {
                completeFailure(state, suspension.frame, error, callbackWarningHandler);
            } finally {
                if (!state.terminal.get()) {
                    state.callbackActive.set(false);
                }
            }
            return;
        }

        outer = state.outerAfterResume();
        if (outer == null) {
            state.terminal.set(true);
            suspension.frame.releaseSuspendedLexicalOwners();
            warnLostReturningFuture(suspension.frame, callbackWarningHandler);
            return;
        }
        if (!state.terminal.compareAndSet(false, true)) {
            return;
        }
        try {
            if (isCancelled(outer)) {
                suspension.frame.releaseSuspendedLexicalOwners();
                state.clearOuterProbe();
                return;
            }
            // The interpreter has produced and transferred its return value;
            // retire frame lexicals before AWAIT_DONE can invoke callbacks.
            suspension.frame.releaseSuspendedLexicalOwners();
            call(outer, "AWAIT_DONE", new RuntimeArray(result), RuntimeContextType.VOID);
            state.clearOuterProbe();
        } catch (Throwable error) {
            completeFailure(state, suspension.frame, error, callbackWarningHandler);
        }
    }

    private static void completeFailure(AwaitState state, SuspendedInterpreterFrame frame,
                                        Throwable error, RuntimeScalar callbackWarningHandler) {
        RuntimeScalar outer = state.outerAfterResume();
        if (outer == null) {
            state.terminal.set(true);
            frame.releaseSuspendedLexicalOwners();
            warnAbandonedFailure(frame, error, callbackWarningHandler);
            return;
        }
        if (!state.terminal.compareAndSet(false, true)) {
            return;
        }
        if (isCancelled(outer)) {
            frame.releaseSuspendedLexicalOwners();
            state.clearOuterProbe();
            return;
        }
        frame.releaseSuspendedLexicalOwners();
        call(outer, "AWAIT_FAIL", new RuntimeArray(exceptionValue(error)),
                RuntimeContextType.VOID);
        state.clearOuterProbe();
    }

    private static boolean isCancelled(RuntimeScalar future) {
        return call(future, "AWAIT_IS_CANCELLED", new RuntimeArray(),
                RuntimeContextType.SCALAR).scalar().getBoolean();
    }

    /**
     * Release a suspended frame when cancellation prevents it from resuming.
     * Reattach the detached dynamic states on this callback thread and pop them
     * normally so defer blocks run and localized values are restored exactly once.
     */
    private static void cleanupAbandonedFrame(SuspendedInterpreterFrame frame) {
        List<DynamicVariableManager.SuspendedState> states = frame.suspendedDynamicStates;
        if (states == null) return;
        frame.suspendedDynamicStates = null;

        InterpretedCode code = frame.code;
        RuntimeArray args = (RuntimeArray) frame.registers[1];
        RuntimeCode.pushArgs(args);
        RuntimeCode.pushCallContext(frame.callContext);
        RuntimeCode.pushActiveCode(code);
        if (code.warningBitsString != null) {
            WarningBitsRegistry.pushCurrent(code.warningBitsString);
        }
        int cleanupMark = MyVarCleanupStack.pushMark();
        int localLevel = DynamicVariableManager.getLocalLevel();
        Set<String> savedDisabled =
                WarningBitsRegistry.getRuntimeDisabledWarningCategories();
        WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                frame.suspendedRuntimeDisabledWarningCategories);
        try {
            DynamicVariableManager.resumeSuspended(states);
            for (int i = states.size() - 1; i >= 0; i--) {
                if (states.get(i).state() instanceof CancelBlock cancelBlock) {
                    cancelBlock.run();
                }
            }
            DynamicVariableManager.popToLocalLevel(localLevel);
        } finally {
            BytecodeInterpreter.abandon(frame);
            WarningBitsRegistry.setRuntimeDisabledWarningCategories(savedDisabled);
            MyVarCleanupStack.popMark(cleanupMark);
            if (code.warningBitsString != null) {
                WarningBitsRegistry.popCurrent();
            }
            RuntimeCode.popActiveCode(code);
            RuntimeCode.popArgs();
        }
    }

    /** Resume cancelled frames through normal exception unwinding so try/finally
     * blocks and defer registrations are released by the interpreter. */
    private static void resumeCancellation(SuspendedInterpreterFrame frame) {
        List<DynamicVariableManager.SuspendedState> states = frame.suspendedDynamicStates;
        Throwable pending = new CancellationException("async subroutine cancelled");
        if (states != null) {
            for (int i = states.size() - 1; i >= 0; i--) {
                if (states.get(i).state() instanceof CancelBlock cancelBlock) {
                    try {
                        cancelBlock.run();
                    } catch (Throwable error) {
                        pending = error;
                    }
                }
            }
        }
        frame.resumeException = pending;
    }

    private static final class AwaitState {
        final AtomicBoolean terminal = new AtomicBoolean();
        final AtomicBoolean callbackActive = new AtomicBoolean();

        private final RuntimeScalar outerWeak;

        AwaitState(RuntimeScalar outer) {
            outerWeak = new RuntimeScalar(outer);
            WeakRefRegistry.weaken(outerWeak);
        }

        RuntimeScalar outer() {
            return outerWeak.getDefinedBoolean() ? outerWeak : null;
        }

        RuntimeScalar outerAfterResume() {
            if (!outerWeak.getDefinedBoolean()) {
                return null;
            }
            if (outerWeak.value instanceof RuntimeBase referent
                    && !referent.hasPerlStrongOwner()) {
                WeakRefRegistry.clearWeakRefsTo(referent);
                return null;
            }
            return outerWeak;
        }

        void clearOuterProbe() {
            if (outerWeak.getDefinedBoolean()) {
                outerWeak.set(new RuntimeScalar());
            }
        }
    }

    private static void warnLostReturningFuture(SuspendedInterpreterFrame frame) {
        warnLostReturningFuture(frame, null);
    }

    private static void warnLostReturningFuture(
            SuspendedInterpreterFrame frame, RuntimeScalar warningHandler) {
        warn("Suspended async sub " + asyncSubDisplayName(frame.code)
                + " lost its returning future at " + frame.code.sourceName
                + " line " + Math.max(1, frame.code.cvStartLine) + ".\n",
                warningHandler);
    }

    private static void warnAbandonedFailure(
            SuspendedInterpreterFrame frame, Throwable error,
            RuntimeScalar warningHandler) {
        String message = exceptionValue(error).toString();
        warn("Abandoned async sub " + asyncSubDisplayName(frame.code)
                + " failed: " + message
                + (message.endsWith("\n") ? "" : "\n"), warningHandler);
    }

    private static String asyncSubDisplayName(InterpretedCode code) {
        if (code.subName != null && !code.subName.isEmpty()
                && !code.subName.equals("(eval)")) {
            String pkg = code.packageName == null || code.packageName.isEmpty()
                    ? "main" : code.packageName;
            return code.subName.contains("::") ? code.subName : pkg + "::" + code.subName;
        }
        String pkg = code.packageName == null || code.packageName.isEmpty()
                ? "main" : code.packageName;
        return "CODE(0x" + Integer.toHexString(System.identityHashCode(code))
                + ") in package " + pkg;
    }

    private static void warn(String message) {
        warn(message, null);
    }

    private static void warn(String message, RuntimeScalar retainedHandler) {
        // A non-null retainedHandler is a complete callback-time policy snapshot,
        // including an undefined handler (which means Perl's default warning
        // behavior). A queued resume can run after that dynamic %SIG scope has
        // unwound, so the then-current handler must not override the snapshot.
        if (retainedHandler != null) {
            if (!retainedHandler.getDefinedBoolean()) {
                warnWithDefaultHandler(message);
                return;
            }
            if (isPlainWarningDirective(retainedHandler, "IGNORE")) {
                return;
            }
            if (isPlainWarningDirective(retainedHandler, "DEFAULT")) {
                warnWithDefaultHandler(message);
                return;
            }
            RuntimeScalar warningSlot = GlobalVariable.getGlobalHash("main::SIG")
                    .get("__WARN__");
            int level = DynamicVariableManager.getLocalLevel();
            DynamicVariableManager.pushLocalVariable(warningSlot);
            try {
                // The resumed async frame can detach and restore dynamic hash
                // state, replacing the concrete %SIG slot that was active at
                // callback entry. Invoke the retained handler directly instead
                // of routing back through that potentially replaced slot. The
                // localized undef still provides Perl's recursion guard while
                // the warning handler runs.
                RuntimeCode.apply(retainedHandler,
                        new RuntimeArray(new RuntimeScalar(message)),
                        RuntimeContextType.SCALAR);
            } finally {
                DynamicVariableManager.popToLocalLevel(level);
            }
            return;
        }
        RuntimeScalar currentHandler = GlobalVariable.getGlobalHash("main::SIG")
                .get("__WARN__");
        if (currentHandler != null && currentHandler.getDefinedBoolean()) {
            org.perlonjava.runtime.operators.WarnDie.warn(
                    new RuntimeScalar(message), new RuntimeScalar("misc"));
            return;
        }
        org.perlonjava.runtime.operators.WarnDie.warn(
                new RuntimeScalar(message), new RuntimeScalar("misc"));
    }

    private static void warnWithDefaultHandler(String message) {
        RuntimeScalar warningSlot = GlobalVariable.getGlobalHash("main::SIG")
                .get("__WARN__");
        int level = DynamicVariableManager.getLocalLevel();
        DynamicVariableManager.pushLocalVariable(warningSlot);
        try {
            org.perlonjava.runtime.operators.WarnDie.warn(
                    new RuntimeScalar(message), new RuntimeScalar("misc"));
        } finally {
            DynamicVariableManager.popToLocalLevel(level);
        }
    }

    private static RuntimeScalar retainCurrentWarningHandler() {
        RuntimeScalar handler = GlobalVariable.getGlobalHash("main::SIG").get("__WARN__");
        RuntimeScalar retained = new RuntimeScalar();
        if (handler != null && handler.getDefinedBoolean()) {
            retained.set(handler);
        }
        // The resumed frame may discard the final Perl-visible owner of this
        // anonymous handler and its lexical captures before it emits the
        // self-abandonment warning. Keep the closure graph alive until the
        // queued resume has completed.
        return retained;
    }

    private static boolean isPlainWarningDirective(RuntimeScalar handler, String directive) {
        return handler != null
                && handler.getDefinedBoolean()
                && !RuntimeScalarType.isReference(handler)
                && handler.type != RuntimeScalarType.CODE
                && handler.type != RuntimeScalarType.GLOB
                && handler.type != RuntimeScalarType.GLOBREFERENCE
                && directive.equals(handler.toString());
    }

    private static RuntimeList resumeWithCallState(SuspendedInterpreterFrame frame) {
        InterpretedCode code = frame.code;
        RuntimeArray args = (RuntimeArray) frame.registers[1];
        RuntimeCode.pushArgs(args);
        RuntimeCode.pushCallContext(frame.callContext);
        RuntimeCode.pushActiveCode(code);
        if (code.warningBitsString != null) {
            WarningBitsRegistry.pushCurrent(code.warningBitsString);
        }
        int cleanupMark = MyVarCleanupStack.pushMark();
        try {
            return BytecodeInterpreter.resume(frame);
        } finally {
            MyVarCleanupStack.popMark(cleanupMark);
            if (code.warningBitsString != null) {
                WarningBitsRegistry.popCurrent();
            }
            RuntimeCode.popActiveCode(code);
            RuntimeCode.popArgs();
        }
    }

    private static RuntimeBase exceptionValue(Throwable error) {
        if (error instanceof PerlDieException die && die.getPayload() != null) {
            return die.getPayload().getFirst();
        }
        String message = error.getMessage();
        return new RuntimeScalar(message != null ? message : error.toString());
    }

    private static RuntimeList call(RuntimeScalar invocant, String method,
                                    RuntimeArray args, int context) {
        return RuntimeCode.call(invocant, new RuntimeScalar(method), EMPTY_CURRENT_SUB,
                args, context);
    }

    private static void enqueue(Runnable action) {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        var queue = state.futureResumeQueue;
        queue.addLast(action);
        if (state.futureResumeDraining) {
            return;
        }
        state.futureResumeDraining = true;
        try {
            while (!queue.isEmpty()) {
                queue.removeFirst().run();
            }
        } finally {
            state.futureResumeDraining = false;
            queue.clear();
        }
    }
}
