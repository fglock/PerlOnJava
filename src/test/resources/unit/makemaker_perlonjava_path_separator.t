use strict;
use warnings;
use File::Spec;
use Test::More;

use lib 'src/main/perl/lib';
require ExtUtils::MM_PerlOnJava;

my $mm = bless {}, 'ExtUtils::MM_PerlOnJava';
{
    no warnings 'once';
    local $ExtUtils::MM_PerlOnJava::Config{path_sep} = ';';
    my $fragment = $mm->test(TESTS => 't/*.t');
    like(
        $fragment,
        qr/PERLONJAVA_TEST_PERL5LIB = inc;\$\(INST_LIB\);\$\(INST_ARCHLIB\);/,
        'PerlOnJava MakeMaker fragment uses the configured path separator',
    );
}

my $makemaker_path = File::Spec->catfile(
    'src', 'main', 'perl', 'lib', 'ExtUtils', 'MakeMaker.pm');
open my $makemaker, '<', $makemaker_path
    or die "open simplified MakeMaker source $makemaker_path: $!";
my $makemaker_source = do { local $/; <$makemaker> };
close $makemaker or die "close simplified MakeMaker source: $!";

like(
    $makemaker_source,
    qr/PERLONJAVA_TEST_PERL5LIB = inc\$Config\{path_sep\}.*\$Config\{path_sep\}.*\$Config\{path_sep\}.*\$Config\{path_sep\}/,
    'simplified MakeMaker generator uses Config path separators throughout',
);

done_testing();
