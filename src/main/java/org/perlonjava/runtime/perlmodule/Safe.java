package org.perlonjava.runtime.perlmodule;

import org.perlonjava.frontend.parser.SafeSourceScanner;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

/** Lexical support for the bundled Safe compatibility module. */
public final class Safe extends PerlModuleBase {
    private Safe() {
        super("Safe", false);
    }

    public static void initialize() {
        try {
            new Safe().registerMethod("_mask_scan_source", "maskScanSource", null);
        } catch (NoSuchMethodException exception) {
            throw new IllegalStateException("Unable to register the Safe source scanner", exception);
        }
    }

    public static RuntimeList maskScanSource(RuntimeArray args, int context) {
        return new RuntimeScalar(SafeSourceScanner.maskText(args.getFirst().toString())).getList();
    }
}
