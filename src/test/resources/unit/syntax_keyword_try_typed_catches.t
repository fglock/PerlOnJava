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
    use Syntax::Keyword::Try qw(try :experimental(typed));

    sub typed_catch_result {
        my ($exception) = @_;
        try {
            die $exception if $exception;
            'success';
        }
        catch ($error isa Test::CatchTypes::X) {
            return "object: @$error";
        }
        catch ($error =~ m/^Cannot /) {
            chomp $error;
            return "matched: $error";
        }
        catch ($error) {
            return "default: $error";
        }
    }

    is(typed_catch_result(0), 'success', 'typed catch leaves normal completion alone');
    is(typed_catch_result(bless [45], 'Test::CatchTypes::X'),
        'object: 45', 'isa catch selects the matching exception class');
    is(typed_catch_result("Cannot do X\n"), 'matched: Cannot do X',
        'regex catch selects the matching exception text');
    is(typed_catch_result("failure\n"), "default: failure\n",
        'final catch handles values rejected by earlier filters');

    sub typed_catch_fallthrough {
        my ($exception) = @_;
        try { die $exception }
        catch ($error isa Test::CatchTypes::X) { return "object: @$error" }
    }

    my $propagated = eval { typed_catch_fallthrough("Oopsie\n"); 1 };
    ok(!$propagated, 'an unmatched typed catch propagates the exception');
    is($@, "Oopsie\n", 'typed catch fallthrough preserves the exception value');

    my @finally_events;
    sub typed_catch_finally {
        my ($exception) = @_;
        my $caught;
        try { die $exception }
        catch ($error isa Test::CatchTypes::X) { $caught = 'typed' }
        finally { push @finally_events, 'finally' }
        return $caught;
    }

    is(typed_catch_finally(bless [], 'Test::CatchTypes::X'), 'typed',
        'typed catch runs before finally');
    is_deeply(\@finally_events, ['finally'], 'finally runs after a matching typed catch');
    my $finally_propagated = eval { typed_catch_finally("FinallyOops\n"); 1 };
    ok(!$finally_propagated, 'an unmatched typed catch propagates after finally');
    is($@, "FinallyOops\n", 'finally does not change the unmatched exception value');
    is_deeply(\@finally_events, ['finally', 'finally'],
        'finally runs before an unmatched exception is rethrown');
    done_testing();
    1;
};
die $@ unless $compiled;
