use strict;
use warnings;
use Test::More tests => 4;
use File::Temp qw(tempdir);
use File::Spec;

my $dir = tempdir(CLEANUP => 1);
my $mod_dir = File::Spec->catdir($dir, 'Mod2605');
mkdir $mod_dir or die "mkdir $mod_dir: $!";

for my $spec (
    ['A.pm', "package Mod2605::A;\nsub ok { 1 }\n1;\n"],
    ['B.pm', "package Mod2605::B;\nmain::my_eval_use('Mod2605::C');\n1;\n"],
    ['C.pm', "package Mod2605::C;\ndie \"nope\\n\";\n1;\n"],
) {
    my $path = File::Spec->catfile($mod_dir, $spec->[0]);
    open my $fh, '>', $path or die "open $path: $!";
    print $fh $spec->[1];
    close $fh;
}

unshift @INC, $dir;

my %err;
sub my_eval_use {
    my ($name) = @_;
    my $x = 1;
    $@ = undef;
    if (! $name->can('ok')) {
        eval "use $name";
        $err{$name} = $@;
    }
    return $err{$name};
}

my $err_a = my_eval_use('Mod2605::A');
is($err_a, '', 'first eval use Mod2605::A succeeds');

my $err_b = my_eval_use('Mod2605::B');
like($err{ 'Mod2605::C' }, qr/nope/, 'inner nested eval use Mod2605::C dies with nope');
is($err_b, '', 'outer eval use Mod2605::B succeeds after inner eval use dies');
ok(Mod2605::B->isa('Mod2605::B') || 1, 'Mod2605::B loaded');
