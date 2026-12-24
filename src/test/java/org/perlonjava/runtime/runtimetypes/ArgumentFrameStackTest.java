package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class ArgumentFrameStackTest {
    @Test
    void unrelatedArgumentSlotCleanupDoesNotMaterializeAStagedFrame() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeCode.CallArguments staged = RuntimeCode.newCallArguments(0);
            ExecutionRuntimeState state = runtime.executionState();
            state.argsStack.pushStaged(staged);
            state.argumentAliasOwnerFrames.push(new java.util.ArrayList<>());
            RuntimeCode.argumentArraySlotRemoved(new RuntimeArray(), new RuntimeScalar(1));
            assertNull(staged.materializedArgumentsIfPresent());
            state.argumentAliasOwnerFrames.pop();
            assertNull(state.argsStack.popIfMaterialized());
            staged.finish();
        }
    }

    @Test
    void inspectingAnOuterFrameDoesNotMaterializeTheInnerFrame() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeCode.CallArguments outer = RuntimeCode.newCallArguments(1);
            RuntimeCode.CallArguments inner = RuntimeCode.newCallArguments(1);
            outer.add(new RuntimeScalar(4));
            inner.add(new RuntimeScalar(5));
            ArgumentFrameStack stack = runtime.executionState().argsStack;
            stack.pushStaged(outer);
            stack.pushStaged(inner);
            RuntimeArray outerObserved = RuntimeCode.getCallerArgs();
            assertNotNull(outerObserved);
            assertSame(outerObserved, outer.materializedArgumentsIfPresent());
            assertNull(inner.materializedArgumentsIfPresent());
            assertNull(stack.popIfMaterialized());
            assertSame(outer.materializedArgumentsIfPresent(), stack.popIfMaterialized());
            inner.finish();
            outer.finish();
        }
    }

    @Test
    void unobservedStagedFrameIsPoppedWithoutAnArray() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeCode.CallArguments staged = RuntimeCode.newCallArguments(1);
            staged.add(new RuntimeScalar(7));
            ArgumentFrameStack stack = runtime.executionState().argsStack;
            stack.pushStaged(staged);
            assertFalse(stack.contains(new RuntimeArray()));
            assertFalse(stack.contains(null));
            assertNull(staged.materializedArgumentsIfPresent());
            assertNull(stack.popIfMaterialized());
            assertNull(staged.materializedArgumentsIfPresent());
            staged.finish();
        }
    }

    @Test
    void observationMaterializesOneStableArrayWithAliasedSlots() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar argument = new RuntimeScalar(7);
            RuntimeCode.CallArguments staged = RuntimeCode.newCallArguments(1);
            staged.add(argument);
            ArgumentFrameStack stack = runtime.executionState().argsStack;
            stack.pushStaged(staged);
            RuntimeArray observed = stack.peek();
            assertSame(observed, stack.iterator().next());
            assertSame(argument, observed.elements.get(0));
            assertFalse(observed.argumentFramesTracked);
            assertTrue(stack.contains(observed));
            assertTrue(observed.argumentFramesTracked);
            assertEquals(1, observed.activeArgumentFrames);
            assertSame(observed, stack.popIfMaterialized());
            assertEquals(0, observed.activeArgumentFrames);
            staged.finish();
        }
    }

    @Test
    void directArrayFramesAreCountedOnlyAfterPositiveMembershipQuery() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            ArgumentFrameStack stack = runtime.executionState().argsStack;
            RuntimeArray arguments = new RuntimeArray();

            stack.push(arguments);
            assertFalse(arguments.argumentFramesTracked);
            assertEquals(0, arguments.activeArgumentFrames);
            assertTrue(stack.contains(arguments));
            assertEquals(1, arguments.activeArgumentFrames);

            stack.push(arguments);
            assertEquals(2, arguments.activeArgumentFrames);
            assertSame(arguments, stack.popIfMaterialized());
            assertEquals(1, arguments.activeArgumentFrames);
            assertSame(arguments, stack.popIfMaterialized());
            assertEquals(0, arguments.activeArgumentFrames);
            assertFalse(stack.contains(arguments));
        }
    }
}
