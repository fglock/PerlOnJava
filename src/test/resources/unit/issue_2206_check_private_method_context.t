use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More;

if (!eval { require Object::InsideOut; 1 }) {
    plan skip_all => 'Object::InsideOut is not installed';
}

my ($fh, $script) = tempfile('issue-2206-XXXXXX', SUFFIX => '.pl', UNLINK => 1);
print {$fh} "BEGIN { require Object::InsideOut; }\n1;\n"
    or die "Unable to write child script: $!";
close $fh or die "Unable to close child script: $!";

my @command = ($^X);
push @command, '--interpreter' if $ENV{JPERL_INTERPRETER};
push @command, $script;
my $status = system('timeout', '60', @command);

is($status, 0,
    'Object::InsideOut deferred CHECK can call its private initializer in its package');

done_testing;
