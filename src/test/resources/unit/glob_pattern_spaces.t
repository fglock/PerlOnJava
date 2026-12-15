use strict;
use warnings;
use Test::More tests => 1;
use File::Spec;
use File::Temp qw(tempdir);
use File::Glob qw(bsd_glob);

my $root = tempdir(CLEANUP => 1);
my $directory = File::Spec->catdir($root, 'directory with spaces');
mkdir $directory or die "mkdir $directory: $!";

my $file = File::Spec->catfile($directory, 'name with spaces.txt');
open my $fh, '>', $file or die "create $file: $!";
close $fh or die "close $file: $!";

my $pattern = File::Spec->catfile($directory, '*.txt');
is_deeply([bsd_glob($pattern)], [$file],
    'bsd_glob preserves spaces in directory and matched filename');
