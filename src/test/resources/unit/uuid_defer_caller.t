use strict;
use warnings;
use Test::More;
use Try::Tiny;

our ($begin_extra, $begin_extra_line, $begin_import, $begin_import_line);

BEGIN {
    require UUID;
    try {
        $begin_extra_line = __LINE__ + 1;
        UUID::_defer(1, 1);
    }
    catch {
        $begin_extra = $_;
    };
    try {
        $begin_import_line = __LINE__ + 1;
        UUID->import(':defer=nonnumeric');
    }
    catch {
        $begin_import = $_;
    };
}

my $source = __FILE__;
is($begin_extra, "Too many arguments for _defer() at $source line $begin_extra_line.\n",
    'too many arguments in BEGIN report the defer operator');
is($begin_import, "Non-numeric :defer argument at $source line $begin_import_line.\n",
    'a nonnumeric import in BEGIN reports the import operator');

my ($extra, $extra_line);
sub call_extra {
    $extra_line = __LINE__ + 1;
    UUID::_defer(1, 1);
}
try {
    call_extra();
}
catch {
    $extra = $_;
};
is($extra, "Too many arguments for _defer() at $source line $extra_line.\n",
    'too many arguments report the defer operator inside a helper');

my ($nonnum, $nonnum_line);
sub call_nonnum { UUID::_defer('nonnumeric') }
try {
    $nonnum_line = __LINE__ + 1;
    call_nonnum();
}
catch {
    $nonnum = $_;
};
is($nonnum, "Non-numeric :defer argument at $source line $nonnum_line.\n",
    'a nonnumeric argument reports the caller of the containing helper');

my ($indirect, $indirect_line);
sub call_import {
    $indirect_line = __LINE__ + 1;
    UUID->import(':defer=nonnumeric');
}
try {
    call_import();
}
catch {
    $indirect = $_;
};
is($indirect, "Non-numeric :defer argument at $source line $indirect_line.\n",
    'a nonnumeric indirect import reports the import operator');

my ($empty, $empty_line);
try {
    $empty_line = __LINE__ + 1;
    UUID->import(':defer=');
}
catch {
    $empty = $_;
};
is($empty, "Usage: :defer[=N] at $source line $empty_line.\n",
    'empty import retains its syntax error at the import operator');

ok(UUID::_defer(0.125), 'a valid numeric delay is accepted');
is(UUID::_defer(), 0.125, 'the new delay is available');
UUID->import(':defer=0.5');
is(UUID::_defer(), 0.5, 'a numeric import changes the delay');

done_testing();
