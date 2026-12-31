package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.MouseObjectConstructor;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

/** Registers the native-like dispatch for Mouse's otherwise pure-Perl constructor. */
public final class MouseObject {
    private MouseObject() {}

    public static void initialize() {
        try {
            var method = RuntimeCode.lookup.findStatic(
                    MouseObjectConstructor.class, "construct", RuntimeCode.methodType);
            RuntimeCode code = new RuntimeCode(method, null, null);
            code.isStatic = true;
            code.packageName = "Mouse::Object";
            code.subName = "new";
            GlobalVariable.getGlobalCodeRef("Mouse::Object::new").set(new RuntimeScalar(code));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to register the Mouse constructor", e);
        }
    }
}
