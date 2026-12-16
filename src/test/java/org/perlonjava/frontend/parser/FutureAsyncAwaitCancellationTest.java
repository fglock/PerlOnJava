package org.perlonjava.frontend.parser;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

@Tag("unit")
class FutureAsyncAwaitCancellationTest {
    private static final String PROGRAM = """
            use strict;
            use warnings;
            use feature 'defer';
            no warnings 'experimental::defer';

            BEGIN {
                package Future;
                our $VERSION = '0.52';
                $INC{'Future.pm'} = __FILE__;

                sub new {
                    bless { state => 'pending', values => [], callbacks => [], cancel_chain => [] }, shift;
                }
                sub AWAIT_NEW_DONE {
                    my $class = shift;
                    bless { state => 'done', values => [ @_ ], callbacks => [], cancel_chain => [] }, $class;
                }
                sub AWAIT_NEW_FAIL {
                    my $class = shift;
                    bless { state => 'failed', values => [ @_ ], callbacks => [], cancel_chain => [] }, $class;
                }
                sub AWAIT_CLONE { ref($_[0])->new }
                sub AWAIT_IS_READY { $_[0]{state} ne 'pending' }
                sub AWAIT_IS_CANCELLED { $_[0]{state} eq 'cancelled' }
                sub AWAIT_GET {
                    my $self = shift;
                    die $self->{values}[0] if $self->{state} eq 'failed';
                    return wantarray ? @{ $self->{values} } : $self->{values}[0];
                }
                sub AWAIT_ON_READY {
                    my ($self, $callback) = @_;
                    if ($self->AWAIT_IS_READY) { $callback->($self) }
                    else { push @{ $self->{callbacks} }, $callback }
                    return $self;
                }
                sub AWAIT_CHAIN_CANCEL {
                    my ($self, $other) = @_;
                    push @{ $self->{cancel_chain} }, $other;
                    $other->AWAIT_CANCEL if $self->AWAIT_IS_CANCELLED;
                    return $self;
                }
                sub AWAIT_CANCEL {
                    my $self = shift;
                    return $self if $self->AWAIT_IS_READY;
                    $self->{state} = 'cancelled';
                    my @callbacks = @{ $self->{callbacks} };
                    $self->{callbacks} = [];
                    $_->($self) for @callbacks;
                    $_->AWAIT_CANCEL for @{ $self->{cancel_chain} };
                    return $self;
                }
                sub AWAIT_DONE {
                    my $self = shift;
                    $self->{state} = 'done';
                    $self->{values} = [ @_ ];
                    my @callbacks = @{ $self->{callbacks} };
                    $self->{callbacks} = [];
                    $_->($self) for @callbacks;
                    return $self;
                }
                sub AWAIT_FAIL {
                    my $self = shift;
                    $self->{state} = 'failed';
                    $self->{values} = [ @_ ];
                    my @callbacks = @{ $self->{callbacks} };
                    $self->{callbacks} = [];
                    $_->($self) for @callbacks;
                    return $self;
                }
            }

            use Future::AsyncAwait;
            use feature 'try';
            no warnings 'experimental::try';

            my $cleanup_log = '';
            async sub cancelled_try_finally {
                defer { $cleanup_log .= 'defer;'; }
                try {
                    await $_[0];
                }
                finally {
                    $cleanup_log .= 'finally;';
                }
            }

            my $pending = Future->new;
            my $returned = cancelled_try_finally($pending);
            die "cleanup ran before cancellation\\n" if $cleanup_log ne '';
            $returned->AWAIT_CANCEL;
            die "finally/defer cleanup did not run in order: $cleanup_log\\n"
                    unless $cleanup_log eq 'finally;defer;';
            die "returned future lost cancellation state\\n"
                    unless $returned->AWAIT_IS_CANCELLED;
            """;

    @Test
    void runsFinallyAndDeferWhenCancellationUnwindsJvmFrontend() {
        assertDoesNotThrow(() -> execute(false));
    }

    @Test
    void runsFinallyAndDeferWhenCancellationUnwindsInterpreterFrontend() {
        assertDoesNotThrow(() -> execute(true));
    }

    private static void execute(boolean useInterpreter) throws Exception {
        PerlLanguageProvider.resetAll();
        try {
            CompilerOptions options = new CompilerOptions();
            options.code = PROGRAM;
            options.fileName = "future_asyncawait_cancel_finally.t";
            options.useInterpreter = useInterpreter;
            RuntimeArray.push(options.inc, new RuntimeScalar("src/main/perl/lib"));
            PerlLanguageProvider.executePerlCode(options, true);
        } finally {
            PerlLanguageProvider.resetAll();
        }
    }
}
