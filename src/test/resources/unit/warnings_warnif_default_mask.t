#!./perl -w
use strict;
use Test::More;

{
    package DefaultWarnFixture;
    use warnings;
    sub TIEARRAY { return bless {}, $_[0] }
    sub SPLICE {
        warnings::warnif('uninitialized', 'undefined warning');
        warnings::warnif('misc', 'misc warning');
        return;
    }
}

sub capture_warnings (&) {
    my ($code) = @_;
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, shift };
    $code->();
    s/ at .*//s for @warnings;
    return \@warnings;
}

my @tied;
my $object = tie @tied, 'DefaultWarnFixture';
my @both = ('undefined warning', 'misc warning');

is_deeply(capture_warnings { $object->SPLICE }, \@both,
    'warnif inherits the global flag when a call has no lexical warnings pragma');
is_deeply(capture_warnings { splice @tied, 0, 0 }, \@both,
    'the same global flag applies in a tied splice callback');

{
    no warnings;
    is_deeply(capture_warnings { $object->SPLICE }, [],
        'an explicit lexical suppression overrides the global flag');
    is_deeply(capture_warnings { splice @tied, 0, 0 }, [],
        'a tied callback respects explicit lexical suppression');
}

{
    no warnings 'misc';
    is_deeply(capture_warnings { $object->SPLICE }, ['undefined warning'],
        'suppressing one category preserves other global warnings');
}

{
    use warnings;
    is_deeply(capture_warnings { $object->SPLICE }, \@both,
        'lexically enabling both categories still emits both warnings');
}

{
    local $^W = 0;
    is_deeply(capture_warnings { $object->SPLICE }, [],
        'localizing the global flag off suppresses implicit warnings');
}

undef $object;
untie @tied;
done_testing;
