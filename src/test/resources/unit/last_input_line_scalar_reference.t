use strict;
use warnings;
use Scalar::Util qw(refaddr reftype);
use Test::More;

my $data = "first\nsecond\n";
open my $input, '<', \$data or die $!;
my $line = <$input>;
is($line, "first\n", 'read from the scalar handle');
my $number = \$.;
is(ref($number), 'SCALAR', 'the input line number is an ordinary magic scalar reference');
is(reftype($number), 'SCALAR', 'Scalar::Util sees the same scalar referent type');
is(refaddr($number), refaddr(\$.), 'repeated references see the same scalar cell');
is($$number, 1, 'dereferencing the line number reads the active handle');
$line = <$input>;
is($$number, 2, 'the saved reference sees later reads');
$$number = 7;
is($., 7, 'writing through the reference updates the input line number');

my $text = 'abc';
my $slice = \substr($text, 0, 1);
is(ref($slice), 'LVALUE', 'a real substring lvalue retains its reference type');
is(reftype($slice), 'LVALUE', 'Scalar::Util still identifies a substring lvalue');
$$slice = 'x';
is($text, 'xbc', 'the substring reference stays writable');

done_testing;
