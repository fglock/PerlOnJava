use strict;
use warnings;
use Test::More;

BEGIN {
    if ($^X =~ /jperl-exec|jperl/i) {
        require './src/main/perl/lib/Syntax/Keyword/Try.pm';
        $INC{'Syntax/Keyword/Try.pm'} = 'src/main/perl/lib/Syntax/Keyword/Try.pm';
    } else {
        eval { require Syntax::Keyword::Try; 1 }
            or plan skip_all => 'Syntax::Keyword::Try is not installed';
    }
}

my $compiled = eval q{
    use Syntax::Keyword::Try qw(try);

    my @events;
    sub finally_only_return {
        try {
            push @events, 'try';
            return 27;
        }
        finally {
            push @events, 'finally';
        }
    }

    is(finally_only_return(), 27, 'finally-only try preserves return value');
    is_deeply(\@events, ['try', 'finally'], 'finally-only try runs finally after return');

    my $finally_error;
    my $ok = eval {
        try {
            die "finally-only failure\n";
        }
        finally {
            $finally_error = $@;
            push @events, 'exception-finally';
        }
        1;
    };

    ok(!$ok, 'finally-only try propagates the original exception');
    is($@, "finally-only failure\n", 'finally-only try preserves the exception value');
    is($finally_error, "finally-only failure\n", 'finally sees the active exception');
    is_deeply(\@events, ['try', 'finally', 'exception-finally'],
        'finally-only try runs finally after exception');
    done_testing();
    1;
};
die $@ unless $compiled;
