package org.perlonjava.runtime.operators;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class MouseConstructorOverrideTest {

    @Test
    void constructorOverrideAppliesInEachRuntimeAndAfterReload() throws Exception {
        for (boolean interpreter : new boolean[]{false, true}) {
            for (int run = 0; run < 2; run++) {
                try (PerlRuntime runtime = new PerlRuntime();
                     PerlRuntime.Binding ignored = runtime.bind()) {
                    PerlLanguageProvider.resetAll();
                    CompilerOptions options = new CompilerOptions();
                    options.fileName = "<mouse-constructor-override>";
                    options.useInterpreter = interpreter;
                    options.code = """
                            local $ENV{MOUSE_PUREPERL};
                            local $ENV{PERL_ONLY};
                            unshift @INC, sub {
                                return unless $_[1] eq 'Mouse/PurePerl.pm';
                                my $source = q{
                                    package Mouse::Object;
                                    no warnings 'redefine';
                                    sub new {
                                        my ($class, @args) = @_;
                                        return $class->meta->new_object($class->BUILDARGS(@args));
                                    }
                                    1;
                                };
                                return \\$source;
                            };

                            package ConstructorProbe;
                            our @ISA = ('Mouse::Object');
                            sub meta { return 'ConstructorProbe' }
                            sub BUILDARGS { return { caller => scalar caller } }
                            sub new_object { return bless $_[1], 'ConstructorProbe' }

                            package main;
                            require 'Mouse/PurePerl.pm';
                            my $first = ConstructorProbe->new;
                            delete $INC{'Mouse/PurePerl.pm'};
                            require 'Mouse/PurePerl.pm';
                            my $after_reload = ConstructorProbe->new;
                            join '/', $first->{caller}, $after_reload->{caller};
                            """;

                    assertEquals("main/main",
                            PerlLanguageProvider.executePerlCode(options, false).scalar().toString(),
                            "the constructor must preserve caller in runtime "
                                    + run + " with interpreter=" + interpreter);
                }
            }
        }
    }
}
