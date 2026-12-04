package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class LazyCountedIdentityReleaseTest {
    private static RuntimeHash invocant() {
        RuntimeHash value = new RuntimeHash();
        value.setTrackedRefCount(0);
        value.blessId = NameNormalizer.getBlessId("LazyRelease::Invocant");
        return value;
    }

    @Test
    void nonFinalHoldRetiresWithoutCarryingAPendingRelease() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash value = invocant();
            RuntimeScalar source = new RuntimeScalar();
            source.set(value.createAnonymousReference());
            RuntimeBase first = RuntimeCode.acquireMethodInvocantHold(source);
            RuntimeBase second = RuntimeCode.acquireMethodInvocantHold(source);
            assertEquals(3, value.refCount);
            RuntimeCode.releaseMethodInvocantHold(first);
            assertEquals(2, value.refCount);
            assertEquals(1, value.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE));
            assertEquals(0, runtime.positiveOwnerSlotReferentCount(value));
            MortalList.flush();
            assertEquals(2, value.refCount);
            RuntimeCode.releaseMethodInvocantHold(second);
            assertEquals(1, value.refCount);
            assertEquals(0, value.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE));
        }
    }

    @Test
    void lazyRetirementReservesIncreasingSequencesAndIsIdempotent() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash value = invocant();
            RuntimeScalar source = new RuntimeScalar();
            source.set(value.createAnonymousReference());
            RuntimeScalar other = new RuntimeScalar();
            other.set(source);
            RuntimeCode.acquireMethodInvocantHold(source);
            PerlOwnerSlot slot = value.ownerSlotSnapshot().stream()
                    .filter(candidate -> candidate.kind() == PerlOwnerSlot.Kind.ARGUMENT_VALUE)
                    .findFirst().orElseThrow();
            assertTrue(slot.isActive());
            long sequence = slot.retireCountedIdentityLazily();
            assertTrue(sequence > 0);
            assertFalse(slot.isActive());
            assertEquals(0, slot.retireCountedIdentityLazily());
            PerlOwnerSlot.PendingRelease pending =
                    slot.pendingReleaseForRetiredIdentity(sequence, value);
            assertEquals(sequence, pending.sequence());
            assertEquals(PerlOwnerSlot.Kind.ARGUMENT_VALUE, pending.kind());
            assertFalse(pending.isCompleted());
        }
    }
}
