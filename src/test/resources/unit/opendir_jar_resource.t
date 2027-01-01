use strict;
use warnings;
use Test::More;

my @jar_inc = grep { /^jar-resource:/ && -d $_ } @INC;

SKIP: {
    skip 'No jar-resource: @INC directory on this runtime', 9 unless @jar_inc;
    my $dir = $jar_inc[0];

    ok(opendir(my $dh, $dir), "opendir succeeds on $dir: $!");
    my @entries = readdir($dh);
    ok(scalar(@entries) > 2, 'readdir returns entries beyond . and ..');
    ok((grep { $_ eq '.' } @entries), 'readdir includes .');
    ok((grep { $_ eq '..' } @entries), 'readdir includes ..');
    ok((grep { $_ eq 'strict.pm' } @entries), 'readdir includes strict.pm');
    ok(closedir($dh), 'closedir succeeds');

    ok(opendir(my $subdh, "$dir/Pod"), "opendir succeeds on $dir/Pod: $!");
    my @sub_entries = readdir($subdh);
    ok((grep { $_ eq 'Perldoc.pm' || $_ eq 'Text.pm' || $_ eq 'Simple.pm' } @sub_entries),
        'subdirectory readdir returns Pod modules');
    closedir($subdh);

    ok(!opendir(my $missing, "$dir/NoSuchDirectory_2638"),
        'opendir fails on nonexistent jar-resource directory');
}

done_testing();
