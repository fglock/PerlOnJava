use strict;
use warnings;
use HTML::Parser;
use Test::More;

sub start_names {
    my ($case_sensitive) = @_;
    my @names;
    my $parser = HTML::Parser->new(
        api_version => 3,
        case_sensitive => $case_sensitive,
    );
    $parser->handler(start => sub { push @names, $_[1] }, 'self,tagname');
    $parser->parse('<Br/><bR/><br/>');
    $parser->eof;
    return \@names;
}

is_deeply(start_names(1), ['Br/', 'bR/', 'br/'], 'case_sensitive preserves source tag names');
is_deeply(start_names(0), ['br/', 'br/', 'br/'], 'default mode lowercases tag names');

done_testing();
