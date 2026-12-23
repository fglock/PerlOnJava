package org.perlonjava.runtime.runtimetypes;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A list-assignment queue owned by an outer frame is not statement-boundary
 * work for the frames nested below it. Boundaries in those frames must stop
 * paying for it, and the owning frame must still drain it.
 */
@Tag("unit")
class MortalListOuterFrameQueueBoundaryTest {
    @Test
    void nestedBoundariesDoNoWorkWhileOnlyAnOuterFrameWaits() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            LifecycleRuntimeState state = runtime.lifecycleState;
            List<String> released = new ArrayList<>();
            RuntimeCode caller = code();
            RuntimeCode callee = code();
            RuntimeCode nested = code();
            RuntimeCode.pushActiveCode(caller);
            RuntimeCode.pushActiveCode(callee);

            RuntimeArray rhs = transientRhs("held", released);
            MortalList.deferTransientListAssignmentRhs(rhs);
            assertTrue(state.boundaryWorkRegistered.get(),
                    "queueing a list-assignment copy registers boundary work");

            MortalList.flushStatementBoundary();
            assertFalse(state.boundaryWorkRegistered.get(),
                    "a frame below the owning frame must not keep boundary work registered");

            RuntimeCode.pushActiveCode(nested);
            MortalList.flushStatementBoundary();
            MortalList.flushStatementBoundary();
            assertFalse(state.boundaryWorkRegistered.get(),
                    "further nested boundaries leave the registration dropped");
            RuntimeCode.popActiveCode(nested);
            assertFalse(state.boundaryWorkRegistered.get(),
                    "returning to a frame that is still below the owner changes nothing");

            assertTrue(rhs.transientListAssignmentRhs, "the copy is held throughout");
            assertTrue(released.isEmpty());

            RuntimeCode.popActiveCode(callee);
            assertTrue(state.boundaryWorkRegistered.get(),
                    "returning to the owning frame registers its queue again");
            MortalList.flushStatementBoundary();

            assertEquals(List.of("held"), released,
                    "the owning frame drains the queue at its next statement boundary");
            assertFalse(state.boundaryWorkRegistered.get());
            RuntimeCode.popActiveCode(caller);
        }
    }

    @Test
    void deeperQueueRegistersAgainAndBothOwnersDrain() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            LifecycleRuntimeState state = runtime.lifecycleState;
            List<String> released = new ArrayList<>();
            RuntimeCode outer = code();
            RuntimeCode middle = code();
            RuntimeCode inner = code();
            RuntimeCode.pushActiveCode(outer);
            RuntimeCode.pushActiveCode(middle);

            MortalList.deferTransientListAssignmentRhs(transientRhs("outer", released));
            MortalList.flushStatementBoundary();
            assertFalse(state.boundaryWorkRegistered.get());

            RuntimeCode.pushActiveCode(inner);
            MortalList.deferTransientListAssignmentRhs(transientRhs("middle", released));
            assertTrue(state.boundaryWorkRegistered.get(),
                    "a new queue registers boundary work while an outer one is parked");
            MortalList.flushStatementBoundary();
            assertTrue(released.isEmpty(), "neither owner has reached a boundary");
            assertFalse(state.boundaryWorkRegistered.get());

            RuntimeCode.popActiveCode(inner);
            assertTrue(state.boundaryWorkRegistered.get());
            MortalList.flushStatementBoundary();
            assertEquals(List.of("middle"), released,
                    "the middle frame drains only its own queue");
            assertFalse(state.boundaryWorkRegistered.get(),
                    "the outer frame's queue is parked again below the middle frame");

            RuntimeCode.popActiveCode(middle);
            MortalList.flushStatementBoundary();
            assertEquals(List.of("middle", "outer"), released);
            RuntimeCode.popActiveCode(outer);
        }
    }

    @Test
    void handoffToCallerSurvivesNestedBoundaries() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            LifecycleRuntimeState state = runtime.lifecycleState;
            List<String> released = new ArrayList<>();
            RuntimeCode outer = code();
            RuntimeCode middle = code();
            RuntimeCode inner = code();
            RuntimeCode sibling = code();
            RuntimeCode.pushActiveCode(outer);
            RuntimeCode.pushActiveCode(middle);
            RuntimeCode.pushActiveCode(inner);

            RuntimeArray rhs = transientRhs("handoff", released);
            MortalList.deferTransientListAssignmentRhs(rhs);
            RuntimeCode.popActiveCode(inner);
            RuntimeCode.popActiveCode(middle);
            assertTrue(state.boundaryWorkRegistered.get(),
                    "a queue handed to the caller is registered boundary work");

            RuntimeCode.pushActiveCode(sibling);
            MortalList.flushStatementBoundary();
            MortalList.flushStatementBoundary();
            assertTrue(released.isEmpty(),
                    "a later call in the caller's statement does not drain the handoff");
            RuntimeCode.popActiveCode(sibling);

            MortalList.flushStatementBoundary();
            assertEquals(List.of("handoff"), released);
            RuntimeCode.popActiveCode(outer);
        }
    }

    private static RuntimeCode code() {
        return new RuntimeCode((args, context) -> new RuntimeScalar().getList(), null);
    }

    private static RuntimeArray transientRhs(String label, List<String> released) {
        RuntimeArray array = new RuntimeArray();
        array.transientListAssignmentRhs = true;
        RecordingScalar cell = new RecordingScalar(label, released);
        cell.markContainerOwner(array);
        array.elements.add(cell);
        return array;
    }

    private static final class RecordingScalar extends RuntimeScalar {
        private final String label;
        private final List<String> released;

        RecordingScalar(String label, List<String> released) {
            this.label = label;
            this.released = released;
        }

        @Override
        void releaseContainerOwner(RuntimeBase expectedOwner) {
            released.add(label);
            super.releaseContainerOwner(expectedOwner);
        }
    }
}
