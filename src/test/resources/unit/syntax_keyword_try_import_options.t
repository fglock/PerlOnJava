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

    {
        use Syntax::Keyword::Try '-no_finally';
        my $no_finally = eval q{ try { 123 } finally { 456 } };
        ok(!defined $no_finally, '-no_finally rejects a finally clause in eval');
        like($@, qr/^finally \x7B\x7D is not permitted here /,
            '-no_finally reports the unsupported clause in eval');
    }

    {
        use Syntax::Keyword::Try '-require_var';
        my $require_var = eval q{ try { 123 } catch { 456 } };
        ok(!defined $require_var, '-require_var rejects a catch without a variable in eval');
        like($@, qr/^Expected \(VAR\) for catch /,
            '-require_var reports the missing catch variable in eval');
    }

    done_testing();
    1;
};
die $@ unless $compiled;
