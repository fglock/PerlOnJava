package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.runtime.operators.ReferenceOperators;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class BlessPackageScalarOwnerTest {
    @Test
    void packageAndTemporaryAliasCellsKeepConservativeTracking() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar packageCell = new RuntimeHash().createReferenceWithTrackedElements();
            GlobalVariable.scalarSlots().put("BlessPackageScalarOwnerTest::value", packageCell);
            ReferenceOperators.bless(packageCell, new RuntimeScalar("BlessPackageScalarOwnerTest::Package"));
            assertEquals(RuntimeBase.RefCountTrackingState.TRACKED,
                    ((RuntimeBase) packageCell.value).refCountTrackingState());

            RuntimeScalar temporaryCell = new RuntimeArray().createReferenceWithTrackedElements();
            GlobalVariable.aliasTemporaryGlobalVariable("BlessPackageScalarOwnerTest::topic", temporaryCell);
            try {
                ReferenceOperators.bless(temporaryCell,
                        new RuntimeScalar("BlessPackageScalarOwnerTest::Temporary"));
                assertEquals(RuntimeBase.RefCountTrackingState.TRACKED,
                        ((RuntimeBase) temporaryCell.value).refCountTrackingState());
            } finally {
                GlobalVariable.restoreTemporaryGlobalVariable(
                        "BlessPackageScalarOwnerTest::topic", null, false);
            }
        } finally {
            runtime.close();
        }
    }
}
