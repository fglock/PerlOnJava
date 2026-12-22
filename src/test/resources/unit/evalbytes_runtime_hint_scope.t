BEGIN { print "1..3\n" }

our ($compile_hint, $runtime_hint, $runtime_bareword);
BEGIN { *main::evalbytes_alias = \&CORE::evalbytes; }
BEGIN { $^H{evalbytes_scope} = 'compile-time'; }
$^H{evalbytes_scope} = 'runtime';

&evalbytes_alias(q{
    BEGIN { $main::compile_hint = $^H{evalbytes_scope}; }
    $main::runtime_hint = $^H{evalbytes_scope};
});

require strict;
strict->import;
&evalbytes_alias('$main::runtime_bareword = evalbytes_bareword;');

sub report_result {
    my ($passed, $description) = @_;
    our $test_no;
    $test_no++;
    print $passed ? "ok $test_no - $description\n" : "not ok $test_no - $description\n";
}

report_result($compile_hint eq 'compile-time',
    'evalbytes BEGIN inherits compile-time hints');
report_result($runtime_hint eq 'runtime',
    'evalbytes body observes runtime caller hints');
report_result($runtime_bareword eq 'evalbytes_bareword',
    'evalbytes ignores runtime-only strict imports');
