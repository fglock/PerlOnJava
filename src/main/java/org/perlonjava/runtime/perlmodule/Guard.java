package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.ReferenceOperators;
import org.perlonjava.runtime.runtimetypes.DynamicState;
import org.perlonjava.runtime.runtimetypes.DynamicVariableManager;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlDieException;
import org.perlonjava.runtime.runtimetypes.PerlExitException;
import org.perlonjava.runtime.runtimetypes.PerlThreadExitException;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeBase;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Java implementation of Guard's XS-backed cleanup API. */
public final class Guard extends PerlModuleBase {
    private static final Map<RuntimeScalar, GuardState> GUARDS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final ThreadLocal<List<ScopeGuardState>> SCOPE_GUARDS =
            ThreadLocal.withInitial(ArrayList::new);

    private Guard() {
        super("Guard", false);
    }

    public static void initialize() {
        Guard module = new Guard();
        try {
            module.registerMethod("scope_guard", "&");
            module.registerMethod("guard", "&");
            module.registerMethod("cancel", "$");
            module.registerMethod("DESTROY", null);
            module.defineExport("EXPORT", "guard", "scope_guard");
            RuntimeScalar scopeGuard = GlobalVariable.getGlobalCodeRef("Guard::scope_guard");
            if (scopeGuard.value instanceof RuntimeCode code) {
                code.registersCallerScopeState = true;
            }
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing Guard implementation", e);
        }
    }

    public static RuntimeList scope_guard(RuntimeArray args, int ctx) {
        RuntimeScalar callback = requireCallback(args);
        ScopeGuardState state = new ScopeGuardState(callback);
        SCOPE_GUARDS.get().add(state);
        DynamicVariableManager.pushLocalVariable(state);
        return new RuntimeList();
    }

    /** Run active scope guards before Perl's END blocks on process exit. */
    public static void runScopeGuardsForExit() {
        List<ScopeGuardState> states = SCOPE_GUARDS.get();
        for (int i = states.size() - 1; i >= 0; i--) {
            ScopeGuardState state = states.get(i);
            if (state.deactivate()) {
                runCallback(state.callback);
            }
        }
        states.clear();
    }

    public static RuntimeList guard(RuntimeArray args, int ctx) {
        RuntimeScalar callback = requireCallback(args);
        RuntimeScalar referent = new RuntimeScalar(callback);
        RuntimeScalar object = referent.createReference();
        ReferenceOperators.bless(object, new RuntimeScalar("Guard"));
        GUARDS.put(referent, new GuardState());
        return object.getList();
    }

    public static RuntimeList cancel(RuntimeArray args, int ctx) {
        RuntimeScalar object = args.isEmpty() ? null : args.get(0);
        RuntimeScalar referent = guardReferent(object);
        GuardState state = referent == null ? null : GUARDS.get(referent);
        if (state == null) {
            throw new RuntimeException("Guard::cancel called on a non-guard object");
        }
        synchronized (state) {
            referent.set(new RuntimeScalar());
        }
        return new RuntimeList();
    }

    public static RuntimeList DESTROY(RuntimeArray args, int ctx) {
        RuntimeScalar object = args.isEmpty() ? null : args.get(0);
        RuntimeScalar referent = guardReferent(object);
        GuardState state = referent == null ? null : GUARDS.remove(referent);
        if (state != null) {
            RuntimeScalar callback = referent.type == RuntimeScalarType.CODE
                    ? new RuntimeScalar(referent) : null;
            runCallback(callback);
            referent.set(new RuntimeScalar());
        }
        return new RuntimeList();
    }

    private static RuntimeScalar requireCallback(RuntimeArray args) {
        RuntimeScalar callback = args.isEmpty() ? null : args.get(0);
        if (callback == null || callback.type != RuntimeScalarType.CODE
                || !(callback.value instanceof RuntimeCode)) {
            throw new RuntimeException("expected a CODE reference for guard");
        }
        return callback;
    }

    private static RuntimeScalar guardReferent(RuntimeScalar object) {
        if (object == null || object.type != RuntimeScalarType.REFERENCE
                || !(object.value instanceof RuntimeScalar referent)) {
            return null;
        }
        return referent;
    }

    private static void runCallback(RuntimeScalar callback) {
        if (callback == null) return;

        RuntimeScalar dollarAt = GlobalVariable.getGlobalVariable("main::@");
        RuntimeScalar savedError = new RuntimeScalar(dollarAt);
        RuntimeScalar dieHandler = GlobalVariable.getGlobalHash("main::SIG").get("__DIE__");
        int localLevel = DynamicVariableManager.getLocalLevel();
        DynamicVariableManager.pushLocalVariable(dieHandler);
        dieHandler.set(new RuntimeScalar());
        try {
            RuntimeCode.apply(callback, new RuntimeArray(), RuntimeContextType.VOID);
        } catch (PerlExitException | PerlThreadExitException controlFlow) {
            throw controlFlow;
        } catch (Throwable failure) {
            try {
                if (failure instanceof PerlDieException die && die.getPayload() != null) {
                    RuntimeBase payload = die.getPayload().getFirst();
                    dollarAt.set(payload);
                } else {
                    dollarAt.set(new RuntimeScalar(ErrorMessageUtil.stringifyException(failure)));
                }
                RuntimeScalar died = GlobalVariable.getGlobalVariable("Guard::DIED");
                if (died.type == RuntimeScalarType.CODE) {
                    RuntimeCode.apply(died, new RuntimeArray(), RuntimeContextType.VOID);
                }
            } catch (Throwable ignored) {
                // Guard cleanup errors are reported through Guard::DIED and never escape.
            }
        } finally {
            dollarAt.set(savedError);
            DynamicVariableManager.popToLocalLevel(localLevel);
        }
    }

    private static final class GuardState {
    }

    private static final class ScopeGuardState implements DynamicState {
        private final RuntimeScalar callback;
        private boolean active = true;

        private ScopeGuardState(RuntimeScalar callback) {
            this.callback = callback;
        }

        @Override
        public void dynamicSaveState() {
            // Registration itself is the state.
        }

        @Override
        public void dynamicRestoreState() {
            if (deactivate()) {
                runCallback(callback);
            }
        }

        private boolean deactivate() {
            if (!active) return false;
            active = false;
            SCOPE_GUARDS.get().remove(this);
            return true;
        }

        @Override
        public Object dynamicSuspendState() {
            return null;
        }

        @Override
        public void dynamicResumeState(Object token) {
            // The registration remains attached to the dynamic scope.
        }
    }
}
