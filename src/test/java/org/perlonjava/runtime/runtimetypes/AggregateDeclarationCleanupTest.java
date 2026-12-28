package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class AggregateDeclarationCleanupTest {
    @Test
    void ownedAggregateCleanupDoesNotVisitActiveArguments() {
        for (int width : new int[]{1, 512, 8_192}) {
            try (PerlRuntime runtime = new PerlRuntime().initialize();
                 PerlRuntime.Binding ignored = runtime.bind()) {
                MortalList.setActive(true);
                RuntimeArray args = new RuntimeArray();
                for (int i = 0; i < width; i++) args.elements.add(new RuntimeScalar(i));
                RuntimeCode frame = new RuntimeCode((passed, context) -> new RuntimeList(), null);
                RuntimeCode.pushArgs(args);
                RuntimeCode.pushActiveCode(frame);

                RuntimeArray owned = new RuntimeArray();
                owned.localBindingExists = true;
                MyVarCleanupStack.register(owned);
                frame.bindActiveLexical("@owned", owned);
                RuntimeCode.recordFreshAggregateLexicalAlias(owned, owned, "@owned", 4);

                var frames = runtime.executionState().pristineArgsStack;
                var counted = new CountingArguments(frames.pop());
                frames.push(counted);
                try {
                    MortalList.scopeExitCleanupArray(owned, null, 4);
                    assertFalse(owned.localBindingExists);
                    assertEquals(0, counted.visits,
                            "declaration cleanup must not read any of " + width + " arguments");
                } finally {
                    MyVarCleanupStack.unregister(owned);
                    RuntimeCode.popActiveCode(frame);
                    RuntimeCode.popArgs();
                }
            }
        }
    }

    @Test
    void borrowedCleanupObservesTheCurrentRawArgumentPayload() {
        try (PerlRuntime runtime = new PerlRuntime().initialize();
             PerlRuntime.Binding ignored = runtime.bind()) {
            MortalList.setActive(true);
            RuntimeHash initial = new RuntimeHash();
            RuntimeHash borrowed = new RuntimeHash();
            borrowed.localBindingExists = true;
            RuntimeScalar argument = initial.createReference();
            RuntimeArray args = new RuntimeArray();
            args.elements.add(argument);
            RuntimeCode frame = new RuntimeCode((passed, context) -> new RuntimeList(), null);
            RuntimeCode.pushArgs(args);
            RuntimeCode.pushActiveCode(frame);
            try {
                MyVarCleanupStack.register(borrowed);
                frame.bindActiveLexical("%alias", borrowed);
                RuntimeCode.recordFreshAggregateLexicalAlias(new RuntimeHash(), borrowed, "%alias", 4);

                // A Java extension can change the published cell in place without
                // advancing a Perl statement or performing a RuntimeScalar store.
                argument.value = borrowed;
                MortalList.scopeExitCleanupHash(borrowed, null, 4);
                assertTrue(borrowed.localBindingExists,
                        "the active argument protects the caller's aggregate");
            } finally {
                argument.value = initial;
                MyVarCleanupStack.unregister(borrowed);
                RuntimeCode.popActiveCode(frame);
                RuntimeCode.popArgs();
            }
        }
    }

    private static final class CountingArguments extends AbstractList<RuntimeScalar> {
        private final List<RuntimeScalar> arguments;
        private int visits;

        private CountingArguments(List<RuntimeScalar> arguments) {
            this.arguments = arguments;
        }

        @Override
        public RuntimeScalar get(int index) {
            visits++;
            return arguments.get(index);
        }

        @Override
        public int size() {
            return arguments.size();
        }
    }
}
