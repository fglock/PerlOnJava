use strict;
use warnings;
use Test::More tests => 2;

{
    package Local::OpenActions;
    our $actions = '';

    sub TIESCALAR { bless \my $value, shift }
    sub FETCH { $actions .= ':F'; ${$_[0]} }
    sub STORE { $actions .= ":S($_[1])"; ${$_[0]} = $_[1] }
}

my $value;
tie $value, 'Local::OpenActions';
$value = 'GHI';
$Local::OpenActions::actions = '';
my $fh;
ok(open($fh, '+<', \$value), 'open read/write tied scalar');
is($Local::OpenActions::actions, ':F:S(GHI)', 'open performs tied FETCH and STORE');
close $fh or die "close scalar handle: $!";
