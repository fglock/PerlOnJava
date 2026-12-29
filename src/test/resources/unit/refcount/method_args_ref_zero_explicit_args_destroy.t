use strict;
use warnings;
use Test::More;

my @log;

package TieAudit;
use Tie::Hash;
use base qw(Tie::StdHash);
sub TIEHASH { push @log, 'TIEHASH'; $_[0]->SUPER::TIEHASH }
sub FETCH   { push @log, "FETCH:$_[1]"; $_[0]->SUPER::FETCH($_[1]) }
sub STORE   { push @log, "STORE:$_[1]"; $_[0]->SUPER::STORE($_[1], $_[2]) }
sub DESTROY { push @log, 'TIE_DESTROY' }

package GuardedObj;
sub new { bless { id => $_[1] }, $_[0] }
sub take_args_ref {
    my $args_ref = \@_;
    return $args_ref->[0]{id};
}
sub return_args_ref {
    my $args_ref = \@_;
    return $args_ref;
}
sub DESTROY { push @log, "OBJ_DESTROY:$_[0]{id}" }

package HolderObj;
sub new { bless {}, $_[0] }
sub init_tie {
    my ($self) = @_;
    tie %{$self->{h}}, 'TieAudit';
    $self->{h}{a} = 1;
}
sub copy_hash {
    my $args_ref = \@_;
    return +{%{$_[0]->{h}}};
}

package main;

{
    @log = ();
    my $obj = GuardedObj->new('direct');
    is($obj->take_args_ref, 'direct', '0-arg method taking \\@_ returns expected field');
    is_deeply(\@log, [], 'invocant not destroyed when local \\@_ ref goes out of scope');
}
is_deeply(\@log, ['OBJ_DESTROY:direct'], 'invocant destroyed at lexical scope exit');

{
    @log = ();
    my $obj = GuardedObj->new('dynamic');
    my $meth = 'take_args_ref';
    is($obj->$meth(), 'dynamic', 'dynamic 0-arg method taking \\@_ returns expected field');
    is_deeply(\@log, [], 'invocant not destroyed after dynamic 0-arg method taking \\@_');
}
is_deeply(\@log, ['OBJ_DESTROY:dynamic'], 'dynamic invocant destroyed at lexical scope exit');

{
    @log = ();
    my $escaped;
    {
        my $obj = GuardedObj->new('escaped');
        $escaped = $obj->return_args_ref;
        is($escaped->[0]{id}, 'escaped', 'escaped \\@_ ref sees invocant');
    }
    is_deeply(\@log, [], 'escaped \\@_ ref keeps invocant alive after lexical owner exits');
    undef $escaped;
    is_deeply(\@log, ['OBJ_DESTROY:escaped'], 'invocant destroyed once escaped \\@_ ref is cleared');
}

{
    @log = ();
    {
        my $holder = HolderObj->new;
        $holder->init_tie;
        my $copy = $holder->copy_hash;
        is($copy->{a}, 1, 'copied tied hash has expected value');
        is_deeply(\@log, ['TIEHASH', 'STORE:a', 'FETCH:a'],
            'tied hash handler not destroyed when 0-arg method taking \\@_ returns');
    }
    is_deeply(\@log, ['TIEHASH', 'STORE:a', 'FETCH:a', 'TIE_DESTROY'],
        'tied hash handler destroyed when holder goes out of scope');
}

done_testing();
