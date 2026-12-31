package org.perlonjava.runtime;

import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import static org.perlonjava.runtime.runtimetypes.RuntimeContextType.SCALAR;

/** Native-call implementation outside the package for Perl-visible module frames. */
public final class MouseObjectConstructor {
    private MouseObjectConstructor() {}

    public static RuntimeList construct(RuntimeArray args, int ctx) {
        return RuntimeCode.withoutCurrentNativeCallerFrame(() -> constructObject(args));
    }

    private static RuntimeList constructObject(RuntimeArray args) {
        if (args.isEmpty()) {
            throw new PerlCompilerException("Usage: Mouse::Object::new(klass, ...)");
        }

        RuntimeScalar invocant = args.getFirst();
        RuntimeArray parameters = new RuntimeArray(args.size() - 1);
        for (int i = 1; i < args.size(); i++) {
            args.get(i).setArrayOfAlias(parameters);
        }

        // Dispatch directly from Java so BUILDARGS observes the constructor's
        // caller at the same depth as in Mouse XS.
        RuntimeScalar builtArgs = RuntimeCode.call(
                invocant, new RuntimeScalar("BUILDARGS"), null, parameters, SCALAR).scalar();
        if (RuntimeScalarType.effectiveType(builtArgs) != RuntimeScalarType.HASHREFERENCE) {
            throw new PerlCompilerException("BUILDARGS did not return a HASH reference");
        }

        RuntimeScalar meta = RuntimeCode.call(
                invocant, new RuntimeScalar("meta"), null, new RuntimeArray(), SCALAR).scalar();
        RuntimeArray objectArgs = new RuntimeArray(1);
        builtArgs.setArrayOfAlias(objectArgs);
        return RuntimeCode.call(meta, new RuntimeScalar("new_object"), null, objectArgs, SCALAR);
    }
}
