package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class OverloadedDereferenceOwnerBoundTest {
    private static final Field CONTAINER_OWNERS = containerOwnersField();

    @Test
    void repeatedDereferenceDoesNotRetainMissingOrPresentOverloadArguments() throws Exception {
        for (boolean useInterpreter : new boolean[] {false, true}) {
            for (String overload : new String[] {"string", "array"}) {
                PerlRuntime runtime = new PerlRuntime();
                try (PerlRuntime.Binding ignored = runtime.bind()) {
                    CompilerOptions options = new CompilerOptions();
                    options.fileName = "overloaded_dereference_owner_bound.t";
                    options.useInterpreter = useInterpreter;
                    options.code = script(overload);

                    PerlLanguageProvider.executePerlCode(options, false);

                    RuntimeScalar receiver = GlobalVariable.getGlobalVariable("main::receiver");
                    List<?> owners = (List<?>) CONTAINER_OWNERS.get(receiver);
                    assertEquals(0, owners == null ? 0 : owners.size(),
                            "temporary dereference arguments must be released for " + overload
                                    + " overload on interpreter=" + useInterpreter);
                }
            }
        }
    }

    private static String script(String overload) {
        return "use strict; use warnings; "
                + "{ package DereferenceOwnerBound; "
                + ("array".equals(overload)
                    ? "use overload '@{}' => sub { ++$main::calls; [42] }, fallback => 1; "
                    : "use overload '\"\"' => sub { 'object' }, "
                            + "'nomethod' => sub { ++$main::calls; undef }, fallback => 1; ")
                + "} our $calls = 0; "
                + "our $receiver = bless [42], 'DereferenceOwnerBound'; "
                + "my $sum = 0; $sum += $receiver->[0] for 1 .. 256; "
                + "die 'wrong checksum' unless $sum == 10752; "
                + ("array".equals(overload)
                    ? "die 'array overload was not called' unless $calls == 256; "
                    : "die 'dereference fallback ran' unless $calls == 0; ");
    }

    private static Field containerOwnersField() {
        try {
            Field field = RuntimeScalar.class.getDeclaredField("containerOwners");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
