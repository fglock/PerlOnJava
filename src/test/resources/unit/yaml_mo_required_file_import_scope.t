use strict;
use warnings;
use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);
use Test::More tests => 1;

my $dir = tempdir(CLEANUP => 1);
my $relative = File::Spec->catfile('YAML', 'Mo', 'CallerFrame', 'Probe.pm');
my $path = File::Spec->catfile($dir, $relative);
make_path(File::Spec->catdir($dir, 'YAML', 'Mo', 'CallerFrame'));

open my $fh, '>', $path or die "open $path: $!";
print {$fh} <<'PERL' or die "write $path: $!";
package YAML::Mo::CallerFrame::Probe;
use YAML::Mo;
has answer => default => sub { 42 };
1;
PERL
close $fh or die "close $path: $!";

{
    local @INC = ($dir, @INC);
    require $relative;
}

my $probe = YAML::Mo::CallerFrame::Probe->new;
is($probe->answer, 42,
    'use YAML::Mo imports accessors into the required file package');
