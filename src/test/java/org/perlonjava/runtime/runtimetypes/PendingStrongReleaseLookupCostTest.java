package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class PendingStrongReleaseLookupCostTest {
    private static final int LOOKUPS = 20_000;
    private static final long ALLOWED_QUEUE_GROWTH_NANOS = 150_000_000L;

    @Test
    void lookupCostDoesNotGrowWithThePendingReleaseQueue() {
        long smallQueueNanos = measureLookupCpuNanos(500);
        long largeQueueNanos = measureLookupCpuNanos(30_000);

        assertTrue(largeQueueNanos <= smallQueueNanos * 6 + ALLOWED_QUEUE_GROWTH_NANOS,
                () -> "pending release lookup scaled with queue size: 500 entries took "
                        + smallQueueNanos / 1_000_000.0 + " ms, 30000 entries took "
                        + largeQueueNanos / 1_000_000.0 + " ms");
    }

    private static long measureLookupCpuNanos(int queuedReleases) {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            try {
                RuntimeBase lastReferent = null;
                for (int i = 0; i < queuedReleases; i++) {
                    RuntimeHash referent = new RuntimeHash();
                    RuntimeScalar owner = new RuntimeScalar();
                    owner.set(referent.createAnonymousReference());
                    MortalList.deferDecrementIfTracked(owner);
                    lastReferent = referent;
                }

                if (lastReferent == null || !MortalList.hasPendingStrongReleaseFor(lastReferent)) {
                    throw new AssertionError("last referent was not queued for release");
                }

                for (int i = 0; i < 200; i++) {
                    if (!MortalList.hasPendingStrongReleaseFor(lastReferent)) {
                        throw new AssertionError("pending release lookup lost its referent");
                    }
                }

                long start = currentThreadCpuTimeNanos();
                for (int i = 0; i < LOOKUPS; i++) {
                    if (!MortalList.hasPendingStrongReleaseFor(lastReferent)) {
                        throw new AssertionError("pending release lookup lost its referent");
                    }
                }
                return currentThreadCpuTimeNanos() - start;
            } finally {
                MortalList.flush();
            }
        }
    }

    private static long currentThreadCpuTimeNanos() {
        return ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
    }
}
