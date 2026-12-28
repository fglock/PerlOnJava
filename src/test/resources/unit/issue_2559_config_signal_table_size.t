use strict;
use warnings;
use Config;
use Test::More;

my @signal_names = split ' ', $Config{sig_name} // '';
my @signal_numbers = split ' ', $Config{sig_num} // '';
my $signal_size = $Config{sig_size} // 0;

ok($signal_size > 0, 'Config defines a positive signal table size');
is(scalar @signal_names, $signal_size, 'sig_name contains sig_size entries');
is(scalar @signal_numbers, $signal_size, 'sig_num contains sig_size entries');

if ($^O eq 'darwin') {
    is($signal_size, 33, 'Darwin signal table size matches Perl Config');
    is(join(' ', @signal_names),
        'ZERO HUP INT QUIT ILL TRAP ABRT EMT FPE KILL BUS SEGV SYS PIPE ALRM TERM URG STOP TSTP CONT CHLD TTIN TTOU IO XCPU XFSZ VTALRM PROF WINCH INFO USR1 USR2 IOT',
        'Darwin signal names match Perl Config');
    is(join(' ', @signal_numbers),
        '0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30 31 6',
        'Darwin signal numbers match Perl Config');
}

done_testing();
