use strict;
use warnings;
use Test::More;
use sigtrap ();

{
    local %SIG = %SIG;
    sigtrap->import(qw(die normal-signals error-signals));
    for my $sig (qw(HUP INT PIPE TERM)) {
        next unless exists $SIG{$sig};
        is(ref $SIG{$sig}, 'CODE', "normal-signal $sig has CODE handler");
    }
    for my $sig (qw(ABRT BUS EMT FPE ILL QUIT SEGV SYS TRAP)) {
        next unless exists $SIG{$sig};
        is(ref $SIG{$sig}, 'CODE', "error-signal $sig has CODE handler");
    }
}

{
    local %SIG = %SIG;
    sigtrap->import();
    for my $sig (qw(ABRT BUS EMT FPE ILL PIPE QUIT SEGV SYS TERM TRAP)) {
        next unless exists $SIG{$sig};
        is(ref $SIG{$sig}, 'CODE', "default old-interface-signals sets $sig");
    }
}

{
    local %SIG = %SIG;
    if (exists $SIG{USR1}) {
        sigtrap->import(qw(die USR1));
        is(ref $SIG{USR1}, 'CODE', 'die handler installed for USR1');
        eval { $SIG{USR1}->('USR1') };
        like($@, qr/Caught a SIGUSR1/, 'die handler croaks with signal name');
    } else {
        pass('USR1 not in %SIG on this platform');
        pass('USR1 die handler skipped');
    }
}

{
    local %SIG = %SIG;
    if (exists $SIG{USR1} && exists $SIG{USR2}) {
        my $called = 0;
        my $custom = sub { $called++; };
        $SIG{USR1} = sub { };
        $SIG{USR2} = 'DEFAULT';
        sigtrap->import('handler', $custom, 'untrapped', 'USR1', 'USR2');
        isnt($SIG{USR1}, $custom, 'untrapped preserves existing handler');
        is($SIG{USR2}, $custom, 'untrapped installs handler on DEFAULT');

        sigtrap->import('handler', $custom, 'any', 'USR1');
        is($SIG{USR1}, $custom, 'any overwrites existing handler');

        $SIG{USR1}->('USR1');
        is($called, 1, 'custom handler was called');
    } else {
        pass('USR1/USR2 not in %SIG on this platform') for 1..4;
    }
}

{
    local %SIG = %SIG;
    our $named_called = 0;
    sub test_named_handler { $named_called++ }
    if (exists $SIG{USR1}) {
        sigtrap->import('handler', 'test_named_handler', 'USR1');
        is($SIG{USR1}, 'main::test_named_handler', 'named handler qualified with caller package');
        sigtrap->import('handler', 'IGNORE', 'USR1');
        is($SIG{USR1}, 'IGNORE', 'IGNORE handler accepted');
        sigtrap->import('handler', 'DEFAULT', 'USR1');
        is($SIG{USR1}, 'DEFAULT', 'DEFAULT handler accepted');
    } else {
        pass('USR1 not in %SIG on this platform') for 1..3;
    }
}

{
    local %SIG = %SIG;
    if (exists $SIG{USR1}) {
        sigtrap->import(qw(stack-trace USR1));
        is($SIG{USR1}, \&sigtrap::handler_traceback, 'stack-trace installs handler_traceback');
    } else {
        pass('USR1 not in %SIG on this platform');
    }
}

{
    local %SIG = %SIG;
    eval { sigtrap->import('1.00', 'USR1') };
    is($@, '', 'version check 1.00 succeeds');
    eval { sigtrap->import('999.00') };
    like($@, qr/sigtrap\.pm version 999\.00 required/, 'excessive version check croaks');
    eval { sigtrap->import('not-a-valid-sigtrap-option') };
    like($@, qr/Unrecognized argument/, 'unrecognized argument croaks');
    eval { sigtrap->import('handler') };
    like($@, qr/No argument specified after 'handler'/, 'missing handler argument croaks');
}

done_testing();
