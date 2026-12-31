use strict;
use warnings;
no warnings 'once';
use Test::More;

BEGIN {
    require './src/main/perl/lib/syntax.pm';
    require './src/main/perl/lib/Syntax/Feature/Method.pm';
    $INC{'syntax.pm'} = 'src/main/perl/lib/syntax.pm';
    $INC{'Syntax/Feature/Method.pm'} = 'src/main/perl/lib/Syntax/Feature/Method.pm';
}

our @CALLS;

BEGIN {
    package Syntax::Feature::DemoFeature;
    $INC{'Syntax/Feature/DemoFeature.pm'} = __FILE__;
    sub install {
        my ($class, %args) = @_;
        push @main::CALLS, [ 'install', $class, %args ];
    }
    sub uninstall {
        my ($class, %args) = @_;
        push @main::CALLS, [ 'uninstall', $class, %args ];
    }

    package Syntax::Feature::FooBar::BazQux;
    $INC{'Syntax/Feature/FooBar/BazQux.pm'} = __FILE__;
    sub install {
        my ($class, %args) = @_;
        push @main::CALLS, [ 'install_nested', $class, %args ];
    }

    package Syntax::Feature::OtherFeature;
    $INC{'Syntax/Feature/OtherFeature.pm'} = __FILE__;
    sub install {
        my ($class, %args) = @_;
        push @main::CALLS, [ 'install_other', $class, %args ];
    }

    package Syntax::Feature::EachOnArray;
    $INC{'Syntax/Feature/EachOnArray.pm'} = __FILE__;
    sub install {
        my ($class, %args) = @_;
        push @main::CALLS, [ 'install_each', $class, $args{into} ];
    }
}

our ($DEMO_CALLS, $OPTS_CALLS);
{
    package DemoTarget;
    use syntax 'demo_feature';
    no syntax 'demo_feature';
    BEGIN { $main::DEMO_CALLS = [ @main::CALLS ]; @main::CALLS = (); }
}

is($DEMO_CALLS->[0][0], 'install', 'use syntax demo_feature calls install');
is($DEMO_CALLS->[0][1], 'Syntax::Feature::DemoFeature', 'install receives transformed class');
my %inst = @{$DEMO_CALLS->[0]}[2 .. $#{$DEMO_CALLS->[0]}];
is($inst{into}, 'DemoTarget', 'install receives caller package in into');
is($inst{identifier}, 'demo_feature', 'install receives identifier');
is($inst{options}, undef, 'install receives undef options when none passed');
is_deeply($inst{outer}, ['demo_feature'], 'install receives outer argument list');

is($DEMO_CALLS->[1][0], 'uninstall', 'no syntax demo_feature calls uninstall');
my %uninst = @{$DEMO_CALLS->[1]}[2 .. $#{$DEMO_CALLS->[1]}];
is($uninst{from}, 'DemoTarget', 'uninstall receives caller package in from');
is($uninst{identifier}, 'demo_feature', 'uninstall receives identifier');

{
    package OptsTarget;
    use syntax 'foo_bar/baz_qux', demo_feature => { opt => 1 }, 'other_feature';
    BEGIN { $main::OPTS_CALLS = [ @main::CALLS ]; @main::CALLS = (); }
}
is($OPTS_CALLS->[0][0], 'install_nested', 'slashed snake_case feature dispatches to FooBar::BazQux');
my %opts_inst = @{$OPTS_CALLS->[1]}[2 .. $#{$OPTS_CALLS->[1]}];
is_deeply($opts_inst{options}, { opt => 1 }, 'option hashref is passed as options, not treated as a feature name');
is($OPTS_CALLS->[2][0], 'install_other', 'subsequent feature after option hashref is still installed');

# Warning when uninstall is not implemented
{
    my @warns;
    local $SIG{__WARN__} = sub { push @warns, @_ };
    syntax->unimport_from('OptsTarget', 'other_feature');
    like($warns[0] || '', qr/uninstall/i, 'unimport_from warns when feature lacks uninstall');
}

# import_into and unimport_from
@CALLS = ();
syntax->import_into('ManualTarget', demo_feature => { a => 2 });
my %manual_inst = @{$CALLS[0]}[2 .. $#{$CALLS[0]}];
is($manual_inst{into}, 'ManualTarget', 'import_into targets specified package');
is_deeply($manual_inst{options}, { a => 2 }, 'import_into passes options');
syntax->unimport_from('ManualTarget', 'demo_feature');
my %manual_uninst = @{$CALLS[1]}[2 .. $#{$CALLS[1]}];
is($manual_uninst{from}, 'ManualTarget', 'unimport_from targets specified package');

# each_on_array style usage with tied array
{
    package TiedArrDemo;
    sub TIEARRAY { bless [ 'x', 'y' ], shift }
    sub FETCHSIZE { scalar @{$_[0]} }
    sub FETCH { $_[0][$_[1]] }
}
{
    package EachTarget;
    use syntax 'each_on_array';
    tie my @arr, 'TiedArrDemo';
    my @seen;
    while (my ($idx, $val) = each @arr) {
        push @seen, "$idx=$val";
    }
    ::is_deeply(\@seen, ['0=x', '1=y'], 'each @tied_array works alongside use syntax each_on_array');
}

# Coexistence of bundled method and custom feature in same use syntax list
if ($^X =~ /jperl-exec|jperl/i) {
    @CALLS = ();
    my $ok = eval q{
        package CoexistTarget;
        use syntax 'method', demo_feature => { mix => 1 };
        method greet ($who) { "hi $who" }
        1;
    };
    is($ok, 1, 'use syntax method + custom feature compiles on PerlOnJava') or diag $@;
    is(CoexistTarget->greet('world'), 'hi world', 'method keyword works alongside custom feature');
    my %mix_inst = @{$CALLS[0]}[2 .. $#{$CALLS[0]}];
    is($mix_inst{into}, 'CoexistTarget', 'custom feature in same use syntax list also installs');
}

done_testing();
