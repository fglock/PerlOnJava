use strict;
use warnings;
use Test::More;
use lib 'src/main/perl/lib';
use CPAN::FindDependencies::MakeMaker qw(getreqs_from_mm);

# A Makefile.PL that runs longer than the former 10-second Unix deadline must
# still yield its prerequisites; a cold child JVM on a loaded host is slow.
my $requirements = getreqs_from_mm(<<'MAKEFILE_PL');
use ExtUtils::MakeMaker;
sleep 12;
WriteMakefile(
    NAME => 'Local::SlowFixture',
    VERSION => '0.01',
    PREREQ_PM => { 'Example::Slow::Dependency' => '2.34' },
);
MAKEFILE_PL

is_deeply(
    $requirements,
    { 'Example::Slow::Dependency' => '2.34' },
    'dependency extraction tolerates a Makefile.PL slower than 10 seconds',
);

done_testing;
