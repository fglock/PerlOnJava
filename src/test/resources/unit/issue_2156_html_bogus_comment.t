use strict;
use warnings;

use HTML::Parser;
use Test::More;

my @events;
my $parser = HTML::Parser->new(api_version => 3);
$parser->handler(comment => sub { push @events, [comment => $_[0]] }, 'text');
$parser->handler(declaration => sub { push @events, [declaration => $_[0]] }, 'text');
$parser->parse('<! comment !>');
$parser->eof;

is_deeply(\@events, [[comment => '<! comment !>']], 'HTML bogus comment is emitted through comment handler');

done_testing;
