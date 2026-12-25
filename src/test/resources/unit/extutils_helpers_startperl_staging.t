use strict;
use warnings;
use Config;
use File::Copy qw(copy);
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;

plan skip_all => 'Unix script staging requires a Unix launcher'
    if $^O eq 'MSWin32' || $Config{osname} eq 'MSWin32';
plan skip_all => 'ExtUtils::Helpers::Unix is required for CPAN script staging'
    unless eval { require ExtUtils::Helpers::Unix; 1 };

my $dir = tempdir(CLEANUP => 1);
my $source = File::Spec->catfile($dir, 'source.pl');
my $script = File::Spec->catfile($dir, 'staged-script');
my $body = 'print "staged with @ARGV\n";' . "\n";
open my $out, '>', $source or die "open $source: $!";
print {$out} "#!perl\n", $body or die "write $source: $!";
close $out or die "close $source: $!";

copy($source, $script) or die "copy $source to $script: $!";
ExtUtils::Helpers::Unix::make_executable($script);
ok(-x $script, 'the staged script is executable');

open my $in, '<', $script or die "open $script: $!";
my $contents = do { local $/; <$in> };
close $in or die "close $script: $!";
is($contents, "$Config{startperl}\n$body",
    'the staged script starts with the entire configured launcher and preserves its body');

open my $output, '-|', $script, 'alpha', 'beta'
    or die "execute $script: $!";
my $text = do { local $/; <$output> };
ok(close($output), 'the staged launcher runs directly');
is($text, "staged with alpha beta\n", 'the launcher passes arguments to the script');

done_testing();
