BEGIN { print "1..5\n" }
BEGIN { $^H &= ~0x00020000 }

my ($check_hints, $check_has_hint, $runtime_hints, $runtime_has_hint);
our $eval_hints;

{
    BEGIN {
        $^H |= 0x04020000;
        $^H{unit_test_hint} = 'outer';
    }

    {
        BEGIN {
            $^H |= 0x00020000;
            $^H{unit_test_hint} = 'inner';
        }
    }

    BEGIN { $^H{unit_test_hint} = 'outer'; }

    CHECK {
        $check_hints = $^H & 0x00020000;
        $check_has_hint = exists $^H{unit_test_hint};
    }

    $runtime_hints = $^H & 0x00020000;
    $runtime_has_hint = exists $^H{unit_test_hint};
    eval q{ BEGIN { $main::eval_hints = $^H & 0x00020000; } };
}

sub report_result {
    my ($passed, $description) = @_;
    our $test_no;
    $test_no++;
    print $passed ? "ok $test_no - $description\n" : "not ok $test_no - $description\n";
}

report_result($check_hints == 0,
    'compile-time hint bit is restored after its lexical block');
report_result(!$check_has_hint,
    'compile-time hint hash is restored after its lexical block');
report_result($runtime_hints == 0,
    'runtime hint bit is restored after its lexical block');
report_result(!$runtime_has_hint,
    'runtime hint hash is empty after compilation');
report_result($eval_hints == 0x00020000,
    'string eval localizes its compile-time hint hash');
