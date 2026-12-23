package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class MyVarCleanupRegistrationQueryCacheTest {
    @Test
    void cachedRegistrationHitIsInvalidatedWhenTheScopeChanges() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            ExecutionRuntimeState state = runtime.executionState();
            RuntimeArray lexical = new RuntimeArray();

            assertFalse(MyVarCleanupStack.isRegistered(lexical));
            assertSame(null, state.lastRegisteredMyVarQuery,
                    "negative lookups must not retain transient cells");

            int mark = MyVarCleanupStack.pushMark();
            MyVarCleanupStack.register(lexical);
            assertTrue(MyVarCleanupStack.isRegistered(lexical));
            assertSame(lexical, state.lastRegisteredMyVarQuery);
            assertTrue(MyVarCleanupStack.isRegistered(lexical));

            MyVarCleanupStack.unregister(lexical);
            assertFalse(MyVarCleanupStack.isRegistered(lexical));

            MyVarCleanupStack.register(lexical);
            assertTrue(MyVarCleanupStack.isRegistered(lexical));
            MyVarCleanupStack.popMark(mark);
            assertFalse(MyVarCleanupStack.isRegistered(lexical));

            MyVarCleanupStack.register(lexical);
            assertTrue(MyVarCleanupStack.isRegistered(lexical));
            RuntimeArray replacement = new RuntimeArray();
            MyVarCleanupStack.replace(lexical, replacement);
            assertFalse(MyVarCleanupStack.isRegistered(lexical));
            assertTrue(MyVarCleanupStack.isRegistered(replacement));
            MyVarCleanupStack.popMark(mark);
        }
    }
}
