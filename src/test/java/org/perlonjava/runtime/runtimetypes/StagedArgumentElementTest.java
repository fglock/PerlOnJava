package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class StagedArgumentElementTest {
    @Test
    void existingSlotsStayAliasedWithoutMaterializingTheArray() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar first = new RuntimeScalar(3);
            RuntimeScalar second = new RuntimeScalar(4);
            RuntimeCode.CallArguments staged = RuntimeCode.newCallArguments(2);
            staged.add(first);
            staged.add(second);
            ArgumentFrameStack stack = runtime.executionState().argsStack;
            stack.pushStaged(staged);
            Object frame = RuntimeCode.captureArgumentFrame(null);
            assertSame(first, RuntimeCode.getArgumentElement(frame, 0));
            assertSame(second, RuntimeCode.getArgumentElement(frame, -1));
            assertSame(second, RuntimeCode.getArgumentElement(frame, new RuntimeScalar(1)));
            assertNull(staged.materializedArgumentsIfPresent());
            RuntimeCode.getArgumentElement(frame, 3).set(9);
            assertNotNull(staged.materializedArgumentsIfPresent());
            assertSame(first, staged.materializedArgumentsIfPresent().elements.get(0));
            stack.popIfMaterialized();
            staged.finish();
        }
    }
}
