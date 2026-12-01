package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.HintHashRegistry;

/** Runtime symbols used by the pure Perl autovivification pragma. */
public final class Autovivification extends PerlModuleBase {
    public static final int STRICT = 1;
    public static final int WARN = 2;
    public static final int FETCH = 4;
    public static final int STORE = 8;
    public static final int KEYS = 16;
    public static final int VALUES = 32;
    public static final int EXISTS = 64;
    public static final int DELETE = 128;

    private Autovivification() {
        super("autovivification", false);
    }

    public static void initialize() {
        Autovivification module = new Autovivification();
        try {
            module.registerMethod("_tag", null);
            module.registerMethod("_detag", null);
            module.registerMethod("A_HINT_STRICT", null);
            module.registerMethod("A_HINT_WARN", null);
            module.registerMethod("A_HINT_FETCH", null);
            module.registerMethod("A_HINT_STORE", null);
            module.registerMethod("A_HINT_KEYS", null);
            module.registerMethod("A_HINT_VALUES", null);
            module.registerMethod("A_HINT_EXISTS", null);
            module.registerMethod("A_HINT_DELETE", null);
            module.registerMethod("A_THREADSAFE", null);
            module.registerMethod("A_FORKSAFE", null);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing autovivification pragma symbol", e);
        }
    }

    public static RuntimeList _tag(RuntimeArray args, int context) {
        return new RuntimeScalar(args.isEmpty() ? 0 : args.get(0).getInt()).getList();
    }

    public static RuntimeList _detag(RuntimeArray args, int context) {
        return new RuntimeScalar(args.isEmpty() ? 0 : args.get(0).getInt()).getList();
    }

    public static RuntimeList A_HINT_STRICT(RuntimeArray a, int c) { return constant(STRICT); }
    public static RuntimeList A_HINT_WARN(RuntimeArray a, int c) { return constant(WARN); }
    public static RuntimeList A_HINT_FETCH(RuntimeArray a, int c) { return constant(FETCH); }
    public static RuntimeList A_HINT_STORE(RuntimeArray a, int c) { return constant(STORE); }
    public static RuntimeList A_HINT_KEYS(RuntimeArray a, int c) { return constant(KEYS); }
    public static RuntimeList A_HINT_VALUES(RuntimeArray a, int c) { return constant(VALUES); }
    public static RuntimeList A_HINT_EXISTS(RuntimeArray a, int c) { return constant(EXISTS); }
    public static RuntimeList A_HINT_DELETE(RuntimeArray a, int c) { return constant(DELETE); }
    public static RuntimeList A_THREADSAFE(RuntimeArray a, int c) { return constant(0); }
    public static RuntimeList A_FORKSAFE(RuntimeArray a, int c) { return constant(1); }

    private static RuntimeList constant(int value) {
        return new RuntimeScalar(value).getList();
    }

    /** Whether the active lexical pragma suppresses this undefined dereference. */
    public static boolean suppresses(int category) {
        RuntimeScalar hint = HintHashRegistry.getCallSiteHint("autovivification");
        if (hint == null) return false;
        int flags = hint.getInt();
        if ((flags & category) == 0) return false;
        if ((flags & STRICT) != 0) {
            throw new PerlCompilerException("Reference vivification forbidden");
        }
        if ((flags & WARN) != 0) {
            WarnDie.warn(new RuntimeScalar("Reference was vivified\n"), new RuntimeScalar(""));
        }
        return true;
    }

    /** Reject the first write that would materialize an undefined reference. */
    public static boolean checkStore() {
        RuntimeScalar hint = HintHashRegistry.getCallSiteHint("autovivification");
        if (hint == null || (hint.getInt() & STORE) == 0) return false;
        if ((hint.getInt() & STRICT) != 0) {
            throw new PerlCompilerException("Reference vivification forbidden");
        }
        if ((hint.getInt() & WARN) != 0) {
            WarnDie.warn(new RuntimeScalar("Reference was vivified\n"), new RuntimeScalar(""));
        } else {
            throw new PerlCompilerException("Can't vivify reference");
        }
        return true;
    }
}
