use strict;
use warnings;
use Test::More;
use feature 'isa';

my $s = "abcdef";
my $scalar = 42;
my $aref = [1, 2];
my $href = { a => 1 };
my $sref = \$scalar;
my $cref = sub { 1 };
my $qr = qr/abc/;
my $vs = v1.2.3;
my $gref = \*STDOUT;

my @unblessed_cases = (
    [ "scalar ref",       \$scalar,       "SCALAR",  ["REF", "VSTRING", "LVALUE", "ARRAY", "HASH"] ],
    [ "ref to arrayref",  \$aref,         "REF",     ["SCALAR", "ARRAY", "VSTRING", "LVALUE"] ],
    [ "ref to hashref",   \$href,         "REF",     ["SCALAR", "HASH", "VSTRING", "LVALUE"] ],
    [ "ref to scalarref", \$sref,         "REF",     ["SCALAR", "VSTRING", "LVALUE"] ],
    [ "ref to coderef",   \$cref,         "REF",     ["SCALAR", "CODE", "VSTRING", "LVALUE"] ],
    [ "ref to regexp",    \$qr,           "REF",     ["SCALAR", "Regexp", "REGEXP", "VSTRING", "LVALUE"] ],
    [ "ref to globref",   \$gref,         "REF",     ["SCALAR", "GLOB", "VSTRING", "LVALUE"] ],
    [ "vstring ref",      \$vs,           "VSTRING", ["SCALAR", "REF", "LVALUE"] ],
    [ "substr lvalue",    \substr($s,1,2),"LVALUE",  ["SCALAR", "REF", "VSTRING"] ],
    [ "vec lvalue",       \vec($s,0,8),   "LVALUE",  ["SCALAR", "REF", "VSTRING"] ],
);

for my $case (@unblessed_cases) {
    my ($name, $val, $expected, $negatives) = @$case;
    ok(UNIVERSAL::isa($val, $expected), "unblessed $name: UNIVERSAL::isa(..., $expected)");
    ok(!($val isa $expected), "unblessed $name: infix isa $expected is false for unblessed ref");
    for my $neg (@$negatives) {
        ok(!UNIVERSAL::isa($val, $neg), "unblessed $name: !UNIVERSAL::isa(..., $neg)");
        ok(!($val isa $neg), "unblessed $name: !(\$val isa $neg)");
    }
}

my $b_scalar  = do { my $x = 1; bless \$x, "MyPkg" };
my $b_aref    = bless \$aref, "MyPkg";
my $b_href    = bless \$href, "MyPkg";
my $b_sref    = bless \$sref, "MyPkg";
my $b_cref    = bless \$cref, "MyPkg";
my $b_qrref   = bless \$qr,   "MyPkg";
my $b_gref    = bless \$gref, "MyPkg";
my $b_vs      = do { my $v = v1.2.3; bless \$v, "MyPkg" };
my $b_substr  = bless \substr($s, 1, 2), "MyPkg";
my $b_vec     = bless \vec($s, 0, 8), "MyPkg";

my @blessed_cases = (
    [ "blessed scalar ref",       $b_scalar, "SCALAR",  ["REF", "VSTRING", "LVALUE"] ],
    [ "blessed ref to arrayref",  $b_aref,   "REF",     ["SCALAR", "ARRAY", "VSTRING", "LVALUE"] ],
    [ "blessed ref to hashref",   $b_href,   "REF",     ["SCALAR", "HASH", "VSTRING", "LVALUE"] ],
    [ "blessed ref to scalarref", $b_sref,   "REF",     ["SCALAR", "VSTRING", "LVALUE"] ],
    [ "blessed ref to coderef",   $b_cref,   "REF",     ["SCALAR", "CODE", "VSTRING", "LVALUE"] ],
    [ "blessed ref to regexp",    $b_qrref,  "REF",     ["SCALAR", "Regexp", "REGEXP", "VSTRING", "LVALUE"] ],
    [ "blessed ref to globref",   $b_gref,   "REF",     ["SCALAR", "GLOB", "VSTRING", "LVALUE"] ],
    [ "blessed vstring ref",      $b_vs,     "VSTRING", ["SCALAR", "REF", "LVALUE"] ],
    [ "blessed substr lvalue",    $b_substr, "LVALUE",  ["SCALAR", "REF", "VSTRING"] ],
    [ "blessed vec lvalue",       $b_vec,    "LVALUE",  ["SCALAR", "REF", "VSTRING"] ],
);

for my $case (@blessed_cases) {
    my ($name, $obj, $expected, $negatives) = @$case;
    ok($obj->isa("MyPkg"), "$name: ->isa('MyPkg')");
    ok($obj->isa($expected), "$name: ->isa('$expected')");
    ok(UNIVERSAL::isa($obj, $expected), "$name: UNIVERSAL::isa(..., $expected)");
    ok($obj isa $expected, "$name: infix isa $expected");
    for my $neg (@$negatives) {
        ok(!$obj->isa($neg), "$name: !->isa('$neg')");
        ok(!($obj isa $neg), "$name: !(\$obj isa $neg)");
    }
}

done_testing();
