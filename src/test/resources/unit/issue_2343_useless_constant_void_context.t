use strict;
use warnings;
use Test::More;

my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    eval q{
        use warnings;
        42;
        1;
    };
    die $@ if $@;
}

is(scalar @warnings, 1, 'void-context constant emits one warning');
like($warnings[0], qr/Useless use of a constant \(42\) in void context/,
    'warning identifies the useless constant');
like($warnings[0], qr/at \(eval \d+\) line 3\./,
    'warning identifies the eval source line of the constant');

for my $ending (
    [ '=pod\nmodule documentation\n=cut\n', 'POD' ],
    [ '# module metadata\n__END__\n', '__END__ after comment' ],
    [ 'sub module_marker {}', 'named sub declaration' ],
) {
    my @module_warnings;
    local $SIG{__WARN__} = sub { push @module_warnings, @_ };
    my $value = eval "use warnings;\n1;\n$ending->[0]";
    die $@ if $@;
    is($value, 1, "final module value before $ending->[1] is preserved");
    is_deeply(\@module_warnings, [], "final module value before $ending->[1] is not warned");
}

done_testing();
