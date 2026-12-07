package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.backend.bytecode.BytecodeInterpreter;
import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.backend.bytecode.Opcodes;

import java.util.BitSet;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class InterpreterAliasLexicalScanBoundTest {
    @Test
    void unregisteredAliasTargetsDoNotScanCallerLexicals() {
        PerlRuntime runtime = new PerlRuntime();
        try (PerlRuntime.Binding ignored = runtime.bind()) {
            ExecutionRuntimeState state = runtime.executionState();
            RuntimeCode caller = new RuntimeCode((args, context) -> new RuntimeList(), null);
            RuntimeCode.pushActiveCode(caller);
            try {
                for (int i = 0; i < 200; i++) {
                    RuntimeCode.registerCurrentActiveLexical("$cell" + i, new RuntimeScalar(i));
                }

                int aliases = 1000;
                int[] instructions = new int[aliases * 3 + 2];
                for (int i = 0; i < aliases; i++) {
                    instructions[i * 3] = Opcodes.ALIAS;
                    instructions[i * 3 + 1] = 3;
                    instructions[i * 3 + 2] = i % 2 == 0 ? 4 : 5;
                }
                instructions[aliases * 3] = Opcodes.RETURN;
                instructions[aliases * 3 + 1] = 3;
                RuntimeBase[] captures = {new RuntimeScalar(1), new RuntimeScalar(2), new RuntimeScalar(3)};
                InterpretedCode code = new InterpretedCode(instructions, new Object[0], new String[0],
                        6, captures, "alias-scan-test", 1, new TreeMap<>(), Map.of(),
                        null, 0, 0, new BitSet());
                RuntimeCode.pushActiveCode(code);
                try {
                    state.countCallerLexicalVisits = true;
                    state.callerLexicalVisits = 0;
                    RuntimeCode.isActiveLexicalCellInCallerFrame(new RuntimeScalar(9), code);
                    assertTrue(state.callerLexicalVisits >= 200, "the counter observes caller-cell scans");
                    state.callerLexicalVisits = 0;
                    BytecodeInterpreter.execute(code, new RuntimeArray(), RuntimeContextType.SCALAR);
                    assertEquals(0, state.callerLexicalVisits,
                            "unregistered alias targets must not scan caller lexical cells");
                } finally {
                    state.countCallerLexicalVisits = false;
                    RuntimeCode.popActiveCode(code);
                }
            } finally {
                RuntimeCode.popActiveCode(caller);
            }
        }
    }
}
