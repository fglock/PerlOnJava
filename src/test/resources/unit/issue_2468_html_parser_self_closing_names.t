use strict;
use warnings;
use HTML::Parser;
use Test::More;

my @starts;
my @ends;
my $parser = HTML::Parser->new(api_version => 3);
$parser->handler(start => sub {
    my ($self, $tag, $attr) = @_;
    push @starts, [$tag, exists $attr->{'/' } ? 1 : 0];
}, 'self,tagname,attr');
$parser->handler(end => sub { push @ends, $_[1] }, 'self,tagname');
$parser->parse('<br/><div/>');
$parser->eof;

is_deeply(\@starts, [['br/', 0], ['div/', 0]], 'slash remains in self-closing callback names');
is_deeply(\@ends, [], 'parser does not synthesize end callbacks');

done_testing();
