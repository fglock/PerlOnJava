use strict;
use warnings;
use B::Deparse ();
use Scalar::Util qw(refaddr);
use Test::More;

our $dereferenced = 0;
{
    package DeparseCodeOverload;
    use overload '&{}' => sub { ++$main::dereferenced; die 'unexpected overload' }, fallback => 1;
}

my $deparser = B::Deparse->new('-si2');
my $code = sub { die 'deparse this body'; };
my $source = $deparser->coderef2text($code);
like($source, qr/\bdie ['"]deparse this body['"];?/, 'deparser returns the ordinary code body');
my $address = refaddr($code);
bless $code, 'DeparseCodeOverload';
is($deparser->coderef2text($code), $source, 'blessed code deparses to the same body');
is($dereferenced, 0, 'deparsing does not invoke dereference overload');
is(ref($code), 'DeparseCodeOverload', 'deparsing retains the original blessing');
is(refaddr($code), $address, 'deparsing retains the original code identity');
done_testing;
