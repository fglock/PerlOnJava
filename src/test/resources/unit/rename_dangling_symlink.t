use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);
use File::Copy qw(move);
use Errno qw(ENOENT);

my $dir = tempdir(CLEANUP => 1);
my $dangling = "$dir/dangling_link";
my $moved1   = "$dir/moved_link_1";
my $moved2   = "$dir/moved_link_2";

my $symlink_ok = eval { symlink('nonexistent_target_2636', $dangling) };
SKIP: {
    skip 'symlinks not supported on this platform', 9 unless $symlink_ok;

    ok(-l $dangling, 'dangling symlink created');
    ok(!-e $dangling, 'dangling symlink target does not exist');

    my $ok = rename($dangling, $moved1);
    is($ok, 1, "rename() succeeds on dangling symlink (err=$!)");
    ok(!-l $dangling, 'original dangling symlink path no longer exists');
    ok(-l $moved1, 'renamed path is a symlink');
    is(readlink($moved1), 'nonexistent_target_2636', 'renamed symlink preserves target');

    my $move_ok = move($moved1, $moved2);
    ok($move_ok, "File::Copy::move() succeeds on dangling symlink (err=$!)");
    ok(!-l $moved1, 'source path no longer exists after move()');
    ok(-l $moved2, 'moved path is a symlink');
    is(readlink($moved2), 'nonexistent_target_2636', 'moved symlink preserves target');
}

$! = 0;
my $missing_ok = rename("$dir/does_not_exist_2636", "$dir/dest_2636");
ok(!$missing_ok, 'rename() fails on nonexistent path');
ok($! == ENOENT, 'rename() sets ENOENT on nonexistent path');

done_testing();
