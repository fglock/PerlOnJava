use strict;
use warnings;
use Test::More tests => 4;

my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    my $depth = 0;
    my $recursive;
    $recursive = sub {
        return if ++$depth >= 110;
        $recursive->();
    };
    $recursive->();
}

like(join('', @warnings), qr/Deep recursion on anonymous subroutine/,
    'anonymous recursion warning uses Perl wording');

my ($ok, $fatal_error);
{
    use warnings FATAL => 'all';
    my $fatal_depth = 0;
    my $fatal_recursive;
    $fatal_recursive = sub {
        return if ++$fatal_depth >= 110;
        $fatal_recursive->();
    };
    $ok = eval { $fatal_recursive->(); 1 };
    $fatal_error = $@;
}
ok(!$ok, 'fatal recursion warning throws');
like($fatal_error, qr/Deep recursion on anonymous subroutine/,
    'fatal warning preserves anonymous recursion wording');
like($fatal_error, qr/at .* line \d+/, 'fatal warning includes a Perl source location');
