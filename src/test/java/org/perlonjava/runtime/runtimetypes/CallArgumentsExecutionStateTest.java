package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class CallArgumentsExecutionStateTest {
    @Test
    void explicitExecutionStateOwnsTheArgumentFrame() {
        PerlRuntime outer = new PerlRuntime();
        PerlRuntime nested = new PerlRuntime();
        try (PerlRuntime.Binding ignored = outer.bind()) {
            RuntimeCode.CallArguments arguments;
            try (PerlRuntime.Binding nestedBinding = nested.bind()) {
                arguments = RuntimeCode.newCallArguments(0, outer.executionState());
                assertEquals(java.util.List.of(arguments), outer.executionState().callArgumentFrames);
                assertTrue(nested.executionState().callArgumentFrames.isEmpty());
            }
            arguments.finish();
            assertTrue(outer.executionState().callArgumentFrames.isEmpty());
        }
    }
}
