package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class RuntimeScalarOwnerSlotTest {
    @Test
    void independentScalarCellsKeepTheirIdentitiesAcrossOverwriteAndSameReferentAssignment() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash first = new RuntimeHash();
            RuntimeHash replacement = new RuntimeHash();
            RuntimeScalar left = new RuntimeScalar();
            RuntimeScalar right = new RuntimeScalar();
            RuntimeScalar reference = first.createReference();

            left.set(reference);
            right.set(reference);
            PerlOwnerSlot leftSlot = left.countedOwnerSlot();
            PerlOwnerSlot rightSlot = right.countedOwnerSlot();

            assertNotEquals(leftSlot.identity(), rightSlot.identity());
            assertEquals(2, first.ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL));
            assertEquals(2, first.refCount);
            assertEquals(0, runtime.positiveOwnerSlotReferentCount(first));

            left.set(reference);
            assertSame(leftSlot, left.countedOwnerSlot());
            assertSame(first, leftSlot.referent());
            assertEquals(2, first.ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL));
            assertEquals(2, first.refCount);

            left.set(replacement.createReference());
            assertSame(leftSlot, left.countedOwnerSlot());
            assertSame(replacement, leftSlot.referent());
            assertSame(first, rightSlot.referent());
            assertEquals(1, first.ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL));
            assertEquals(1, replacement.ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL));
            assertEquals(1, first.refCount);

            left.set(new RuntimeScalar());
            assertFalse(leftSlot.isActive());
            assertEquals(0, replacement.ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL));
            assertTrue(rightSlot.isActive());
        }
    }

    @Test
    void arrayRemovalCarriesTheRemovedElementsIdentityUntilItsDecrementDrains() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            MortalList.pushMark();
            RuntimeHash target = new RuntimeHash();
            RuntimeArray array = new RuntimeArray();
            array.push(target.createReference());
            array.push(target.createReference());
            PerlOwnerSlot retainedSlot = array.elements.get(0).countedOwnerSlot();
            PerlOwnerSlot removedSlot = array.elements.get(1).countedOwnerSlot();

            assertNotEquals(retainedSlot.identity(), removedSlot.identity());
            assertEquals(2, target.ownerSlotCount(PerlOwnerSlot.Kind.ARRAY_ELEMENT));
            assertEquals(0, runtime.positiveOwnerSlotReferentCount(target));

            RuntimeScalar removed = RuntimeArray.pop(array);
            RuntimeBase.PendingOwnerRelease pending = runtime.lifecycleState.pendingOwnerReleases.getLast();
            PerlOwnerSlot.PendingRelease release = pending.ownerSlotRelease;

            assertNotNull(release);
            assertEquals(removedSlot.identity(), release.ownerSlotIdentity());
            assertEquals(PerlOwnerSlot.Kind.ARRAY_ELEMENT, release.kind());
            assertFalse(release.isCompleted());
            assertFalse(removed.refCountOwned);
            assertFalse(removedSlot.isActive());
            assertTrue(retainedSlot.isActive());
            assertEquals(1, target.ownerSlotCount(PerlOwnerSlot.Kind.ARRAY_ELEMENT));
            assertEquals(2, target.refCount);

            MortalList.flushAboveMark();
            assertTrue(release.isCompleted());
            assertEquals(1, target.refCount);
            assertTrue(retainedSlot.isActive());
            MortalList.popMark();
        }
    }

    @Test
    void queuedReleaseCannotReleaseANewerValueStoredInTheSameCell() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            RuntimeHash first = new RuntimeHash();
            RuntimeHash next = new RuntimeHash();
            first.localBindingExists = true;
            RuntimeScalar cell = new RuntimeScalar();
            cell.set(first.createReference());
            PerlOwnerSlot slot = cell.countedOwnerSlot();

            MortalList.pushMark();
            MortalList.deferDecrementIfTracked(cell);
            PerlOwnerSlot.PendingRelease release =
                    runtime.lifecycleState.pendingOwnerReleases.getLast().ownerSlotRelease;
            assertNotNull(release);
            assertEquals(slot.identity(), release.ownerSlotIdentity());

            boolean previousSuppression = MortalList.suppressFlush(true);
            try {
                cell.set(next.createReference());
            } finally {
                MortalList.suppressFlush(previousSuppression);
            }
            assertSame(slot, cell.countedOwnerSlot());
            assertSame(next, slot.referent());

            MortalList.flushAboveMark();
            assertTrue(release.isCompleted());
            assertSame(next, slot.referent());
            assertEquals(1, next.ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL));
            assertEquals(0, first.ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL));
            MortalList.popMark();
        }
    }

    @Test
    void scopedCleanupDrainsItsEntriesDuringFlushSuppression() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            MortalList.pushScopeMark();

            RuntimeHash earlier = new RuntimeHash();
            RuntimeScalar earlierOwner = new RuntimeScalar();
            earlierOwner.set(earlier.createReference());
            MortalList.deferDecrementIfTracked(earlierOwner);
            PerlOwnerSlot.PendingRelease earlierRelease =
                    runtime.lifecycleState.pendingOwnerReleases.getLast().ownerSlotRelease;

            MortalList.pushScopeMark();
            RuntimeHash scoped = new RuntimeHash();
            RuntimeScalar scopedOwner = new RuntimeScalar();
            scopedOwner.set(scoped.createReference());
            MortalList.deferDecrementIfTracked(scopedOwner);
            PerlOwnerSlot.PendingRelease scopedRelease =
                    runtime.lifecycleState.pendingOwnerReleases.getLast().ownerSlotRelease;

            boolean previousSuppression = MortalList.suppressFlush(true);
            try {
                MortalList.popScopeMarkAndFlush();
            } finally {
                MortalList.suppressFlush(previousSuppression);
            }

            assertTrue(scopedRelease.isCompleted(),
                    "scope cleanup drains entries created within its mark");
            assertFalse(earlierRelease.isCompleted(),
                    "scope cleanup leaves releases from before its mark pending");
            assertEquals(1, runtime.lifecycleState.pendingOwnerReleases.size());

            MortalList.popScopeMarkAndFlush();
            assertTrue(earlierRelease.isCompleted());
        }
    }

    @Test
    void flushAboveMarkDrainsNestedFramesDuringMarkScopedSuppression() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            MortalList.pushScopeMark();

            RuntimeHash outerTarget = new RuntimeHash();
            RuntimeScalar outerOwner = new RuntimeScalar();
            outerOwner.set(outerTarget.createReference());
            MortalList.deferDecrementIfTracked(outerOwner);
            PerlOwnerSlot.PendingRelease outerRelease =
                    runtime.lifecycleState.pendingOwnerReleases.getLast().ownerSlotRelease;

            int outerSuppression = MortalList.suppressFlushAtCurrentMark();
            try {
                // At the suppressed mark depth, flushAboveMark() and flush() must not drain.
                MortalList.flushAboveMark();
                MortalList.flush();
                assertFalse(outerRelease.isCompleted(),
                        "outer release stays pending at suppressed mark depth");

                // A deeper mark (nested sub/block) must still flush its own entries.
                MortalList.pushScopeMark();
                RuntimeHash innerTarget = new RuntimeHash();
                RuntimeScalar innerOwner = new RuntimeScalar();
                innerOwner.set(innerTarget.createReference());
                MortalList.deferDecrementIfTracked(innerOwner);
                PerlOwnerSlot.PendingRelease innerRelease =
                        runtime.lifecycleState.pendingOwnerReleases.getLast().ownerSlotRelease;

                MortalList.flushAboveMark();
                assertTrue(innerRelease.isCompleted(),
                        "deeper frame flushes its own entries during outer suppression");
                assertFalse(outerRelease.isCompleted(),
                        "outer release remains protected while deeper frame flushes");
                assertEquals(1, runtime.lifecycleState.pending.size());

                // Nested suppression at the deeper mark protects the deeper mark too.
                int innerSuppression = MortalList.suppressFlushAtCurrentMark();
                try {
                    RuntimeHash nestedTarget = new RuntimeHash();
                    RuntimeScalar nestedOwner = new RuntimeScalar();
                    nestedOwner.set(nestedTarget.createReference());
                    MortalList.deferDecrementIfTracked(nestedOwner);
                    PerlOwnerSlot.PendingRelease nestedRelease =
                            runtime.lifecycleState.pendingOwnerReleases.getLast().ownerSlotRelease;

                    MortalList.flushAboveMark();
                    assertFalse(nestedRelease.isCompleted(),
                            "nested suppression protects its own mark depth");
                } finally {
                    MortalList.restoreFlushSuppression(innerSuppression);
                }

                MortalList.flushAboveMark();
                assertEquals(1, runtime.lifecycleState.pending.size(),
                        "restoring outer suppression allows deeper mark to drain");
                MortalList.popMark();
            } finally {
                MortalList.restoreFlushSuppression(outerSuppression);
            }

            MortalList.popScopeMarkAndFlush();
            assertTrue(outerRelease.isCompleted());
            assertEquals(0, runtime.lifecycleState.pending.size());
        }
    }

    @Test
    void hashKeysOwnDistinctElementSlotsEvenWhenTheyStoreTheSameInputScalar() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash target = new RuntimeHash();
            RuntimeHash hash = new RuntimeHash();
            RuntimeScalar reference = target.createReference();
            hash.put("left", reference);
            hash.put("right", reference);

            PerlOwnerSlot left = hash.elements.get("left").countedOwnerSlot();
            PerlOwnerSlot right = hash.elements.get("right").countedOwnerSlot();
            assertNotEquals(left.identity(), right.identity());
            assertEquals(PerlOwnerSlot.Kind.HASH_ELEMENT, left.kind());
            assertEquals(PerlOwnerSlot.Kind.HASH_ELEMENT, right.kind());
            assertEquals(2, target.ownerSlotCount(PerlOwnerSlot.Kind.HASH_ELEMENT));

            WeakRefRegistry.weaken(hash.elements.get("left"));
            assertFalse(left.isActive());
            assertTrue(right.isActive());
            assertEquals(1, target.ownerSlotCount(PerlOwnerSlot.Kind.HASH_ELEMENT));
            assertEquals(1, target.refCount);
        }
    }

    @Test
    void overwritingAWeakHashSlotDoesNotReleaseItsTargetsChildOwners() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            RuntimeHash child = new RuntimeHash();
            RuntimeHash parent = new RuntimeHash();
            parent.put("child", child.createReference());
            RuntimeScalar strongParent = new RuntimeScalar();
            strongParent.set(parent.createReference());
            RuntimeScalar weakChild = child.createReference();
            WeakRefRegistry.weaken(weakChild);

            RuntimeHash observer = new RuntimeHash();
            observer.put("parent", parent.createReference());
            WeakRefRegistry.weaken(observer.elements.get("parent"));
            PerlOwnerSlot childSlot = parent.elements.get("child").countedOwnerSlot();

            observer.put("parent", new RuntimeScalar());

            assertTrue(childSlot.isActive());
            assertTrue(parent.elements.get("child").refCountOwned);
            assertEquals(1, child.refCount);
            assertTrue(strongParent.countedOwnerSlot().isActive());
        }
    }

    @Test
    void finalElementOwnerClearsWeakReferencesWithoutConsultingAStaleRootSnapshot() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            int lexicalMark = MyVarCleanupStack.pushMark();
            try {
                RuntimeArray child = new RuntimeArray();
                RuntimeScalar strong = new RuntimeScalar();
                strong.set(child.createAnonymousReference());
                RuntimeScalar weak = new RuntimeScalar();
                weak.set(strong);
                WeakRefRegistry.weaken(weak);
                RuntimeArray metadata = new RuntimeArray();
                metadata.push(strong);
                RuntimeScalar metadataCell = new RuntimeScalar();
                metadataCell.set(metadata.createAnonymousReference());
                MyVarCleanupStack.register(metadataCell);
                strong.set(new RuntimeScalar(1));
                {
                    metadataCell.set(new RuntimeScalar());

                    assertEquals(RuntimeScalarType.UNDEF, weak.type);
                    assertEquals(RuntimeBase.PerlLifecycleState.DESTROYED, child.perlLifecycleState());
                }
            } finally {
                MyVarCleanupStack.popMark(lexicalMark);
            }
        }
    }

    @Test
    void voidDiscardBorrowsAnActiveCapturedScalarInsteadOfConsumingItsOwner() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeArray target = new RuntimeArray();
            RuntimeScalar pad = new RuntimeScalar();
            pad.set(target.createAnonymousReference());
            PerlOwnerSlot capture = pad.retainClosureCaptureSlot();
            PerlOwnerSlot valueOwner = pad.countedOwnerSlot();
            RuntimeList result = new RuntimeList();
            result.elements.add(pad);

            MortalList.mortalizeForVoidDiscard(result);

            assertTrue(pad.refCountOwned);
            assertTrue(valueOwner.isActive());
            assertEquals(1, target.refCount);
            assertTrue(runtime.lifecycleState.pendingOwnerReleases.isEmpty());
            pad.releaseClosureCaptureSlot(capture);
        }
    }
}
