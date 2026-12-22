package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.runtime.operators.ReferenceOperators;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class BlessedTrackingObservabilityTest {
    @Test
    void sparseArrayWithReferenceStartsTracking() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeArray array = new RuntimeArray();
            array.elements.add(null);
            array.elements.add(new RuntimeHash().createReference());
            RuntimeScalar reference = array.createReferenceWithTrackedElements();
            assertEquals(RuntimeBase.RefCountTrackingState.TRACKED,
                    ((RuntimeBase) reference.value).refCountTrackingState());
        } finally {
            runtime.close();
        }
    }

    @Test
    void sparseArrayReferenceDoesNotRequireTracking() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeArray array = new RuntimeArray();
            array.elements.add(null);
            RuntimeScalar reference = array.createReferenceWithTrackedElements();
            assertEquals(RuntimeBase.RefCountTrackingState.UNTRACKED,
                    ((RuntimeBase) reference.value).refCountTrackingState());
        } finally {
            runtime.close();
        }
    }

    @Test
    void plainBlessedArrayDoesNotStartOwnerTracking() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar reference = new RuntimeArray().createReferenceWithTrackedElements();

            ReferenceOperators.bless(reference, new RuntimeScalar("Issue2368::PlainArray"));

            assertEquals(RuntimeBase.RefCountTrackingState.UNTRACKED,
                    ((RuntimeBase) reference.value).refCountTrackingState());
        } finally {
            runtime.close();
        }
    }

    @Test
    void plainBlessedHashDoesNotStartOwnerTracking() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar reference = new RuntimeHash().createReferenceWithTrackedElements();

            ReferenceOperators.bless(reference, new RuntimeScalar("Issue2368::Plain"));

            assertEquals(RuntimeBase.RefCountTrackingState.UNTRACKED,
                    ((RuntimeBase) reference.value).refCountTrackingState());
        } finally {
            runtime.close();
        }
    }
}
