use strict;
use warnings;
use File::Spec;
use FindBin;
use Test::More;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
open my $makefile, '<', File::Spec->catfile($root, 'Makefile')
    or die "cannot read Makefile: $!";
my $source = do { local $/; <$makefile> } // '';
close $makefile;

like(
    $source,
    qr/^test-interpreter:\n(?:[^\n]*\n)*?\tJPERL_INTERPRETER=1 perl dev\/tools\/perl_test_runner\.pl --strict-exit\b/m,
    'the full interpreter gate fails when any unit test is not passing',
);

done_testing;
