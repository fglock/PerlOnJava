use strict;
use warnings;
use Test::More;

sub compile_source {
    my ($source) = @_;
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    my $code = eval $source;
    my $error = $@;
    return ($code, $error, join('', @warnings));
}

my ($routine, $error, $warnings) = compile_source(q{
    sub { my @items = ('red', 'green'); return (@items[0]); }
});
is($error, '', 'the one-element array slice compiles');
like($warnings, qr/Scalar value \@items\[0\] better written as \$items\[0\]/,
    'the redundant slice warns at compile time');
is_deeply([$routine->()], ['red'], 'the compiler still preserves list slice behavior');

(undef, $error, $warnings) = compile_source(q{
    no warnings 'syntax'; sub { my @items = ('red', 'green'); return (@items[0]); }
});
is($error, '', 'syntax warnings may be disabled lexically');
is($warnings, '', 'disabled syntax warning is absent');

(undef, $error, $warnings) = compile_source(q{
    use warnings FATAL => 'syntax'; sub { my @items = ('red', 'green'); return (@items[0]); }
});
like($error, qr/Scalar value \@items\[0\] better written as \$items\[0\]/,
    'fatal syntax warnings reject the redundant slice at compilation');

(undef, $error, $warnings) = compile_source(q{
    sub { my @items = ('red', 'green'); return (@items[0, 1]); }
});
is($warnings, '', 'a multi-element slice does not warn');

(undef, $error, $warnings) = compile_source(q{
    sub { my %items = (red => 'warm'); return (@items{red}); }
});
like($warnings, qr/Scalar value \@items\{"red"\} better written as \$items\{"red"\}/,
    'a one-element named hash slice uses the same syntax warning');

(undef, $error, $warnings) = compile_source(q{
    sub { my @items = ('red', 'green'); my $position = 0; return (@items[$position]); }
});
like($warnings, qr/Scalar value \@items\[\.\.\.\] better written as \$items\[\.\.\.\]/,
    'a scalar index warns without evaluating it');

(undef, $error, $warnings) = compile_source(q{
    sub { my @items = ('red', 'green'); (@items[0],) = 'blue'; return (@items[(0)]); }
});
is($error, '', 'assigning a slice and explicitly grouping one index both compile');
is($warnings, '', 'a whole-slice assignment and explicit list syntax do not warn');

done_testing;
