use strict;
use warnings;
use Test::More;

# A method call that dies inside eval must not release its invocant when the
# invocant is still owned by a hash element or a package variable. The
# temporary that holds such an invocant must never be cleaned up as if it
# were a lexical declared elsewhere in the same frame, whether that lexical
# is declared before or after the call.

my @log;
my %keep;
our $pkg;

package Counter;
sub new  { my ($class, $value) = @_; return bless { value => $value }, $class }
sub div  { my ($self, $value) = @_; return $self->{value} / $value }
sub die2 { my ($self, $value) = @_; die "boom\n" }
sub sdie { my $self = shift; my $value = shift; die "shifted\n" }
sub bare { die "bare\n" }
sub add  { my ($self, $value) = @_; return $self->{value} + $value }
sub DESTROY { push @log, "destroy:$_[0]{value}" }

package main;

my @methods = qw(div die2 sdie bare);

# File-scope loop: lexicals declared later in this file can share the frame
# with the temporary holding $keep{$n}.
my $n = 0;
for my $method (@methods) {
    for my $form (qw(ok1 plain)) {
        @log = ();
        $n++;
        $keep{$n} = Counter->new($n);
        my $ok;
        if ($form eq 'ok1') { $ok = eval { $keep{$n}->$method(0); 1 } }
        else                { $ok = eval { $keep{$n}->$method(0) } }
        ok(!$ok, "hash element $method $form: call failed");
        ok(length $@, "hash element $method $form: error recorded");
        is_deeply(\@log, [], "hash element $method $form: invocant alive after eval");
        is($keep{$n}->add(1), $n + 1, "hash element $method $form: invocant still usable");
        delete $keep{$n};
        is_deeply(\@log, ["destroy:$n"],
            "hash element $method $form: destroyed once when last owner is removed");
    }
}

for my $method (@methods) {
    for my $form (qw(ok1 plain)) {
        @log = ();
        $n++;
        $pkg = Counter->new($n);
        my $ok;
        if ($form eq 'ok1') { $ok = eval { $pkg->$method(0); 1 } }
        else                { $ok = eval { $pkg->$method(0) } }
        ok(!$ok, "package variable $method $form: call failed");
        is_deeply(\@log, [], "package variable $method $form: invocant alive after eval");
        is($pkg->add(2), $n + 2, "package variable $method $form: invocant still usable");
        undef $pkg;
        is_deeply(\@log, ["destroy:$n"],
            "package variable $method $form: destroyed once when last owner is cleared");
    }
}

# The eval result lexical is declared in a branch after the call has been
# compiled, so it can be allocated where the call's temporaries were.
for my $method (@methods) {
    for my $form (qw(ok1 plain)) {
        @log = ();
        $n++;
        $keep{$n} = Counter->new($n);
        if ($form eq 'ok1') { my $ok = eval { $keep{$n}->$method(0); 1 } }
        else                { my $ok = eval { $keep{$n}->$method(0) } }
        is_deeply(\@log, [], "branch lexical hash element $method $form: invocant alive");
        is($keep{$n}->add(1), $n + 1, "branch lexical hash element $method $form: usable");
        delete $keep{$n};
        is_deeply(\@log, ["destroy:$n"],
            "branch lexical hash element $method $form: destroyed once");

        @log = ();
        $n++;
        $pkg = Counter->new($n);
        if ($form eq 'ok1') { my $ok = eval { $pkg->$method(0); 1 } }
        else                { my $ok = eval { $pkg->$method(0) } }
        is_deeply(\@log, [], "branch lexical package variable $method $form: invocant alive");
        is($pkg->add(1), $n + 1, "branch lexical package variable $method $form: usable");
        undef $pkg;
        is_deeply(\@log, ["destroy:$n"],
            "branch lexical package variable $method $form: destroyed once");
    }
}

# Lexicals declared after the eval in the same subroutine frame.
sub lexical_after_eval {
    my ($key, $method) = @_;
    my $ok = eval { $keep{$key}->$method(0); 1 };
    my $later = 'later';
    for my $i (1) { my $inner = $i }
    return $ok;
}

# A block-scoped lexical whose scope ended before the eval.
sub lexical_before_eval {
    my ($method) = @_;
    { my $earlier = 1; my @earlier = (1); my %earlier = (a => 1) }
    return eval { $pkg->$method(0); 1 };
}

# An uncaught die leaves the frame that holds the temporary.
sub propagate_out {
    my ($key, $method) = @_;
    $keep{$key}->$method(0);
    my $after = 1;
    for my $i (1) { my $inner = $i }
    return 1;
}

for my $method (@methods) {
    @log = ();
    $n++;
    $keep{sub_after} = Counter->new($n);
    ok(!lexical_after_eval('sub_after', $method), "lexical after eval $method: call failed");
    is_deeply(\@log, [], "lexical after eval $method: invocant alive");
    is($keep{sub_after}->add(3), $n + 3, "lexical after eval $method: invocant usable");
    delete $keep{sub_after};
    is_deeply(\@log, ["destroy:$n"], "lexical after eval $method: destroyed once");

    @log = ();
    $n++;
    $pkg = Counter->new($n);
    ok(!lexical_before_eval($method), "lexical before eval $method: call failed");
    is_deeply(\@log, [], "lexical before eval $method: invocant alive");
    is($pkg->add(4), $n + 4, "lexical before eval $method: invocant usable");
    undef $pkg;
    is_deeply(\@log, ["destroy:$n"], "lexical before eval $method: destroyed once");

    @log = ();
    $n++;
    $keep{propagate} = Counter->new($n);
    my $ok = eval { propagate_out('propagate', $method) };
    ok(!$ok, "die through sub frame $method: call failed");
    is_deeply(\@log, [], "die through sub frame $method: invocant alive");
    is($keep{propagate}->add(5), $n + 5, "die through sub frame $method: invocant usable");
    delete $keep{propagate};
    is_deeply(\@log, ["destroy:$n"], "die through sub frame $method: destroyed once");
}

# Lexicals declared later at file scope share the main program frame.
my $trailing_scalar = 1;
my @trailing_array = (1);
my %trailing_hash = (a => 1);

done_testing();
