use strict;
use warnings;
use Test::More;

my $program = q{
    sub report_frames {
        for (my $depth = 0; my @frame = caller $depth; ++$depth) {
            print "$frame[3]|", ($frame[4] // '<undef>'), "|$frame[1]|$frame[2]\n";
        }
    }

    my $label = 'entered handler';
    my $handler = sub {
        print "$label\n";
        report_frames();
    };
    $SIG{__DIE__} = bless $handler, 'LocalFatalHandler';

    my $case = shift;
    if ($case eq 'block') { eval { die "block error\n" }; }
    elsif ($case eq 'string') { eval 'die "string error\n"'; }
    else { die "ordinary error\n"; }
};

for my $case ('outside', 'block', 'string') {
    open my $output, '-|', $^X, '-e', $program, $case or die "start Perl: $!";
    my @frames = <$output>;
    my $exited = close $output;
    is($exited ? 1 : 0, $case eq 'outside' ? 0 : 1, "exit status for $case");
    is($frames[0], "entered handler\n", "the anonymous die handler runs in $case");
    like($frames[1], qr/^main::report_frames\|1\|/,
        "caller reports the named helper in $case");
    like($frames[2], qr/^main::__ANON__\|1\|/,
        "caller reports the anonymous die handler and its argument frame in $case");

    if ($case eq 'outside') {
        is(scalar @frames, 3, 'no eval frame exists for an uncaught die');
    } else {
        like($frames[3], qr/^\(eval\)\|0\|-e\|\d+$/,
            "the $case eval has a separate frame at the source call site");
        is(scalar @frames, 4, "the $case eval adds one frame");
        if ($case eq 'string') {
            like($frames[2], qr/\|\(eval \d+\)\|1$/,
                'the handler is called at the die inside the eval string');
        }
    }
}

done_testing;
