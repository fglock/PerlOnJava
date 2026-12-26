use strict;
use warnings;
use Test::More;
use lib 'src/main/perl/lib';
use ExtUtils::MM_Unix;

my $mm = bless {}, 'ExtUtils::MM_Unix';
my $makefile_macros = $mm->constants;

like($makefile_macros, qr/^DIRFILESEP = \/$/m, 'Makefile defines the directory separator');
like($makefile_macros, qr/^DFSEP = \$\(DIRFILESEP\)$/m, 'Makefile defines DFSEP as the separator alias');
done_testing();
