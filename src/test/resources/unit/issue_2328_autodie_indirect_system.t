use strict;
use warnings;
use Test::More;
use autodie qw(:all);

sub try_exec {
    my ($path) = @_;
    no autodie;
    no warnings 'exec';
    return system { $path } $path;
}

ok(defined(&try_exec), 'indirect system compiles after no autodie');

done_testing;
