package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class FreshOwnerSlotCountsTest {
    @Test
    void freshReferentTracksEachOwnerAcrossReleaseAndReacquisition() {
        try (PerlRuntime.Binding ignored = new PerlRuntime().bind()) {
            RuntimeArray referent = new RuntimeArray();
            for (PerlOwnerSlot.Kind kind : PerlOwnerSlot.Kind.values()) {
                assertEquals(0, referent.ownerSlotCount(kind));
            }

            PerlOwnerSlot packageOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.PACKAGE_AGGREGATE_SLOT);
            PerlOwnerSlot aliasOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARGUMENT_ALIAS);
            try {
                packageOwner.acquirePackageAggregateIdentity(referent);
                aliasOwner.acquireArgumentAliasIdentity(referent);
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.PACKAGE_AGGREGATE_SLOT));
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS));
                aliasOwner.release();
                assertEquals(0, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS));
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.PACKAGE_AGGREGATE_SLOT));
                aliasOwner.acquireArgumentAliasIdentity(referent);
                assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS));
            } finally {
                aliasOwner.release();
                packageOwner.release();
            }
            for (PerlOwnerSlot.Kind kind : PerlOwnerSlot.Kind.values()) {
                assertEquals(0, referent.ownerSlotCount(kind));
            }
        }
    }
}
