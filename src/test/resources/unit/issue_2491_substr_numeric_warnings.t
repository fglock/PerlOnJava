use strict;
use warnings;
use Test::More;

my @warnings;
my $text = 'abc';
{
    use warnings 'numeric';
    no warnings 'substr';
    local $SIG{__WARN__} = sub { push @warnings, shift };
    my $offset = '1tail';
    my $length = 'no length';

    is(substr($text, $offset), 'bc', 'offset uses its leading numeric value');
    is(substr($text, 0, $length), '', 'a nonnumeric length is converted to zero');
}
is(scalar @warnings, 2, 'numeric warnings are independent of substr warnings');
like($warnings[0] // '', qr/Argument "1tail" isn't numeric in substr/,
    'nonnumeric offset warns');
like($warnings[1] // '', qr/Argument "no length" isn't numeric in substr/,
    'nonnumeric length warns');

{
    no warnings 'numeric';
    local $SIG{__WARN__} = sub { push @warnings, shift };
    my $offset = '1tail';
    is(substr($text, $offset), 'bc', 'with warnings disabled the numeric conversion still applies');
}
is(scalar @warnings, 2, 'no warnings numeric suppresses the warning');

done_testing;
