use strict;
use warnings;
use Test::More;

my @warnings;
local $SIG{__WARN__} = sub { push @warnings, $_[0] };

sub return_many_lexicals {
    my ($result, $uninitialized, $v01, $v02, $v03, $v04, $v05, $v06,
        $v07, $v08, $v09, $v10, $v11, $v12) = @_;
    my $number = 0 + $uninitialized;
    return $result;
}

is(return_many_lexicals(37, undef), 37, 'return value survives cleanup of many lexicals');
like($warnings[0] // '', qr/Use of uninitialized value \$uninitialized/, 'warning names the uninitialized lexical');

sub die_with_many_lexicals {
    my ($v01, $v02, $v03, $v04, $v05, $v06, $v07, $v08, $v09, $v10, $v11, $v12) = @_;
    die "expected failure\n";
}

my $ok = eval { die_with_many_lexicals(1 .. 12); 1 };
ok(!$ok, 'exception propagates through a sub with many lexicals');
like($@, qr/^expected failure/, 'exception is preserved during lexical cleanup');

done_testing();
