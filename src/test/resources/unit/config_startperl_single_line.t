use strict;
use warnings;
use Test::More tests => 4;
use Config;
use File::Spec;
use File::Temp qw(tempdir);

ok($Config{startperl} !~ /[\r\n]/,
    'startperl is one executable shebang line');
like($Config{startperl}, qr/\A#!\S+\z/,
    'startperl names a direct PerlOnJava launcher');

SKIP: {
    skip 'direct executable shebang test is Unix-specific', 2
        if $Config{osname} eq 'MSWin32' || $^O eq 'MSWin32';

    my $dir = tempdir(CLEANUP => 1);
    my $script = File::Spec->catfile($dir, 'startperl-staged-script');
    open my $fh, '>', $script or die "open $script: $!";
    print {$fh} "#!perl\nprint \"staged-startperl-ok \@ARGV\\n\";\n";
    close $fh or die "close $script: $!";

    open $fh, '<', $script or die "open $script: $!";
    my $source = do { local $/; <$fh> };
    close $fh or die "close $script: $!";
    $source =~ s/\A#!perl/$Config{startperl}/
        or die 'script is missing its Perl shebang';
    open $fh, '>', $script or die "open $script: $!";
    print {$fh} $source;
    close $fh or die "close $script: $!";
    chmod 0755, $script or die "chmod $script: $!";

    my $output = `"$script" alpha beta 2>&1`;
    my $status = $?;
    is($status, 0, 'staged script executes directly');
    is($output, "staged-startperl-ok alpha beta\n",
        'staged script receives its arguments');
}
