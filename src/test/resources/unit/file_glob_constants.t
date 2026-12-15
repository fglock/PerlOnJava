use strict;
use warnings;
use Test::More;

use File::Glob qw(:glob);

is(GLOB_ERR, 4, 'GLOB_ERR matches the Perl export');
is(GLOB_ERROR, 0, 'GLOB_ERROR retains its status value');
is(GLOB_NOCHECK, 16, 'GLOB_NOCHECK matches the Perl export');
is(GLOB_NOSORT, 32, 'GLOB_NOSORT matches the Perl export');

my @flag_names = qw(
    GLOB_ABEND GLOB_ALPHASORT GLOB_ALTDIRFUNC GLOB_BRACE GLOB_CSH
    GLOB_ERR GLOB_ERROR GLOB_LIMIT GLOB_MARK GLOB_NOCASE GLOB_NOCHECK
    GLOB_NOMAGIC GLOB_NOSORT GLOB_NOSPACE GLOB_QUOTE GLOB_TILDE
);

for my $tag (qw(glob bsd_glob)) {
    my %exports = map { $_ => 1 } @{$File::Glob::EXPORT_TAGS{$tag}};
    ok($exports{$_}, ":$tag exports $_") for @flag_names;
    ok($exports{bsd_glob}, ":$tag exports bsd_glob");
    ok(!$exports{glob}, ":$tag does not export glob");
    ok(!$exports{csh_glob}, ":$tag does not export csh_glob");
}

ok(grep { $_ eq 'csh_glob' } @File::Glob::EXPORT_OK,
    'csh_glob remains available through the explicit export list');
ok(!grep { $_ eq 'glob' } @File::Glob::EXPORT_OK,
    'glob is not part of File::Glob optional exports');

{
    package FileGlobBsdTagImport;
    File::Glob->import(':bsd_glob');
}
ok(defined &FileGlobBsdTagImport::GLOB_ERR,
    ':bsd_glob imports GLOB_ERR under strict');

done_testing();
