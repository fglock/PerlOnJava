use strict;
use warnings;
use Test::More tests => 2;

my @destroyed;
{
    package CallArgumentTracked;
    sub DESTROY { push @destroyed, 'destroyed' }
}

sub replace_argument { $_[0] = bless {}, 'CallArgumentTracked' }

my $value = 1;
replace_argument($value);
is(ref($value), 'CallArgumentTracked', 'assignment through an argument updates the caller cell');
undef $value;
is_deeply(\@destroyed, ['destroyed'], 'replacement reference is released exactly once');
