use strict;
use warnings;
use Test::More;

sub unproto_sub { return scalar(@_) ? $_[0] : 'empty' }
sub empty_proto_sub () { return undef }
sub scalar_proto_sub ($) { return $_[0] }

$_ = 'matchme';
is((unproto_sub //) ? 1 : 0, 1, 'unprototyped sub followed by // parses // as empty regex m//');
is((empty_proto_sub // 2), 2, '()-prototyped sub followed by // parses // as defined-or');

sub check_shift {
    return (shift // 2);
}
is(check_shift(undef), 2, 'shift followed by // parses // as defined-or');
is(check_shift(5), 5, 'shift followed by // returns defined argument');

is((scalar_proto_sub //) ? 1 : 0, 1, '($)-prototyped sub followed by // parses // as empty regex m//');

done_testing();
