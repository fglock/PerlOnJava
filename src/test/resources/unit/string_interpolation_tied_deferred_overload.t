use strict;
use warnings;
use Test::More tests => 2;

{
    package Local::DeferredInterpolation;
    use overload '.' => 'concat', '""' => 'force', fallback => 1;

    sub new { bless [$_[1]], $_[0] }
    sub concat {
        my ($self, $value, $reverse) = @_;
        my @parts = ref($value) ? @$value : ($value);
        return bless [ $reverse ? (@parts, @$self) : (@$self, @parts) ], ref($self);
    }
    sub force {
        join '', map { ref($_) ? $$_ : defined($_) ? "$_" : '' } @{$_[0]}
    }
}

{
    package Local::DeferredInterpolationTie;
    our $text = 'value';
    sub TIESCALAR { bless [], $_[0] }
    sub FETCH { Local::DeferredInterpolation->new(\$text) }
}

package main;
tie my $value, 'Local::DeferredInterpolationTie';
my $evaluated = eval q{"prefix $value"};
isa_ok($evaluated, 'Local::DeferredInterpolation',
    'interpolation preserves overload returned by tied FETCH');
is("$evaluated", 'prefix value', 'deferred interpolation stringifies correctly');
