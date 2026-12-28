use strict;
use warnings;
no warnings 'once';
use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;

my $dir = tempdir(CLEANUP => 1);
make_path(File::Spec->catdir($dir, 'Local', 'Dynamic'));

sub write_module {
    my ($relative, $source) = @_;
    my $path = File::Spec->catfile($dir, split m{/}, $relative);
    open my $fh, '>', $path or die "open $path: $!";
    print {$fh} $source or die "write $path: $!";
    close $fh or die "close $path: $!";
}

write_module('Local/Mo.pm', <<'PERL');
package Local::Mo;
my $prefix = __PACKAGE__ . '::';
*{$prefix . 'import'} = sub {
    my ($package) = caller . '::';
    no strict 'refs';
    *{$package . 'extends'} = sub { ${$package . 'parent'} = $_[0] };
};
my $implementation = \&import;
*{$prefix . 'import'} = sub { goto &$implementation };
1;
PERL

write_module('Local/API.pm', <<'PERL');
package Local::API;
sub load_dump {
    my $loaded = eval 'require Local::Dynamic::Dumper; 1';
    die $@ unless $loaded;
    return Local::Dynamic::Dumper::dump();
}
1;
PERL

write_module('Local/Dynamic/Dumper.pm', <<'PERL');
package Local::Dynamic::Dumper;
use Local::Mo;
extends 'Local::Base';
sub dump { 1 }
1;
PERL

sub run_eval {
    my $loaded = eval 'Local::API::load_dump(); 1';
    return ($loaded, $@);
}

my ($loaded, $error);
{
    local @INC = ($dir, @INC);
    require Local::Mo;
    require Local::API;
    ($loaded, $error) = run_eval();
}
ok($loaded, 'required file compile-time import survives nested eval requires') or diag $error;
is($Local::Dynamic::Dumper::parent, 'Local::Base',
    'compile-time import installs helpers into the required package');

done_testing;
