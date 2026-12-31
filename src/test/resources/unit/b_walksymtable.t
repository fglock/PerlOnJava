use strict;
use warnings;
use Test::More tests => 5;
use B qw(walksymtable);

{
    package LocalWalk;
    sub alpha { 11 }
    our $plain = 12;
    package LocalWalk::First;
    sub beta { 22 }
    package LocalWalk::Second;
    sub gamma { 33 }
}

my @symbols;
my @packages;
sub B::GV::record_local_walk_symbol {
    my ($glob) = @_;
    push @symbols, [$glob->STASH->NAME, $glob->NAME, ref($glob->CV)];
}

walksymtable(\%LocalWalk::, 'record_local_walk_symbol', sub {
    push @packages, $_[0];
    return $_[0] eq 'LocalWalk::First::';
}, 'LocalWalk::');

is_deeply(\@packages, ['LocalWalk::First::', 'LocalWalk::Second::'], 'consult recurse for nested packages');
is_deeply([grep { $_->[1] eq 'alpha' } @symbols], [['LocalWalk', 'alpha', 'B::CV']], 'visit the parent package subroutine');
is_deeply([grep { $_->[1] eq 'beta' } @symbols], [['LocalWalk::First', 'beta', 'B::CV']], 'visit the approved child package subroutine');
is_deeply([grep { $_->[1] eq 'gamma' } @symbols], [], 'skip the rejected child package');
is_deeply([grep { $_->[1] eq 'plain' } @symbols], [['LocalWalk', 'plain', 'B::SPECIAL']], 'visit a non-code symbol');
