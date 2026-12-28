package org.perlonjava.runtime.perlmodule;

import org.perlonjava.frontend.parser.ParserExtensionRegistry;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/** Compile-time lexical binding support for the bundled autobox pragma. */
public final class autobox extends PerlModuleBase {
    public autobox() {
        super("autobox", false);
    }

    public static void initialize() {
        autobox module = new autobox();
        try {
            module.registerMethod("_apply_parser_bindings", "applyParserBindings", "@");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing autobox runtime bridge", e);
        }
    }

    public static RuntimeList applyParserBindings(RuntimeArray args, int context) {
        boolean enabled = RuntimeArray.shift(args).getBoolean();
        ParserExtensionRegistry.applyDynamicAutoboxImport(enabled, args.getList());
        return scalarUndef.getList();
    }
}
