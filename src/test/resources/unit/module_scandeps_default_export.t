use strict;
use warnings;
use Test::More tests => 2;

use Module::ScanDeps;

ok(defined &scan_deps, 'scan_deps is imported by default');
my $deps = scan_deps(files => []);
is(ref($deps), 'HASH', 'default import returns a usable dependency map');
