use strict;
use warnings;
use Safe;
use Test::More;

my $default = Safe->new;
my $default_code = $default->reval('sub { exit 42 }');
ok(!defined $default_code,
    'the default compartment rejects exit inside a compiled closure');
like($@, qr/exit.*trapped/i,
    'the default compartment reports why the closure was rejected');

my $deny_warn = Safe->new;
$deny_warn->deny('warn');
my $deny_warn_exit_code = $deny_warn->reval('sub { exit 42 }');
ok(!defined $deny_warn_exit_code,
    'adding a denied operation preserves the default exit restriction');
like($@, qr/exit.*trapped/i,
    'the combined default and explicit mask reports the exit restriction');

my $explicit_exit = Safe->new;
$explicit_exit->deny('exit');
my $explicit_exit_code = $explicit_exit->reval('sub { exit 43 }');
ok(!defined $explicit_exit_code,
    'an explicitly denied exit is rejected inside a compiled closure');
like($@, qr/exit.*trapped/i,
    'explicit exit denial reports why the closure was rejected');

my $explicit_warn = Safe->new;
$explicit_warn->deny('warn');
my $explicit_warn_code = $explicit_warn->reval("sub { warn 'blocked' }");
ok(!defined $explicit_warn_code,
    'explicitly denied operations outside the built-in scan list are rejected');
like($@, qr/warn.*trapped/i,
    'the explicit operation denial is reported');

done_testing;
