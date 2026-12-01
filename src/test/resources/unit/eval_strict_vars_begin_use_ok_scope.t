use Test::More;

BEGIN {
    Test::More::use_ok('strict');
    Test::More::use_ok('warnings');
}
no warnings 'once';
my $probe = $undeclared_after_use_ok;
ok(!defined $probe, 'strict loaded by use_ok inside BEGIN does not affect later source');

my $strict_error = do {
    local $@;
    eval q{use strict; $eval_local_missing; 1;};
    $@;
};
like($strict_error, qr/Global symbol "\$eval_local_missing" requires explicit package name/,
    'strict remains active for the eval that imports it');

done_testing();
