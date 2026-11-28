package org.perlonjava.backend.bytecode;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.runtime.runtimetypes.RuntimeBase;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.AbstractList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

@Tag("unit")
class BytecodeInterpreterReturnedClosureTest {
    @Test
    void skipsReturnGraphTraversalWhenFrameCreatedNoClosures() {
        RuntimeList result = new RuntimeList();
        result.elements = new AbstractList<>() {
            @Override
            public RuntimeBase get(int index) {
                throw new AssertionError("return graph should not be traversed");
            }

            @Override
            public int size() {
                throw new AssertionError("return graph should not be traversed");
            }
        };

        assertNull(BytecodeInterpreter.collectReturnedClosures(result, List.of()));
    }

    @Test
    void collectsOnlyFrameCreatedClosuresFromNestedReturnValues() {
        RuntimeCode returned = new RuntimeCode((args, context) -> new RuntimeList(), null);
        RuntimeCode unrelated = new RuntimeCode((args, context) -> new RuntimeList(), null);
        RuntimeList result = new RuntimeList();
        result.elements.add(new RuntimeScalar(unrelated));
        result.elements.add(new RuntimeScalar(returned));

        List<RuntimeCode> closures = BytecodeInterpreter.collectReturnedClosures(
                result, List.of(returned));

        assertEquals(1, closures.size());
        assertSame(returned, closures.get(0));
    }
}
