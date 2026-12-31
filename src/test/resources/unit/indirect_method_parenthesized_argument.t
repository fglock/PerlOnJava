use strict;
use warnings;
use Test::More;

{
    package LocalReader;
    sub READ {
        my ($self, undef, $length) = @_;
        $_[1] = substr($self->{data}, 0, $length);
        return length $_[1];
    }
    sub arguments { [@_[1 .. $#_]] }
}
my $reader = bless { data => 'abcdef' }, 'LocalReader';
my @results = (READ $reader (my $buffer), 5);
is_deeply(\@results, [5], 'the length remains an argument to the indirect READ');
is($buffer, 'abcde', 'the parenthesized lexical stays an aliased argument');

is_deeply([arguments $reader (1, 2), 3], [[1, 2, 3]],
    'a parenthesized list can be followed by more indirect method arguments');
is_deeply([arguments $reader, 4], [[], 4],
    'a comma immediately after the invocant still belongs to the enclosing list');
is_deeply([arguments $reader 1, 2], [[1, 2]],
    'an ordinary indirect list call still consumes its comma-separated arguments');

done_testing;
