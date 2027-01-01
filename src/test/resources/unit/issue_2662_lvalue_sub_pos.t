use strict;
use warnings;
use Test::More tests => 7;

{
    my $s = "abc";
    sub lval_pos_undef :lvalue { pos($s) }
    lval_pos_undef() = 1;
    is(pos($s), 1, 'assign to unset pos() returned from :lvalue sub');
    lval_pos_undef() += 1;
    is(pos($s), 2, 'compound-assign to pos() returned from :lvalue sub');
}

{
    my $s = "abc";
    pos($s) = 1;
    sub lval_pos_defined :lvalue { pos($s) }
    lval_pos_defined() = 2;
    is(pos($s), 2, 'assign to already-defined pos() returned from :lvalue sub');
}

{
    my $str = "hello";
    my $obj = { regex => \$str };
    sub lval_rx :lvalue { $_[0]{regex} }
    sub lval_rxpos :lvalue { pos ${&lval_rx($_[0])} }
    lval_rxpos($obj) = 3;
    is(pos($str), 3, 'assign to pos(${&lval_rx}) returned from :lvalue sub');
    is(lval_rxpos($obj), 3, 'read pos(${&lval_rx}) returned from :lvalue sub');
}

{
    use bytes;
    my $s = "\x{e9}bc";
    sub lval_pos_bytes :lvalue { pos($s) }
    lval_pos_bytes() = 2;
    is(pos($s), 2, 'assign to use bytes pos() returned from :lvalue sub');
}

{
    my $s = "abc";
    sub lval_pos_for :lvalue { pos($s) }
    for (lval_pos_for()) { $_ = 2; }
    is(pos($s), 2, 'alias pos() returned from :lvalue sub in foreach');
}
