use strict;
use warnings;
use Test::More tests => 3;

my $source = '42; 1';
my $result;
{
    local @INC = (sub {
        return unless $_[1] eq '/eval_do';
        open my $fh, '<', \$source or die "open scalar handle: $!";
        return $fh;
    }, @INC);
    local $^W;
    use warnings;
    my $warning_count;
    local $SIG{__WARN__} = sub { warn shift; ++$warning_count };

    $result = do '/eval_do';
    is($warning_count, undef, 'do does not propagate warning hints from the hook');
}

is($result, 1, 'do executes source returned by a scalar-backed @INC hook');
is($@, '', 'successful do leaves $@ empty');
