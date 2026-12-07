use strict;
use warnings;
use Test::More tests => 2;

format UNOPENED_FORMAT_HANDLE =
unused output
.

my @warnings;
my $result;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    $result = write UNOPENED_FORMAT_HANDLE;
}

ok(defined($result) && !$result,
    'write on an unopened named handle returns false');
like(join('', @warnings), qr/write\(\) on unopened filehandle UNOPENED_FORMAT_HANDLE/,
    'write reports an unopened named handle');
