use strict;
use warnings;
use B::Deparse ();
use Test::More;

my $closure = sub {
    my $value = shift;
    return $value + 1;
};
my $default = B::Deparse->new->coderef2text($closure);
my $styled = B::Deparse->new('-sCi2v\'omitted\'')->coderef2text($closure);
like($default, qr/^ {4}my \$value/m, 'default deparse style indents the body by four spaces');
like($styled, qr/^ {2}my \$value/m, 'the style indentation option indents the body by two spaces');
my $restored = eval 'sub ' . $styled;
is($restored ? $restored->(3) : undef, 4, 'the styled output recompiles with the same behavior');
done_testing;
