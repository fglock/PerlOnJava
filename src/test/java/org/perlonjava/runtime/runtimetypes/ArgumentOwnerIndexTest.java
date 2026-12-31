package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class ArgumentOwnerIndexTest {
    @Test
    void argumentProofDoesNotVisitExcludedOwnersEvenWithStaleCandidates() {
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            SnapshotCountingHash value = new SnapshotCountingHash();
            var excluded = List.of(PerlOwnerSlot.Kind.ARGUMENT_ALIAS, PerlOwnerSlot.Kind.ARGUMENT_VALUE,
                    PerlOwnerSlot.Kind.RETURN_VALUE, PerlOwnerSlot.Kind.ACTIVE_CODE,
                    PerlOwnerSlot.Kind.TEMPORARY_ROOT, PerlOwnerSlot.Kind.IO_RESOURCE_HOLDER);
            var slots = new ArrayList<PerlOwnerSlot>();
            var durable = new PerlOwnerSlot(PerlOwnerSlot.Kind.PACKAGE_AGGREGATE_SLOT);
            try {
                for (int i = 0; i < 8_192; i++) {
                    var slot = new PerlOwnerSlot(excluded.get(i % excluded.size()));
                    slot.transferTo(value);
                    slots.add(slot);
                }

                assertFalse(value.hasIndependentPerlOwnerSlotForArgument());
                for (int i = 0; i < 8; i++) {
                    var slot = new PerlOwnerSlot(PerlOwnerSlot.Kind.SCALAR_CELL);
                    // The slot has no current scalar owner.
                    slot.acquireCountedIdentity(value);
                    slots.add(slot);
                }

                assertFalse(value.hasIndependentPerlOwnerSlotForArgument());
                durable.acquireNativeOwner(value);
                for (int i = 0; i < 16; i++) {
                    assertTrue(value.hasIndependentPerlOwnerSlotForArgument());
                }
                durable.release();
                assertFalse(value.hasIndependentPerlOwnerSlotForArgument());
                assertEquals(0, value.fullSnapshotSlots,
                        "the argument query must not scan the full owner ledger");
            } finally {
                durable.release();
                slots.forEach(PerlOwnerSlot::release);
            }
        }
    }

    @Test
    void existingCandidateTracksCaptureLivenessWithoutReinstallingTheSlot() {
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash value = new RuntimeHash();
            RuntimeCode closure = new RuntimeCode((args, context) -> new RuntimeScalar().getList(), null);
            var capture = new PerlOwnerSlot(PerlOwnerSlot.Kind.SCALAR_CAPTURE);
            var active = new PerlOwnerSlot(PerlOwnerSlot.Kind.ACTIVE_CODE);
            capture.acquireCaptureIdentity(value, closure);
            try {
                assertFalse(value.hasIndependentPerlOwnerSlotForArgument());
                active.acquireActiveCodeIdentity(closure);
                assertTrue(value.hasIndependentPerlOwnerSlotForArgument());
                active.release();
                assertFalse(value.hasIndependentPerlOwnerSlotForArgument());
            } finally {
                active.release();
                capture.release();
            }
        }
    }

    @Test
    void reclassifiedCountedCellAndWeakTransitionsPreserveArgumentProof() {
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash value = new RuntimeHash();
            RuntimeScalar cell = new RuntimeScalar();
            cell.localBindingExists = true;
            cell.set(value.createReference());
            var slot = cell.countedOwnerSlot();
            try {
                assertNotNull(slot);
                assertEquals(PerlOwnerSlot.Kind.SCALAR_CELL, slot.kind());
                assertTrue(value.hasIndependentPerlOwnerSlotForArgument());
                slot.reclassifyCountedIdentity(PerlOwnerSlot.Kind.RETURN_VALUE);
                assertFalse(value.hasIndependentPerlOwnerSlotForArgument());
                slot.reclassifyCountedIdentity(PerlOwnerSlot.Kind.SCALAR_CELL);
                assertTrue(value.hasIndependentPerlOwnerSlotForArgument());
                WeakRefRegistry.weaken(cell);
                assertFalse(value.hasIndependentPerlOwnerSlotForArgument());
            } finally {
                cell.set(RuntimeScalarCache.scalarUndef);
            }
        }
    }

    private static final class SnapshotCountingHash extends RuntimeHash {
        private long fullSnapshotSlots;

        @Override
        synchronized PerlOwnerSlot[] ownerSlotArraySnapshot() {
            PerlOwnerSlot[] result = super.ownerSlotArraySnapshot();
            fullSnapshotSlots += result.length;
            return result;
        }
    }
}
