use strict;
use warnings;
use Test::More tests => 4;
use threads;
use Scalar::Util qw(weaken);

# A weakly referenced coderef that a caller lexical still owns must keep its
# weak references when it is passed as an argument inside a cloned thread.
our %REGISTRY;

sub make {
    my ($value) = @_;
    my ($code, $cache);
    my $info = [ sub { $value }, \$cache ];
    $code = sub {
        $info if 0;
        invoke($info->[2]);
    };
    weaken($info->[2] = $code);
    weaken($REGISTRY{"$code"} = $info);
    return $code;
}

sub inspect_arg {
    my ($code) = @_;
    return exists $REGISTRY{"$code"} ? 'known' : 'unknown';
}

sub invoke {
    my ($code) = @_;
    my $info = $REGISTRY{"$code"} or return undef;
    return undef unless $info->[2] && $info->[2] eq $code;
    return ${ $info->[1] } if ${ $info->[1] };
    return ${ $info->[1] } = $info->[0]->();
}

sub CLONE {
    %REGISTRY = map { defined $_ && $_->[2] ? ($_->[2] => $_) : () } values %REGISTRY;
    weaken($_) for values %REGISTRY;
}

my $code = make('result');

is(inspect_arg($code), 'known', 'argument call sees the registered coderef');
is($code->(), 'result', 'coderef callable after passing it as an argument');

my $child = threads->create(sub {
    return [ inspect_arg($code), $code->() ];
})->join;

is($child->[0], 'known', 'cloned coderef passed as an argument is still registered');
is($child->[1], 'result', 'weak edge to the cloned coderef survives the argument call');
