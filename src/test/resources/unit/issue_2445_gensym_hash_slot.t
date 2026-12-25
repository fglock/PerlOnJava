use strict;
use warnings;
use Symbol qw(gensym);
use Test::More tests => 4;

my $glob = gensym();
my $state = { mode => '>>' };
$$glob = $state;
is($$glob->{mode}, '>>', 'scalar glob dereference uses the assigned hash slot');
is(*{$glob}{HASH}, $state, 'the hash slot aliases the assigned hash');

my $replacement = { mode => '<' };
{
    no strict 'refs';
    $$glob = $replacement;
}
is($$glob->{mode}, '<', 'non-strict dereference updates the same glob');
is(*{$glob}{HASH}, $replacement, 'the replaced slot aliases the new hash');
