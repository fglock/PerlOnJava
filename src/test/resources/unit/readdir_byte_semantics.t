use strict;
use warnings;
use Test::More tests => 2;
use File::Temp qw(tempdir);

my $root = tempdir(CLEANUP => 1);
my $name = "\x{30c6}\x{30b9}\x{30c8}";
mkdir "$root/$name" or die "mkdir non-ASCII directory: $!";

opendir my $dh, $root or die "opendir temporary directory: $!";
my ($entry) = grep { defined($_) && length($_) > 2 } readdir $dh;
closedir $dh or die "closedir temporary directory: $!";
rmdir "$root/$name" or die "remove non-ASCII directory: $!";

ok(defined $entry, 'readdir returns a non-ASCII directory entry');
ok(!utf8::is_utf8($entry), 'readdir returns filesystem bytes without the UTF-8 flag');
