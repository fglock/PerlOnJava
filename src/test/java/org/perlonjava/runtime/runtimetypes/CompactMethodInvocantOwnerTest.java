package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class CompactMethodInvocantOwnerTest {
    private static RuntimeHash invocant() {
        RuntimeHash value = new RuntimeHash();
        value.setTrackedRefCount(0);
        value.blessId = NameNormalizer.getBlessId("CompactMethodInvocantOwnerTest::Object");
        return value;
    }

    @Test
    void internalAndExternalHoldsKeepSeparateOwnersAcrossEvalUnwind() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash value = invocant();
            RuntimeScalar source = new RuntimeScalar();
            source.set(value.createAnonymousReference());
            RuntimeBase outer = RuntimeCode.acquireMethodInvocantHold(source);
            int outerDepth = RuntimeCode.methodInvocantHoldDepth(runtime.executionState());
            RuntimeCode.MethodInvocantLease inner = RuntimeCode.acquireInternalMethodInvocantHold(source);
            assertNotSame(outer, inner);
            assertEquals(2, value.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE));
            assertEquals(3, value.refCount);

            RuntimeCode.unwindEvalMethodInvocantHolds(runtime.executionState(),
                    RuntimeCode.callArgumentFrameDepth(runtime.executionState()), outerDepth);
            assertEquals(1, value.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE));
            assertEquals(2, value.refCount);
            inner.release(false);
            assertEquals(2, value.refCount, "a later finally must not release the unwound hold twice");
            RuntimeCode.releaseMethodInvocantHold(outer);
            RuntimeCode.releaseMethodInvocantHold(outer);
            assertEquals(1, value.refCount);
            assertEquals(0, value.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE));
        }
    }

    @Test
    void finalInternalHoldKeepsTheReceiverUntilTheResultBoundary() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash value = invocant();
            RuntimeScalar source = new RuntimeScalar();
            source.set(value.createAnonymousReference());
            RuntimeScalar weak = new RuntimeScalar();
            weak.set(source);
            WeakRefRegistry.weaken(weak);
            RuntimeCode.MethodInvocantLease hold = RuntimeCode.acquireInternalMethodInvocantHold(source);
            source.set(RuntimeScalarCache.scalarUndef);
            hold.release(false);
            hold.release(false);
            assertTrue(WeakRefRegistry.isweak(weak));
            assertEquals(0, value.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE));
            assertEquals(1, runtime.positiveOwnerSlotReferentCount(value));
            MortalList.flush();
            assertFalse(WeakRefRegistry.isweak(weak));
            assertEquals(RuntimeBase.PerlLifecycleState.DESTROYED, value.perlLifecycleState());
            assertEquals(0, runtime.positiveOwnerSlotReferentCount(value));
        }
    }
}
