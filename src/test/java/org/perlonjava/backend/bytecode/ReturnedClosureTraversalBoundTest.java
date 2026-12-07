package org.perlonjava.backend.bytecode;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.runtime.runtimetypes.RuntimeBase;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.AbstractList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

@Tag("unit")
class ReturnedClosureTraversalBoundTest {
    @Test
    void stopsReadingReturnValuesOnceAllCreatedClosuresAreFound() {
        RuntimeCode closure = new RuntimeCode((args, context) -> new RuntimeList(), null);
        RuntimeScalar first = new RuntimeScalar(closure);
        int[] reads = {0};
        RuntimeList result = new RuntimeList();
        result.elements = new AbstractList<>() {
            @Override
            public RuntimeBase get(int index) {
                reads[0]++;
                return index == 0 ? first : new RuntimeScalar(index);
            }

            @Override
            public int size() {
                return 100_000;
            }
        };

        List<RuntimeCode> found = BytecodeInterpreter.collectReturnedClosures(
                result, List.of(closure));

        assertEquals(1, found.size());
        assertSame(closure, found.get(0));
        assertEquals(1, reads[0], "unrelated return values must not be traversed");
    }
}
