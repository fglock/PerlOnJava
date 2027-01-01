use strict;
use warnings;
use Test::More;

sub trivial_jvm_probe { 1 }

sub g { $_[0] // 1 }
sub h { ($_[0] // 0) + 1 }
sub c { 1 }

# Main program: nested call argument before comparisons
g(c());
my $main_lt_num = g(1) < 0;
my $main_eq_num = g(1) == 1;
my $main_lt_str = g(1) lt '2';
ok(!$main_lt_num, 'main: g(1) < 0 is false');
ok($main_eq_num,  'main: g(1) == 1 is true');
ok($main_lt_str,  'main: g(1) lt 2 is true');

# Nested argument lists >1 level deep in main
g(h(c()));
my $deep_lt = g(1) < 0;
ok(!$deep_lt, 'main: deep nested call before < works');

# Named subs
sub named_lt_num { g(c()); my $y = g(1) < 0; return $y }
sub named_eq_num { g(c()); my $y = g(1) == 1; return $y }
sub named_lt_str { g(c()); my $y = g(1) lt '2'; return $y }
sub named_deep   { g(h(c())); my $y = g(1) < 0; return $y }

ok(!named_lt_num(), 'named sub with <');
ok(named_eq_num(),  'named sub with ==');
ok(named_lt_str(),  'named sub with lt');
ok(!named_deep(),   'named sub with 2-level nested call before <');

# Anonymous subs
my $anon_lt_num = sub { g(c()); my $y = g(1) < 0; return $y };
my $anon_eq_num = sub { g(c()); my $y = g(1) == 1; return $y };
my $anon_lt_str = sub { g(c()); my $y = g(1) lt '2'; return $y };
my $anon_deep   = sub { g(h(c())); my $y = g(1) < 0; return $y };

ok(!$anon_lt_num->(), 'anon sub with <');
ok($anon_eq_num->(),  'anon sub with ==');
ok($anon_lt_str->(),  'anon sub with lt');
ok(!$anon_deep->(),   'anon sub with 2-level nested call before <');

# Method-call emitter (Dereference) with nested method/sub calls in arguments
{
    package MethBox;
    sub new { bless {}, shift }
    sub m { $_[1] // 1 }
    sub h { ($_[1] // 0) + 1 }
    sub c { 1 }
}

my $box = MethBox->new;
$box->m($box->c);
my $meth_lt_num = $box->m(1) < 0;
my $meth_eq_num = $box->m(1) == 1;
my $meth_lt_str = $box->m(1) lt '2';
ok(!$meth_lt_num, 'main method: $box->m(1) < 0');
ok($meth_eq_num,  'main method: $box->m(1) == 1');
ok($meth_lt_str,  'main method: $box->m(1) lt 2');

sub meth_named {
    my ($self) = @_;
    $self->m($self->h($self->c));
    my $a = $self->m(1) < 0;
    my $b = $self->m(1) == 1;
    my $d = $self->m(1) lt '2';
    return (!$a && $b && $d) ? 1 : 0;
}
ok(meth_named($box), 'named sub with 2-level nested method call before comparisons');

my $meth_anon = sub {
    my ($self) = @_;
    $self->m($self->h($self->c));
    my $a = $self->m(1) < 0;
    my $b = $self->m(1) == 1;
    my $d = $self->m(1) lt '2';
    return (!$a && $b && $d) ? 1 : 0;
};
ok($meth_anon->($box), 'anon sub with 2-level nested method call before comparisons');

# Control flow (last / next / return) from inside nested argument lists
sub control_flow_in_nested_args {
    my ($mode) = @_;
    my $sum = 0;
    for my $i (1 .. 4) {
        g(h(do {
            if ($mode eq 'next' && $i == 2) { next }
            if ($mode eq 'last' && $i == 3) { last }
            if ($mode eq 'ret'  && $i == 3) { return $sum }
            $i;
        }));
        $sum += $i;
    }
    return $sum;
}
is(control_flow_in_nested_args('next'), 8, 'next from inside 2-level nested call args');
is(control_flow_in_nested_args('last'), 3, 'last from inside 2-level nested call args');
is(control_flow_in_nested_args('ret'),  3, 'return from inside 2-level nested call args');

# Verify no silent JVM -> interpreter fallback occurred when running on JVM backend
if (defined &Internals::jperl_cv_backend
        && Internals::jperl_cv_backend(\&trivial_jvm_probe) eq 'jvm') {
    is(Internals::jperl_main_backend(), 'jvm', 'main program compiled on JVM without fallback');
    is(Internals::jperl_cv_backend(\&named_lt_num), 'jvm', 'named_lt_num compiled on JVM');
    is(Internals::jperl_cv_backend(\&named_eq_num), 'jvm', 'named_eq_num compiled on JVM');
    is(Internals::jperl_cv_backend(\&named_lt_str), 'jvm', 'named_lt_str compiled on JVM');
    is(Internals::jperl_cv_backend(\&named_deep),   'jvm', 'named_deep compiled on JVM');
    is(Internals::jperl_cv_backend($anon_lt_num),   'jvm', 'anon_lt_num compiled on JVM');
    is(Internals::jperl_cv_backend($anon_eq_num),   'jvm', 'anon_eq_num compiled on JVM');
    is(Internals::jperl_cv_backend($anon_lt_str),   'jvm', 'anon_lt_str compiled on JVM');
    is(Internals::jperl_cv_backend($anon_deep),     'jvm', 'anon_deep compiled on JVM');
    is(Internals::jperl_cv_backend(\&meth_named),   'jvm', 'meth_named compiled on JVM');
    is(Internals::jperl_cv_backend($meth_anon),     'jvm', 'meth_anon compiled on JVM');
    is(Internals::jperl_cv_backend(\&control_flow_in_nested_args), 'jvm',
       'control_flow_in_nested_args compiled on JVM');
}

done_testing();
