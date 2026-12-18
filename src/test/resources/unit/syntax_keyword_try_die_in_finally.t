use strict;
use warnings;
use Test::More;
use Syntax::Keyword::Try;

my $warnings = '';
{
    local $SIG{__WARN__} = sub { $warnings .= $_[0] };

    eval {
        try {
            die "original exception";
        }
        finally {
            die "exception from finally";
        }
    };
}

like($@, qr/^original exception at /,
    'exception from try remains in $@ when finally also dies');
like($warnings, qr/exception from finally at /,
    'exception from finally is reported as a warning');

done_testing();
