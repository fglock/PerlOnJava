package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class UntrackedOwnerRecheckAfterEmptyTest {
    private static final class ObservedScalar extends RuntimeScalar {
        int refreshes;

        @Override
        void refreshUntrackedReferenceOwner() {
            refreshes++;
            super.refreshUntrackedReferenceOwner();
        }
    }

    @Test
    void anEmptyRecheckDoesNotSkipLaterLiveContainerOwnerWork() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeArray parent = new RuntimeArray();
            parent.recheckUntrackedScalarValueOwnersIfUnowned();
            parent.recheckUntrackedScalarValueOwnersIfUnowned();

            RuntimeScalar referent = new RuntimeScalar("value");
            ObservedScalar element = new ObservedScalar();
            element.type = RuntimeScalarType.REFERENCE;
            element.value = referent;
            int mark = MyVarCleanupStack.pushMark();
            MyVarCleanupStack.register(element);
            try {
                parent.elements.add(element);
                element.refreshUntrackedReferenceOwner();
                PerlOwnerSlot owner = element.untrackedReferenceOwnerSlot();
                assertNotNull(owner);
                assertSame(referent, owner.referent());
                element.refreshes = 0;
                parent.recheckUntrackedScalarValueOwnersIfUnowned();
                assertTrue(element.refreshes > 0, "the parent must recheck its indexed owner");
                assertTrue(owner.isActive());
                assertSame(referent, owner.referent());
            } finally {
                MortalList.scopeExitCleanupArray(parent);
                RuntimeScalar.scopeExitCleanup(element);
                MyVarCleanupStack.unregister(element);
                MyVarCleanupStack.popMark(mark);
            }
        }
    }
}
