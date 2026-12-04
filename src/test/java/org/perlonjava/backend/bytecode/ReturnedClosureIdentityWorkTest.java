package org.perlonjava.backend.bytecode;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class ReturnedClosureIdentityWorkTest {
    @Test
    void matchingManyCreatedClosuresUsesLinearIdentityWork() {
        int count = 256;
        List<RuntimeCode> created = new ArrayList<>();
        RuntimeList result = new RuntimeList();
        for (int i = 0; i < count; i++) {
            RuntimeCode code = new RuntimeCode((args, context) -> new RuntimeList(), null);
            created.add(code);
            result.elements.add(new RuntimeScalar(code));
        }
        int[] reads = {0};
        List<RuntimeCode> countedCreated = new AbstractList<>() {
            @Override
            public RuntimeCode get(int index) {
                reads[0]++;
                return created.get(index);
            }

            @Override
            public int size() {
                return created.size();
            }
        };

        List<RuntimeCode> found = BytecodeInterpreter.collectReturnedClosures(result, countedCreated);

        assertEquals(count, found.size());
        for (int i = 0; i < count; i++) assertSame(created.get(i), found.get(i));
        assertTrue(reads[0] <= count * 2, "created-closure reads: " + reads[0]);
    }

    @Test
    void largeFramePreservesTraversalOrderAndIgnoresDuplicateAndForeignCodes() {
        List<RuntimeCode> created = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            created.add(new RuntimeCode((args, context) -> new RuntimeList(), null));
        }
        created.add(created.get(0));
        RuntimeCode foreign = new RuntimeCode((args, context) -> new RuntimeList(), null);
        RuntimeList result = new RuntimeList();
        result.elements.add(new RuntimeScalar(foreign));
        result.elements.add(new RuntimeScalar(created.get(3)));
        result.elements.add(new RuntimeScalar(created.get(3)));
        result.elements.add(result);
        result.elements.add(new RuntimeScalar(created.get(0)));

        List<RuntimeCode> found = BytecodeInterpreter.collectReturnedClosures(result, created);

        assertEquals(2, found.size());
        assertSame(created.get(3), found.get(0));
        assertSame(created.get(0), found.get(1));
    }

}
