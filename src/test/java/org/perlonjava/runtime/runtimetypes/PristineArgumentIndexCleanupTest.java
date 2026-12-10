package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class PristineArgumentIndexCleanupTest {
    @Test
    void nestedUnindexedFramesLeaveTheCallerIndexIntact() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar callerCell = new RuntimeScalar(42);
            RuntimeArray callerArguments = new RuntimeArray();
            callerArguments.elements.add(callerCell);
            ExecutionRuntimeState state = runtime.executionState();
            RuntimeCode.pushArgs(callerArguments);
            try {
                Object callerFrame = state.pristineArgsStack.peek();
                assertTrue(RuntimeCode.isCurrentArgumentAlias(callerCell));
                assertEquals(1, state.pristineArgsIdentityIndex.size());
                int nested = 0;
                try {
                    for (; nested < 64; nested++) {
                        RuntimeCode.pushArgs(new RuntimeArray());
                    }
                    assertFalse(RuntimeCode.isCurrentArgumentAlias(callerCell));
                    assertEquals(1, state.pristineArgsIdentityIndex.size());
                } finally {
                    while (nested-- > 0) RuntimeCode.popArgs();
                }
                assertSame(callerFrame, state.pristineArgsStack.peek());
                assertTrue(RuntimeCode.isCurrentArgumentAlias(callerCell));
            } finally {
                RuntimeCode.popArgs();
            }
            assertTrue(state.pristineArgsStack.isEmpty());
            assertTrue(state.pristineArgsIdentityIndex.isEmpty());
        }
    }
}
