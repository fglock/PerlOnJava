use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More tests => 2;

my ($fh, $path) = tempfile(SUFFIX => '.pl', UNLINK => 1);
print {$fh} <<'SCRIPT';
package Issue2564::Required;
our $main_calls = 0;
our $caller_subname;
sub main { ++$main_calls }
{
    no warnings 'uninitialized';
    $caller_subname = (caller 0)[3];
    ((caller 0)[3] eq '(eval)') ? 1 : main;
}
1;
SCRIPT
close $fh or die "close $path: $!";

require $path;
is($Issue2564::Required::caller_subname, '(eval)', 'caller identifies the require compilation frame as (eval)');
is($Issue2564::Required::main_calls, 0, 'requiring a script with an eval-frame guard does not invoke main');
