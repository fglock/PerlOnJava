package org.perlonjava.runtime.runtimetypes;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class PendingReleaseConcurrentCompletionTest {
    @Test
    void simultaneousCompletionsRetireOnlyTheirOwnRetainedOwner() throws Exception {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeHash referent = new RuntimeHash();
            referent.localBindingExists = true;
            PerlOwnerSlot releasing = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARGUMENT_VALUE);
            PerlOwnerSlot remaining = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARGUMENT_VALUE);
            releasing.acquireCountedIdentity(referent);
            remaining.acquireCountedIdentity(referent);
            PerlOwnerSlot.PendingRelease pending = releasing.releaseCountedIdentity();
            assertFalse(pending.isCompleted());
            synchronized (runtime.lifecycleState) {
                assertEquals(2, runtime.lifecycleState.positiveOwnerReferents.get(referent));
            }

            ExecutorService workers = Executors.newFixedThreadPool(8);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    futures.add(workers.submit(() -> {
                        start.await();
                        pending.complete();
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> future : futures) future.get(30, TimeUnit.SECONDS);
            } finally {
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(30, TimeUnit.SECONDS));
            }
            assertTrue(pending.isCompleted());
            synchronized (runtime.lifecycleState) {
                assertEquals(1, runtime.lifecycleState.positiveOwnerReferents.get(referent));
            }
            remaining.release();
        }
    }
}
