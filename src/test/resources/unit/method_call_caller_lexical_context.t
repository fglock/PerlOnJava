use strict;
use warnings;
use Test::More;

# A method called repeatedly from the same call site must see that call
# site's lexical context through caller(): the %^H hint hash, the warning
# bits used by warnings::enabled, and $^H. Statements after a nested block
# in a foreach body must see the enclosing scope again.

BEGIN {
    package HintProbe;
    $INC{'HintProbe.pm'} = __FILE__;
    sub import   { $^H{'HintProbe/on'} = 1 }
    sub unimport { delete $^H{'HintProbe/on'} }
    sub on       { my $h = (caller 0)[10] || {}; return $h->{'HintProbe/on'} ? 1 : 0 }
    sub warns    {
        my $bits = (caller 0)[9];
        return defined $bits && ($bits & $warnings::Bits{void}) =~ /[^\0]/ ? 1 : 0;
    }
    sub strict_refs { return ((caller 0)[8] & 0x2) ? 1 : 0 }
    sub new      { return bless {}, shift }
}

my $obj = HintProbe->new;

is($obj->on . HintProbe->on, '00', 'no hint outside the lexical scope');
{
    use HintProbe;
    is($obj->on . HintProbe->on, '11', 'object and class method calls see the block hint');
}
is($obj->on . HintProbe->on, '00', 'hint does not leak after the block');

{
    my @seen;
    for my $i (1 .. 3) {
        my $s = $obj->on . HintProbe->on;
        {
            use HintProbe;
            $s .= ':' . $obj->on . HintProbe->on;
        }
        $s .= ':' . $obj->on . HintProbe->on;
        push @seen, $s;
    }
    is_deeply(\@seen, ['00:11:00', '00:11:00', '00:11:00'],
        'warm call sites in a foreach body see their own scope');
}

{
    my @seen;
    my $i = 0;
    while ($i++ < 2) {
        my $s = $obj->on;
        { use HintProbe; $s .= $obj->on }
        $s .= $obj->on;
        push @seen, $s;
    }
    is_deeply(\@seen, ['010', '010'], 'while body restores the hint after a block');
}

{
    my @seen;
    for my $i (1 .. 2) {
        { use HintProbe; 1 }
        push @seen, HintProbe::on('HintProbe');
    }
    is_deeply(\@seen, [0, 0], 'plain sub call after a nested block in foreach');
}

{
    my @seen;
    for my $i (1 .. 2) {
        push @seen, $obj->warns . HintProbe->warns;
        {
            no warnings 'void';
            push @seen, $obj->warns . HintProbe->warns;
        }
        push @seen, $obj->warns . HintProbe->warns;
    }
    is_deeply(\@seen, [qw(11 00 11 11 00 11)],
        'caller()[9] in a cached method has the call site warning bits');
}

{
    my @seen;
    for my $i (1 .. 2) {
        push @seen, $obj->strict_refs;
        {
            no strict 'refs';
            push @seen, $obj->strict_refs;
        }
        push @seen, $obj->strict_refs;
    }
    is_deeply(\@seen, [1, 0, 1, 1, 0, 1], 'caller()[8] strict bits at a warm call site');
}

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    for my $i (1 .. 2) {
        { no warnings 'uninitialized'; my $u; my $x = $u + 1 }
        my $u;
        my $y = $u + 1;
    }
    is(scalar(grep { /uninitialized/ } @warnings), 2,
        'warnings re-enabled after a nested no-warnings block in foreach');
}

done_testing();
