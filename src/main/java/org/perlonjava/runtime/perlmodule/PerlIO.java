package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.io.EncodingLayer;
import org.perlonjava.runtime.io.IOLayer;
import org.perlonjava.runtime.io.LayeredIOHandle;
import org.perlonjava.runtime.io.ScalarBackedIO;
import org.perlonjava.runtime.runtimetypes.*;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;

/**
 * The Re class provides functionalities similar to the Perl re module.
 */
public class PerlIO extends PerlModuleBase {

    /**
     * Constructor initializes the module.
     */
    public PerlIO() {
        super("PerlIO", true);
    }

    /**
     * Static initializer to set up the module.
     */
    public static void initialize() {
        PerlIO perlio = new PerlIO();
        try {
            perlio.registerMethod("PerlIO::Layer::find", "find", "$");
            perlio.registerMethod("get_layers", "*;@");
            perlio.registerMethod("F_UTF8", "F_UTF8", "");
            perlio.registerMethod("import", "importPerlIO", null);
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing PerlIO method: " + e.getMessage());
        }
    }

    /**
     * Placeholder method to PerlIO::Layer->find.
     *
     * @param args The arguments passed to the method.
     * @param ctx  The context in which the method is called.
     * @return Empty list
     */
    public static RuntimeList find(RuntimeArray args, int ctx) {
        return scalarTrue.getList();
    }

    /**
     * PerlIO's import method deliberately ignores layer-looking arguments.
     * In particular, they are data and must never be evaluated as Perl code.
     * Defining the method here also prevents dispatch from falling through to
     * UNIVERSAL::import, whose stricter export contract is unrelated.
     */
    public static RuntimeList importPerlIO(RuntimeArray args, int ctx) {
        return new RuntimeList();
    }

    private static final int PERLIO_F_UTF8 = 0x00000800;

    /** PerlIO layer flag used to report UTF-8 encoded data. */
    public static RuntimeList F_UTF8(RuntimeArray args, int ctx) {
        return new RuntimeScalar(PERLIO_F_UTF8).getList();
    }

    // PerlIO::get_layers($fh, @options) implementation.
    public static RuntimeList get_layers(RuntimeArray args, int ctx) {
        RuntimeIO fh = args.get(0).getRuntimeIO();
        if (fh == null) {
            throw new PerlCompilerException("Not a GLOB reference");
        }
        if (fh instanceof TieHandle) {
            // Tied handles don't have PerlIO layers; return empty list
            // (Perl 5 returns empty list for tied handles)
            return new RuntimeArray().getList();
        }

        boolean details = false;
        for (int i = 1; i + 1 < args.size(); i += 2) {
            if ("details".equals(args.get(i).toString())) {
                details = args.get(i + 1).getBoolean();
            }
        }

        RuntimeArray layers = new RuntimeArray();
        addLayerResult(layers, isScalarBacked(fh) ? "scalar" : "unix", 0, details);
        if (fh.ioHandle instanceof LayeredIOHandle layeredIOHandle) {
            for (IOLayer layer : layeredIOHandle.activeLayers) {
                int flags = layer instanceof EncodingLayer ? PERLIO_F_UTF8 : 0;
                addLayerResult(layers, layer.getLayerName(), flags, details);
            }
        }
        return layers.getList();
    }

    private static void addLayerResult(RuntimeArray layers, String name, int flags,
                                       boolean details) {
        RuntimeArray.push(layers, new RuntimeScalar(name));
        if (details) {
            RuntimeArray.push(layers, new RuntimeScalar(""));
            RuntimeArray.push(layers, new RuntimeScalar(flags));
        }
    }

    private static boolean isScalarBacked(RuntimeIO fh) {
        if (fh.ioHandle instanceof ScalarBackedIO) {
            return true;
        }
        if (fh.ioHandle instanceof LayeredIOHandle layeredIOHandle) {
            return layeredIOHandle.getDelegate() instanceof ScalarBackedIO;
        }
        return false;
    }
}
