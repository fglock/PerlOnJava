package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.ReferenceOperators;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;

/** Scalar callback subset of Variable::Magic, backed by scalar-owned state. */
public final class VariableMagic extends PerlModuleBase {
    private static final String WIZARD_CLASS = "Variable::Magic::Wizard";
    private static final String MARKER_KEY = "_perlonjava_variable_magic_wizard";
    private static final Object WIZARD_MARKER = new Object();

    public VariableMagic() {
        super("Variable::Magic", false);
    }

    public static void initialize() {
        VariableMagic module = new VariableMagic();
        module.initializeExporter();
        GlobalVariable.getGlobalVariable("Variable::Magic::VERSION").set("0.62");
        module.defineExport("EXPORT", "wizard", "cast", "getdata", "dispell");
        module.defineExport("EXPORT_OK", "wizard", "cast", "getdata", "dispell");
        try {
            module.registerMethod("wizard", null);
            module.registerMethod("cast", null);
            module.registerMethod("getdata", null);
            module.registerMethod("dispell", null);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing Variable::Magic method", e);
        }
    }

    /** Create a wizard with supported scalar callbacks. */
    public static RuntimeList wizard(RuntimeArray args, int ctx) {
        if ((args.size() & 1) != 0) {
            throw new IllegalArgumentException("Variable::Magic::wizard expects key/value pairs");
        }
        RuntimeScalar dataConstructor = null;
        for (int i = 0; i < args.size(); i += 2) {
            String key = args.get(i).toString();
            if (!"data".equals(key) && !"set".equals(key)) {
                throw new IllegalArgumentException(
                        "Variable::Magic callback option is not supported: " + key);
            }
            RuntimeScalar callback = args.get(i + 1);
            if (callback.type != RuntimeScalarType.CODE) {
                throw new IllegalArgumentException("Variable::Magic " + key + " option must be a code reference");
            }
            if ("data".equals(key)) dataConstructor = callback;
        }

        RuntimeHash state = new RuntimeHash();
        state.put(MARKER_KEY, new RuntimeScalar(WIZARD_MARKER));
        for (int i = 0; i < args.size(); i += 2) {
            if ("set".equals(args.get(i).toString())) state.put("set", args.get(i + 1));
        }
        if (dataConstructor != null) state.put("data", dataConstructor);
        RuntimeScalar wizard = ReferenceOperators.bless(
                state.createReferenceWithTrackedElements(), new RuntimeScalar(WIZARD_CLASS));
        return wizard.getList();
    }

    /** Attach a wizard and its constructor result to a scalar variable. */
    public static RuntimeList cast(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            throw new IllegalArgumentException("Usage: cast variable, wizard, [data ...]");
        }
        RuntimeScalar target = args.get(0);
        RuntimeHash wizard = requireWizard(args.get(1));
        Object wizardIdentity = wizard;
        if (target.hasVariableMagic(wizardIdentity)) return new RuntimeScalar(1).getList();

        RuntimeScalar data = null;
        RuntimeScalar constructor = wizard.get("data");
        if (constructor != null) {
            RuntimeArray callbackArgs = new RuntimeArray();
            callbackArgs.add(target.createReference());
            for (int i = 2; i < args.size(); i++) callbackArgs.add(args.get(i));
            RuntimeList result = RuntimeCode.apply(
                    constructor, callbackArgs, RuntimeContextType.SCALAR);
            data = result.isEmpty() ? new RuntimeScalar() : (RuntimeScalar) result.elements.get(0);
        }
        target.attachVariableMagic(wizardIdentity, data);
        return new RuntimeScalar(1).getList();
    }

    /** Return the data constructor result, or an empty list when no data exists. */
    public static RuntimeList getdata(RuntimeArray args, int ctx) {
        if (args.size() != 2) {
            throw new IllegalArgumentException("Usage: getdata variable, wizard");
        }
        RuntimeScalar target = args.get(0);
        RuntimeHash wizard = requireWizard(args.get(1));
        if (!target.hasVariableMagic(wizard)) return new RuntimeList();
        RuntimeScalar data = target.getVariableMagicData(wizard);
        return data == null ? new RuntimeList() : data.getList();
    }

    /** Remove one wizard from a scalar variable. */
    public static RuntimeList dispell(RuntimeArray args, int ctx) {
        if (args.size() != 2) {
            throw new IllegalArgumentException("Usage: dispell variable, wizard");
        }
        RuntimeHash wizard = requireWizard(args.get(1));
        return new RuntimeScalar(args.get(0).detachVariableMagic(wizard) ? 1 : 0).getList();
    }

    private static RuntimeHash requireWizard(RuntimeScalar value) {
        int blessId = RuntimeScalarType.blessedId(value);
        if (!RuntimeScalarType.isReference(value) || blessId == 0
                || !WIZARD_CLASS.equals(NameNormalizer.getBlessStr(blessId))) {
            throw new IllegalArgumentException("Variable::Magic: invalid wizard");
        }
        RuntimeHash wizard = value.hashDeref();
        RuntimeScalar marker = wizard.get(MARKER_KEY);
        if (marker == null || marker.value != WIZARD_MARKER) {
            throw new IllegalArgumentException("Variable::Magic: invalid wizard");
        }
        return wizard;
    }
}
