package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractList;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

@Tag("unit")
class ListAggregateDeclarationCleanupTest {
    @Test
    void generatedListDeclarationCleanupDoesNotReadCallerArguments() throws Exception {
        for (boolean interpreter : new boolean[]{true, false}) {
            try (PerlRuntime runtime = new PerlRuntime().initialize();
                 PerlRuntime.Binding ignored = runtime.bind()) {
                CompilerOptions options = new CompilerOptions();
                options.fileName = "<list-aggregate-declaration-cleanup>";
                options.code = """
                        sub {
                            local $main::list_declaration_scope = 1;
                            my ($number, @values);
                            ($number, @values) = (1, 2, 3);
                            my ($label, %entries);
                            ($label, %entries) = ('count', count => 4);
                            $main::list_declaration_total =
                                $number + $values[0] + $values[1] + $entries{$label};
                        };
                        """;
                options.useInterpreter = interpreter;
                RuntimeScalar code = PerlLanguageProvider.executePerlCode(options, false).scalar();
                MortalList.setActive(true);

                for (int width : new int[]{1, 512, 8192}) {
                    CountingArguments caller = new CountingArguments(width);
                    var frames = runtime.executionState().pristineArgsStack;
                    frames.push(caller);
                    try {
                        RuntimeCode.apply(code, new RuntimeArray(), RuntimeContextType.VOID);
                        assertEquals(10, GlobalVariable.getGlobalVariable(
                                "main::list_declaration_total").getInt());
                        assertEquals(0, caller.visits,
                                "list declaration cleanup inspected " + width + " caller arguments "
                                        + "with interpreter=" + interpreter);
                    } finally {
                        assertSame(caller, frames.pop());
                    }
                }
            }
        }
    }

    private static final class CountingArguments extends AbstractList<RuntimeScalar> {
        private final int width;
        private int visits;

        private CountingArguments(int width) {
            this.width = width;
        }

        @Override
        public RuntimeScalar get(int index) {
            visits++;
            return RuntimeScalarCache.scalarUndef;
        }

        @Override
        public int size() {
            return width;
        }
    }
}
