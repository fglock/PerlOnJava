use strict;
use warnings;
use File::Temp qw(tempdir);
use Test::More tests => 4;

my $dir = tempdir(CLEANUP => 1);
open my $fh1, '>', "$dir/helper_eval.pl" or die "open helper_eval.pl: $!";
print {$fh1} "sub issue2620_eval_helper { return __PACKAGE__; }\n1;\n";
close $fh1 or die "close helper_eval.pl: $!";

open my $fh2, '>', "$dir/helper_reqok.pl" or die "open helper_reqok.pl: $!";
print {$fh2} "sub issue2620_reqok_helper { return __PACKAGE__; }\n1;\n";
close $fh2 or die "close helper_reqok.pl: $!";

{
    local @INC = ($dir, @INC);
    package Issue2620::Outer;
    eval 'package main; require "helper_eval.pl";';
    die $@ if $@;
}

is(main::issue2620_eval_helper(), 'main',
    'eval "package main; require ..." from non-main package compiles helper in main');

{
    local @INC = ($dir, @INC);
    require_ok('helper_reqok.pl');
}

is(issue2620_reqok_helper(), 'main',
    'Test::More::require_ok compiles package-less helper in main');
is(defined(&Test::More::issue2620_reqok_helper), '',
    'Test::More::require_ok does not leak helper into Test::More');
