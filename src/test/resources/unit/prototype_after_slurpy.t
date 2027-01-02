use strict;
use warnings;
use Test::More;

my @warnings;
BEGIN {
    $SIG{__WARN__} = sub { push @warnings, @_ };
}

package ProtoAfterSlurpy {
    sub f (@&) { return scalar(@_) }
    sub g (@$) { return scalar(@_) }
    sub h (%&) { return scalar(@_) }
    sub k ($@$) { return join(":", @_) }
}

BEGIN {
    delete $SIG{__WARN__};
}

is(scalar(@warnings), 4, "emitted 4 prototype warnings");
like($warnings[0], qr/Prototype after '\@'/, "warning for (\@&)");
like($warnings[1], qr/Prototype after '\@'/, "warning for (\@\$)");
like($warnings[2], qr/Prototype after '%'/, "warning for (%&)");
like($warnings[3], qr/Prototype after '\@'/, "warning for (\$\@\$)");

is(ProtoAfterSlurpy::f(override => sub { 1 }), 2,
    "(\@&) accepts fat-comma key and coderef");
is(ProtoAfterSlurpy::g(1, 2, 3), 3,
    "(\@\$) accepts multiple arguments");
is(ProtoAfterSlurpy::g(), 0,
    "(\@\$) accepts zero arguments");
is(ProtoAfterSlurpy::h(a => 1, b => 2), 4,
    "(%&) accepts list arguments");
is(ProtoAfterSlurpy::k("x", "y", "z"), "x:y:z",
    "(\$\@\$) accepts leading scalar plus remaining list");

done_testing();
