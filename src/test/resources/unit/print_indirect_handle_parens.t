use strict;
use warnings;
use feature 'say';
use Test::More;

my $out = '';
open my $fh, '>', \$out or die $!;
print {$fh} ("a"), "b\n";
is($out, "ab\n", 'print {$fh} ("a"), "b\\n" includes trailing argument');

$out = '';
seek $fh, 0, 0;
print $fh ("a"), "b\n";
is($out, "ab\n", 'print $fh ("a"), "b\\n" includes trailing argument');

$out = '';
seek $fh, 0, 0;
say {$fh} ("a"), "b";
is($out, "ab\n", 'say {$fh} ("a"), "b" includes trailing argument');

$out = '';
seek $fh, 0, 0;
say $fh ("a"), "b";
is($out, "ab\n", 'say $fh ("a"), "b" includes trailing argument');

$out = '';
seek $fh, 0, 0;
printf {$fh} ("%s"), "b\n";
is($out, "b\n", 'printf {$fh} ("%s"), "b\\n" includes format argument');

$out = '';
seek $fh, 0, 0;
printf $fh ("%s"), "b\n";
is($out, "b\n", 'printf $fh ("%s"), "b\\n" includes format argument');

# Control case without indirect filehandle: "looks like a function" rule applies
{
    $out = '';
    seek $fh, 0, 0;
    local *STDOUT = $fh;
    my $second = eval 'print ("a"), "b\n"';
    is($@, '', 'control print ("a"), "b\\n" compiles');
    is($out, 'a', 'control print ("a"), "b\\n" only prints "a"');
    is($second, "b\n", 'control print ("a"), "b\\n" evaluates "b\\n" outside print');
}

done_testing();
