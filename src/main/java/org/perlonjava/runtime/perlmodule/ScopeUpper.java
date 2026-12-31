package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.runtimetypes.DynamicVariableManager;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

/** Scope::Upper operations on active language scopes. */
public final class ScopeUpper extends PerlModuleBase {
    private ScopeUpper() {
        super("Scope::Upper", false);
    }

    public static void initialize() {
        ScopeUpper module = new ScopeUpper();
        try {
            module.registerMethod("SCOPE", ";$");
            module.registerMethod("reap", "&;$");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing Scope::Upper implementation", e);
        }
    }

    public static RuntimeList SCOPE(RuntimeArray args, int ctx) {
        int depth = args.isEmpty() ? 0 : args.get(0).getInt();
        return new RuntimeScalar(DynamicVariableManager.scopeContext(depth)).getList();
    }

    public static RuntimeList reap(RuntimeArray args, int ctx) {
        if (args.isEmpty() || args.get(0).type != RuntimeScalarType.CODE) {
            throw new IllegalArgumentException("Scope::Upper::reap expects a code reference");
        }
        long context = args.size() > 1 ? args.get(1).getLong() : 0;
        if (context >= 0) {
            context = DynamicVariableManager.scopeContext(Math.toIntExact(context));
        }
        DynamicVariableManager.registerScopeCallback(context, args.get(0));
        return new RuntimeList();
    }
}
