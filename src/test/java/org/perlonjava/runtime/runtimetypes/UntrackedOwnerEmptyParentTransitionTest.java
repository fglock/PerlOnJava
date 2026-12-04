package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class UntrackedOwnerEmptyParentTransitionTest {
    private static final class ObservedArray extends RuntimeArray {
        int additions;
        int removals;

        @Override
        synchronized boolean addUntrackedScalarContainerOwnerSlot(PerlOwnerSlot slot) {
            additions++;
            return super.addUntrackedScalarContainerOwnerSlot(slot);
        }

        @Override
        synchronized void removeUntrackedScalarContainerOwnerSlot(PerlOwnerSlot slot) {
            removals++;
            super.removeUntrackedScalarContainerOwnerSlot(slot);
        }
    }

    @Test
    void emptyAndReattachedParentsKeepTheLiveOwnerAndRetireOldIndexes() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar referent = new RuntimeScalar("value");
            PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.UNTRACKED_REFERENCE);
            owner.acquireUntrackedIdentity(referent);
            ObservedArray first = new ObservedArray();
            ObservedArray second = new ObservedArray();
            try {
                owner.syncUntrackedContainerOwnerParents(List.of());
                owner.syncUntrackedContainerOwnerParents(List.of(first));
                assertEquals(1, first.additions);
                owner.syncUntrackedContainerOwnerParents(List.of());
                assertEquals(1, first.removals);
                owner.syncUntrackedContainerOwnerParents(List.of());
                assertEquals(1, first.removals);
                owner.syncUntrackedContainerOwnerParents(List.of(second));
                assertEquals(1, second.additions);
                assertSame(referent, owner.referent());
                assertTrue(owner.isActive());
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.UNTRACKED_REFERENCE));
            } finally {
                owner.release();
            }
            assertEquals(1, second.removals);
            assertEquals(0, referent.ownerSlotCount(PerlOwnerSlot.Kind.UNTRACKED_REFERENCE));
        }
    }
}
