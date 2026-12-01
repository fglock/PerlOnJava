use strict;
use warnings;
use Test::More;

sub _autovivification_noop { }
sub _autovivification_set_arg { $_[0] = 1 }
sub _autovivification_caller_strict_refs {
    return (caller 0)[8] & (eval { strict::bits('refs') } || 0);
}

{
    my $eval_hints = eval q{ _autovivification_caller_strict_refs() };
    ok $eval_hints, 'caller reports strict refs from eval-string source';

    my $eval_hints_without_refs = eval q{
        no strict 'refs';
        _autovivification_caller_strict_refs()
    };
    ok !$eval_hints_without_refs,
        'caller reports disabled strict refs from eval-string source';
}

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
    no autovivification qw<exists>;
    my $value;
    ok !exists($value->{outer}->{inner}), 'nested exists on an undefined hash reference';
    ok !defined($value), 'nested exists does not vivify the base';
}

{
    no autovivification qw<exists>;
    my %value;
    ok !exists($value{outer}->{inner}), 'nested exists suppression avoids a direct hash slot';
    is_deeply \%value, {}, 'suppressed nested exists leaves the direct hash empty';
}

{
    no autovivification qw<strict exists>;
    my $value = { outer => { inner => 1 } };
    ok exists($value->{outer}->{inner}), 'strict exists permits an existing nested path';
}

{
    no autovivification qw<delete>;
    my $value;
    is delete($value->{missing}), undef, 'delete from an undefined hash reference';
    ok !defined($value), 'delete does not vivify the base';
}

{
    no autovivification qw<delete>;
    my $value;
    delete $value->{outer}->{inner};
    ok !defined($value), 'nested delete suppression leaves the base undefined';
}

{
    no autovivification qw<delete>;
    my %value;
    delete $value{outer}->{inner};
    is_deeply \%value, {}, 'suppressed nested delete leaves the direct hash empty';
}

{
    no autovivification qw<strict delete>;
    my $value = { outer => { inner => 1 } };
    is delete($value->{outer}->{inner}), 1, 'strict delete permits an existing nested path';
}

{
    no autovivification qw<fetch>;
    my $value;
    delete $value->{outer}->{inner};
    is_deeply $value, { outer => {} }, 'nested delete does not use fetch suppression';
}

{
    no autovivification qw<fetch>;
    my $value;
    my $fetched = $value->[0];
    is $fetched, undef, 'fetch from an undefined array reference';
    ok !defined($value), 'array fetch does not vivify the base';
}

{
    no autovivification qw<fetch>;
    my $value;
    my @fetched = @$value{'a', 'b'};
    is scalar(@fetched), 2, 'hash slice fetch returns one value per key';
    ok !defined($value), 'hash slice fetch does not vivify the base';
}

{
    no autovivification qw<store>;
    my $value;
    my $ok = eval { @$value{'a', 'b'} = (1, 2); 1 };
    ok !$ok, 'store through an undefined hash slice is rejected';
    like $@, qr/Can't vivify reference/, 'hash slice store reports the violation';
    ok !defined($value), 'rejected hash slice store leaves the base undefined';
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
    my $value;
    my $ok = eval { my @entries = %$value; 1 };
    ok !$ok, 'strict hash dereference rejects an undefined value';
    like $@, qr/Can't use an undefined value as a HASH reference/,
        'strict hash dereference reports the reference type';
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
    no autovivification qw<store>;
    my %value;
    my $ok = eval '$value{outer}->{inner} = 1; 1';
    ok !$ok, 'store through a missing nested hash entry is rejected';
    is_deeply \%value, {}, 'rejected nested store leaves the hash unchanged';
}

{
    no autovivification qw<fetch>;
    my $value;
    $value->{stored} = 1;
    is_deeply $value, { stored => 1 }, 'store still vivifies when fetch vivification is disabled';
}

{
    no autovivification qw<fetch>;
    my $value;
    _autovivification_noop($value->{slot});
    ok ref($value) eq 'HASH', 'passing a hash element by alias vivifies its base';
    ok !exists($value->{slot}), 'read-only alias does not create the hash element';
}

{
    no autovivification qw<fetch>;
    my $value;
    _autovivification_set_arg($value->{slot});
    is_deeply $value, { slot => 1 }, 'mutating alias stores through fetch suppression';
}

{
    my $value;
    1 for $value->{slot};
    is_deeply $value, { slot => undef }, 'foreach source vivifies its hash slot';
}

{
    my %value;
    1 for $value{slot};
    is_deeply \%value, { slot => undef }, 'foreach source materializes a direct hash slot';
}

{
    no autovivification qw<store>;
    my $value;
    my $ok = eval { 1 for $value->{slot}; 1 };
    ok !$ok, 'store suppression rejects a foreach lvalue source';
    like $@, qr/Can't vivify reference/, 'foreach lvalue reports the store violation';
    ok !defined($value), 'rejected foreach lvalue leaves the base undefined';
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
