use strict;
use warnings;
use Test::More tests => 4;
use Config;

my ($revision, $version, $subversion) = "$^V" =~ /^v(\d+)\.(\d+)\.(\d+)/;
ok(defined $subversion, '$^V has a three-part Perl version');
is($Config::Config{PERL_REVISION}, $revision, 'Config revision matches $^V');
is($Config::Config{PERL_VERSION}, $version, 'Config version matches $^V');
is($Config::Config{PERL_SUBVERSION}, $subversion, 'Config subversion matches $^V');
