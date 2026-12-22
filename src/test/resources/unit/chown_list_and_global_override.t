use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

our $FAIL = 0;
BEGIN {
    *CORE::GLOBAL::chown = sub { $FAIL ? 0 : CORE::chown(@_) };
}

my ($fh, $path) = tempfile(UNLINK => 1);
close $fh;
my ($uid, $gid) = (stat $path)[4, 5];
my @args = ($uid, $gid, $path);

is(CORE::chown(@args), 1, 'chown takes its uid, gid and files from one array');
is(CORE::chown(@args[0, 1], $path), 1, 'chown takes uid and gid from a slice');
is(chown(@args), 1, 'a call goes through the CORE::GLOBAL::chown override');
is(sub { CORE::chown(@_) }->(@args), 1, 'CORE::chown(@_) forwards the whole argument list');

local $FAIL = 1;
is(chown(@args), 0, 'the override can make chown fail');

done_testing;
