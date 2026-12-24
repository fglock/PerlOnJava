use strict;
use warnings;
use PadWalker qw(peek_my peek_our);
use Test::More tests => 2;

{
    package LocalArgNames;
    use PadWalker qw(peek_my peek_our);

    sub arg_names (;$) {
        my $level = shift || 2;
        { package DB; () = caller($level - 1) }
        return @{{ reverse %{peek_my($level)}, %{peek_our($level)} }}{\(@DB::args)};
    }
}

sub foo { LocalArgNames::arg_names() }

my ($bar, $gorch, @blah);
is_deeply([foo($bar, $gorch, $blah[4])], [qw($bar $gorch), undef],
    'argument names map to the caller lexical slots');

my %source = (left => 1, right => 2);
my %empty;
my %reversed = reverse %source, %empty;
is_deeply(\%reversed, { 1 => 'left', 2 => 'right' },
    'reverse flattens multiple hash arguments before reversing');
