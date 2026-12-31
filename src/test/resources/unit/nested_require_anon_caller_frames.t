use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);
use File::Spec;

my $dir = tempdir(CLEANUP => 1);
unshift @INC, $dir;

my ($observed_c0, $caller_after_eval, $next_after_eval);

my $cb = sub {
    my ($delegate, $arg) = @_;
    my $res = $delegate->();
    if ($arg eq 'NestedTargetMod.pm') {
        $observed_c0 = [ caller(0) ];
        my $up = 0;
        my @c;
        do { @c = caller($up++) } while (
            @c and ($c[1] eq __FILE__ or $c[3] eq '(eval)')
        );
        $caller_after_eval = \@c;
        $next_after_eval = [ caller($up) ];
    }
    return $res;
};

BEGIN {
    *CORE::GLOBAL::require = sub {
        my ($arg) = @_;
        return $cb->(sub {
            my $res = eval sprintf '
                package %s;
                CORE::require($arg);
            ', scalar caller(2);
            die $@ if $@ ne '';
            return $res;
        }, $arg);
    };
}

{
    open my $fh1, '>', File::Spec->catfile($dir, 'NestedTargetMod.pm') or die $!;
    print $fh1 "package NestedTargetMod;\n1;\n";
    close $fh1;

    open my $fh2, '>', File::Spec->catfile($dir, 'OuterReqMod.pm') or die $!;
    print $fh2 <<'EOM';
package OuterReqMod;
BEGIN {
    eval "require NestedTargetMod;";
}
1;
EOM
    close $fh2;
}

require OuterReqMod;

is($observed_c0->[0], 'main', 'caller(0) package is the immediate require wrapper');
is($observed_c0->[1], __FILE__, 'caller(0) file is this file, not a spliced required-file eval');
is($caller_after_eval->[0], 'OuterReqMod', 'first non-test/non-eval caller package is OuterReqMod');
is($next_after_eval->[3], '(eval)', 'enclosing frame above eval require is (eval)');

done_testing();
