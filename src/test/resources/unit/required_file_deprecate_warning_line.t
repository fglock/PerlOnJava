use strict;
use warnings;
no warnings 'once';
use Test::More;
use File::Path qw(make_path);
use File::Temp qw(tempdir);
use lib 'src/main/perl/lib';

my $dir = tempdir(CLEANUP => 1);
my ($arch, $priv, $sitearch, $site) = map { "$dir/$_" } qw(arch priv sitearch site);
make_path($arch, $priv, $sitearch, $site);
for my $root ($arch, $priv) {
    open my $fh, '>', "$root/Deprecated.pm" or die "open module: $!";
    print {$fh} "package Deprecated; use strict; use deprecate; q(Harmless);\n";
    close $fh or die "close module: $!";
}

local %deprecate::Config = (
    archlibexp => $arch,
    privlibexp => $priv,
    sitearchexp => $sitearch,
    sitelibexp => $site,
);
local @INC = ($arch, $priv, @INC);
my $warning = '';
{
    local $SIG{__WARN__} = sub { $warning .= $_[0] };
    use warnings qw(deprecated);
    my $require_line = __LINE__ + 1;
    require Deprecated;
    like($warning, qr/\Qline $require_line.\E\n\z/,
        'required core module warning reports the require call line');
}

done_testing;
