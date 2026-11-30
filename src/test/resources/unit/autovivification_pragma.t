use strict;
use warnings;
use Test::More;

{
    no autovivification qw<fetch>;
    my $value;
    my $fetched = $value->{missing};
    is $fetched, undef, 'fetch from an undefined hash reference';
    ok !defined($value), 'fetch does not vivify the base';
}

{
    no autovivification qw<exists>;
    my $value;
    ok !exists($value->{missing}), 'exists on an undefined hash reference';
    ok !defined($value), 'exists does not vivify the base';
}

{
    no autovivification qw<delete>;
    my $value;
    is delete($value->{missing}), undef, 'delete from an undefined hash reference';
    ok !defined($value), 'delete does not vivify the base';
}

{
    no autovivification qw<fetch>;
    my $value;
    my $fetched = $value->[0];
    is $fetched, undef, 'fetch from an undefined array reference';
    ok !defined($value), 'array fetch does not vivify the base';
}

{
    no autovivification qw<exists>;
    my $value;
    ok !exists($value->[0]), 'exists on an undefined array reference';
    ok !defined($value), 'array exists does not vivify the base';
}

{
    no autovivification qw<delete>;
    my $value;
    is delete($value->[0]), undef, 'delete from an undefined array reference';
    ok !defined($value), 'array delete does not vivify the base';
}

{
    no autovivification qw<store>;
    my $value;
    my $ok = eval '$value->{missing} = 1; 1';
    ok !$ok, 'store through an undefined hash reference is rejected';
    like $@, qr/Can't vivify reference/, 'store reports the disabled vivification';
    ok !defined($value), 'rejected store leaves the base undefined';
}

{
    no autovivification qw<strict fetch>;
    my $value;
    my $ok = eval 'my $fetched = $value->{missing}; 1';
    ok !$ok, 'strict fetch rejects avoided vivification';
    like $@, qr/Reference vivification forbidden/, 'strict mode reports the violation';
    ok !defined($value), 'strict fetch leaves the base undefined';
}

{
    no autovivification qw<warn fetch>;
    my $value;
    my $warning = '';
    {
        local $SIG{__WARN__} = sub { $warning .= $_[0] };
        my $fetched = $value->{missing};
    }
    like $warning, qr/Reference was vivified/, 'warn mode reports avoided vivification';
    ok !defined($value), 'warn fetch leaves the base undefined';
}

{
    no autovivification qw<fetch>;
    my $outer;
    {
        use autovivification;
        my $inner;
        $inner->{created} = 1;
        ok defined($inner), 'use restores vivification in a nested scope';
    }
    my $fetched = $outer->{missing};
    ok !defined($outer), 'outer lexical setting is restored after nested scope';
}

done_testing;
