package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.runtime.perlmodule.Internals;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class ArrayAliasScalarCountQueryTest {
    private static final class ScanGuardScalar extends RuntimeScalar {
        boolean rejectOwnerSnapshot;

        @Override
        synchronized PerlOwnerSlot[] ownerSlotArraySnapshot() {
            if (rejectOwnerSnapshot) throw new AssertionError("B count collected the scalar's owner slots");
            return super.ownerSlotArraySnapshot();
        }
    }

    @Test
    void bCountNeverReadsTheAliasedArray() {
        try (PerlRuntime.Binding ignored = new PerlRuntime().bind()) {
            RuntimeArray array = new RuntimeArray();
            ScanGuardScalar cell = new ScanGuardScalar();
            cell.set(new RuntimeScalar(7));
            array.elements.add(cell);
            for (int index = 1; index < 2048; index++) {
                array.elements.add(new RuntimeScalar(index));
            }
            array.setAliasedScalarCell(17, cell);
            array.setAliasedScalarCell(1051, cell);
            RuntimeArray arguments = new RuntimeArray();
            arguments.elements = List.of(cell.createReference(), new RuntimeScalar(true));

            List<RuntimeScalar> original = array.elements;
            array.elements = new AbstractList<>() {
                @Override
                public RuntimeScalar get(int index) {
                    throw new AssertionError("B count traversed the array");
                }

                @Override
                public int size() {
                    return original.size();
                }
            };
            cell.rejectOwnerSnapshot = true;
            try {
                for (int probe = 0; probe < 64; probe++) {
                    assertEquals(2, cell.additionalArrayAliasSlotCount());
                    assertEquals(3, Internals.svRefcount(arguments, RuntimeContextType.SCALAR)
                            .getFirst().getInt());
                }
            } finally {
                cell.rejectOwnerSnapshot = false;
                array.elements = original;
                array.releaseReferenceListAliasCellOwners();
            }
        }
    }
}
