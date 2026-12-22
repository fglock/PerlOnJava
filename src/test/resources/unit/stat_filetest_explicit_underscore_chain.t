use strict;
use warnings;
use Cwd qw(getcwd);
use File::Temp qw(tempdir tempfile);
use Test::More tests => 2;

my $original_dir = getcwd();
my $temp_dir = tempdir(CLEANUP => 1);
chdir $temp_dir or die "chdir $temp_dir: $!";
my ($handle, $path) = tempfile();
print {$handle} 'x';
close $handle or die "close: $!";

stat($path) or die "stat $path: $!";
ok(!(-f -d _), 'explicit underscore in a nested file test uses the inner result');

lstat($path) or die "lstat $path: $!";
symlink($path, '1') or die "symlink 1: $!";
my $stacked_link_test = eval { -l -e _ };
ok(!$@ && !$stacked_link_test,
    'stacked -l uses the prior lstat result, not the inner boolean as a path');

unlink '1' or die "unlink 1: $!";
unlink $path or die "unlink $path: $!";
chdir $original_dir or die "chdir $original_dir: $!";
