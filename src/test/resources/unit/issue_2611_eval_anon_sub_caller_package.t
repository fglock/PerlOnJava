use strict;
use warnings;
use File::Temp qw(tempdir);
use Test::More tests => 4;

my $dir = tempdir(CLEANUP => 1);
my %files = (
    'ModB.pm' => <<'END_PM',
package ModB;
use strict;
use warnings;
sub target_scalar { return scalar caller; }
sub target_list   { return (caller 0)[0]; }
sub forward_scalar { goto &target_scalar; }
sub forward_list   { goto &target_list; }
sub make_action {
    my ($pkg, $subname) = @_;
    return eval "package $pkg;\nsub { ModB::$subname() }";
}
1;
END_PM
    'ModC.pm' => <<'END_PM',
package ModC;
use strict;
use warnings;
use ModB;
sub run_begin_eval {
    my ($pkg, $subname) = @_;
    our $res;
    eval q{ BEGIN { $res = ModB::make_action($pkg, $subname)->(); } 1; } or die $@;
    return $res;
}
1;
END_PM
    'ModD.pm' => <<'END_PM',
package ModD;
use strict;
use warnings;
use ModC;
our $DIRECT_SCALAR  = ModC::run_begin_eval('TargetPkgDirect',  'target_scalar');
our $DIRECT_LIST    = ModC::run_begin_eval('TargetPkgDirect',  'target_list');
our $FORWARD_SCALAR = ModC::run_begin_eval('TargetPkgForward', 'forward_scalar');
our $FORWARD_LIST   = ModC::run_begin_eval('TargetPkgForward', 'forward_list');
1;
END_PM
    'ModE.pm' => <<'END_PM',
package ModE;
use strict;
use warnings;
use ModD;
1;
END_PM
);

for my $name (keys %files) {
    open my $fh, '>', "$dir/$name" or die "open $dir/$name: $!";
    print {$fh} $files{$name} or die "write $dir/$name: $!";
    close $fh or die "close $dir/$name: $!";
}

{
    local @INC = ($dir, @INC);
    eval 'require ModE;';
    die $@ if $@;
}

is($ModD::DIRECT_SCALAR,  'TargetPkgDirect',  'scalar caller preserves eval anon sub package during nested eval require');
is($ModD::DIRECT_LIST,    'TargetPkgDirect',  'list caller preserves eval anon sub package during nested eval require');
is($ModD::FORWARD_SCALAR, 'TargetPkgForward', 'scalar caller preserves eval anon sub package across goto &sub');
is($ModD::FORWARD_LIST,   'TargetPkgForward', 'list caller preserves eval anon sub package across goto &sub');
