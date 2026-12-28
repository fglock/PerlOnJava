package org.perlonjava.runtime.runtimetypes;

import java.util.Iterator;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

@Tag("unit")
class SingletonForeachOwnerTest {
    @Test
    void repeatedSingletonLoopsKeepTheCellWithoutAddingContainerOwners() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeScalar cell = new RuntimeScalar(1);
            for (int visit = 0; visit < 512; visit++) {
                Iterator<RuntimeScalar> aliases = cell.foreachAliasIterator();
                assertSame(cell, aliases.next());
                assertFalse(aliases.hasNext());
            }
            assertNull(cell.getContainerOwner());
            assertEquals("[]", cell.debugContainerOwners());
        }
    }
}
