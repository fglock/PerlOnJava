package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class RuntimeArrayPrependOwnerTest {
    @Test
    void prependedReferenceIsOwnedByTheDestinationArray() {
        try (PerlRuntime.Binding ignored = new PerlRuntime().bind()) {
            RuntimeArray array = new RuntimeArray();
            array.localBindingExists = true;
            RuntimeScalar existing = new RuntimeScalar(7);
            array.elements.add(existing);
            RuntimeHash referent = new RuntimeHash();

            assertEquals(2, RuntimeArray.unshift(array, referent.createAnonymousReference()).getInt());

            RuntimeScalar inserted = array.elements.getFirst();
            PerlOwnerSlot owner = inserted.countedOwnerSlot();
            assertSame(existing, array.elements.getLast());
            assertSame(array, owner.countedAggregateOwner());
            assertTrue(inserted.hasCurrentAggregateElementPerlStorageOwner(referent, owner));
            assertEquals(1, referent.refCount);
        }
    }

    @Test
    void prependingDoesNotRefreshExistingPackageSlots() {
        try (PerlRuntime.Binding ignored = new PerlRuntime().bind()) {
            RuntimeArray array = GlobalVariable.getGlobalArray("main::prepend_owner_slots");
            RefreshGuard[] existing = new RefreshGuard[2048];
            for (int index = 0; index < existing.length; index++) {
                RefreshGuard cell = new RefreshGuard(index);
                existing[index] = cell;
                array.elements.add(cell);
                cell.rejectRefresh = true;
            }

            RuntimeHash referent = new RuntimeHash();
            RuntimeArray.unshift(array, referent.createAnonymousReference());

            assertEquals(existing.length + 1, array.size());
            assertSame(array, array.elements.getFirst().countedOwnerSlot().countedAggregateOwner());
            assertSame(existing[0], array.elements.get(1));
            assertSame(existing[existing.length - 1], array.elements.getLast());
        }
    }

    private static final class RefreshGuard extends RuntimeScalar {
        private boolean rejectRefresh;

        RefreshGuard(int value) {
            super(value);
        }

        @Override
        void refreshUntrackedReferenceOwner() {
            if (rejectRefresh) throw new AssertionError("unshift refreshed a pre-existing package slot");
            super.refreshUntrackedReferenceOwner();
        }
    }
}
