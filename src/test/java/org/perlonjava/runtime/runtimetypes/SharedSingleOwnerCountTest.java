package org.perlonjava.runtime.runtimetypes;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

@Tag("unit")
class SharedSingleOwnerCountTest {
    @Test
    void sharesOneOwnerCountAndPromotesWithoutChangingOtherReferents() throws Exception {
        RuntimeScalar referent = new RuntimeScalar(42);
        RuntimeScalar otherReferent = new RuntimeScalar(43);
        PerlOwnerSlot first = new PerlOwnerSlot(PerlOwnerSlot.Kind.TEMPORARY_ROOT);
        PerlOwnerSlot second = new PerlOwnerSlot(PerlOwnerSlot.Kind.TEMPORARY_ROOT);
        PerlOwnerSlot other = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARGUMENT_ALIAS);
        PerlOwnerSlot separate = new PerlOwnerSlot(PerlOwnerSlot.Kind.TEMPORARY_ROOT);
        Field counts = RuntimeBase.class.getDeclaredField("ownerSlotCounts");
        counts.setAccessible(true);

        referent.addOwnerSlot(first);
        otherReferent.addOwnerSlot(separate);
        assertSame(counts.get(referent), counts.get(otherReferent));
        referent.addOwnerSlot(second);
        assertNotSame(counts.get(referent), counts.get(otherReferent));
        assertEquals(2, referent.ownerSlotCount(PerlOwnerSlot.Kind.TEMPORARY_ROOT));
        assertEquals(1, otherReferent.ownerSlotCount(PerlOwnerSlot.Kind.TEMPORARY_ROOT));
        referent.addOwnerSlot(other);
        assertEquals(1, referent.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS));
        referent.removeOwnerSlot(first);
        referent.removeOwnerSlot(second);
        referent.removeOwnerSlot(other);
        for (PerlOwnerSlot.Kind kind : PerlOwnerSlot.Kind.values()) {
            assertEquals(0, referent.ownerSlotCount(kind), kind.toString());
        }
        otherReferent.removeOwnerSlot(separate);
        assertNull(counts.get(otherReferent));
    }
}
