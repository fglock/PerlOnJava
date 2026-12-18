package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class GlobalDestructionLexicalOrderTest {
    @Test
    void destroysFileScopedObjectsInReverseBlessOrderOnBothBackends() throws Exception {
        String source = """
                package GlobalDestroyOrder::Driver;
                sub DESTROY { push @main::global_destroy_order, 'driver'; }
                package GlobalDestroyOrder::Hub;
                sub DESTROY { push @main::global_destroy_order, 'hub'; }
                package main;
                my $driver = bless {}, 'GlobalDestroyOrder::Driver';
                my $hub = bless { driver => $driver }, 'GlobalDestroyOrder::Hub';
                $driver->{hub} = $hub;
                """;

        for (boolean interpreter : new boolean[]{false, true}) {
            PerlRuntime runtime = new PerlRuntime().initialize();
            try (PerlRuntime.Binding ignored = runtime.bind()) {
                CompilerOptions options = new CompilerOptions();
                options.fileName = "<global-destruction-lexical-order>";
                options.code = source;
                options.useInterpreter = interpreter;
                PerlLanguageProvider.executePerlCode(options, false);

                GlobalDestruction.runGlobalDestruction();

                RuntimeArray order = GlobalVariable.getGlobalArray("main::global_destroy_order");
                assertEquals(List.of("hub", "driver"),
                        List.of(order.get(0).toString(), order.get(1).toString()),
                        "lexical object destructors run in reverse blessing order");
            }
        }
    }
}
