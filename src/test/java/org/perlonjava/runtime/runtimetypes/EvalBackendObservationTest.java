package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.backend.bytecode.InterpretedCode;

import java.util.BitSet;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class EvalBackendObservationTest {
    @Test
    void recordsMixedBackendsAndResetsBetweenWindows() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            RuntimeCode jvm = new RuntimeCode((args, context) -> new RuntimeList(), null);
            InterpretedCode interpreter = new InterpretedCode(
                    new int[0], new Object[0], new String[0], 0, new RuntimeBase[0],
                    "eval-observation-test", 1, new TreeMap<>(), Map.of(), null,
                    0, 0, new BitSet());
            RuntimeCode.startEvalBackendObservation();
            RuntimeCode.incrementEvalDepthForCode(jvm);
            RuntimeCode.incrementEvalDepthForCode(interpreter);
            RuntimeCode.decrementEvalDepth();
            RuntimeCode.decrementEvalDepth();
            assertEquals("mixed", RuntimeCode.stopEvalBackendObservation());
            assertEquals("unknown", RuntimeCode.stopEvalBackendObservation());

            RuntimeCode.startEvalBackendObservation();
            RuntimeCode.incrementEvalDepthForCode(null);
            RuntimeCode.decrementEvalDepth();
            assertEquals("unknown", RuntimeCode.stopEvalBackendObservation());
            assertEquals(0, RuntimeCode.getEvalDepth());
        }
    }
}
