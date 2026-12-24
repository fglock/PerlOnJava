use strict;
use warnings;
use Test::More;
use HTML::Parser;

my @events;
my $parser = HTML::Parser->new(
    start_h => [sub { push @events, "S($_[0]|$_[1])" }, 'tagname, skipped_text'],
    end_h   => [sub { push @events, "E($_[0]|$_[1])" }, 'tagname, skipped_text'],
);
$parser->parse('before<b>inside</b>after');
$parser->eof;

is_deeply(
    \@events,
    ['S(b|before)', 'E(b|inside)'],
    'skipped_text supplies text since the previous event',
);

done_testing();
