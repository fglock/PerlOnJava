package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class PendingStrongReleaseIndexTest {
    @Test
    void indexedLookupTracksRepeatedReferentsAcrossQueueGrowthAndDrain() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            try {
                MortalList.setActive(true);
                MortalList.pushMark();
                List<RuntimeHash> referents = new ArrayList<>();
                List<RuntimeScalar> retainedReferences = new ArrayList<>();
                for (int i = 0; i < 512; i++) {
                    RuntimeHash referent = new RuntimeHash();
                    referents.add(referent);
                    retainedReferences.add(referent.createAnonymousReference());
                    MortalList.deferBlessTemporary(referent, false);
                    if ((i & 31) == 0) MortalList.deferBlessTemporary(referent, false);
                }

                for (RuntimeHash referent : referents) {
                    assertTrue(MortalList.hasPendingStrongReleaseFor(referent));
                }
                MortalList.flushAboveMark();
                for (RuntimeHash referent : referents) {
                    assertFalse(MortalList.hasPendingStrongReleaseFor(referent));
                }
            } finally {
                MortalList.clearCurrentRuntimeState();
            }
        }
    }
}
