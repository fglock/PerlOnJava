use strict;
use warnings;
use Scalar::Util qw(refaddr);
use Test::More;
use Tie::Hash;

{
    package Fixture::FetchHash;
    our @ISA = ('Tie::StdHash');
    our @events;

    sub FETCH {
        push @events, "FETCH $_[1]";
        return $_[0]->SUPER::FETCH($_[1]);
    }
    sub STORE {
        push @events, "STORE $_[1]";
        return $_[0]->SUPER::STORE($_[1], $_[2]);
    }
}

{
    package Fixture::ArgumentCopy;
    sub read_list {
        my ($self, $value) = @_;
        return $value;
    }
    sub read_scalar {
        my $value = $_[1];
        return $value;
    }
    sub write_alias {
        $_[1] = 'updated';
        return;
    }
}

my $object = {};
tie my %store, 'Fixture::FetchHash';
$store{item} = $object;
my $hash = \%store;
my $reader = bless {}, 'Fixture::ArgumentCopy';

@Fixture::FetchHash::events = ();
is(refaddr($reader->read_list($hash->{item})), refaddr($object),
    'copying method arguments as a list fetches the tied hash value');
is_deeply(\@Fixture::FetchHash::events, ['FETCH item'], 'list assignment fetches once');

@Fixture::FetchHash::events = ();
is(refaddr($reader->read_scalar($hash->{item})), refaddr($object),
    'copying one method argument fetches the tied hash value');
is_deeply(\@Fixture::FetchHash::events, ['FETCH item'], 'scalar assignment fetches once');

@Fixture::FetchHash::events = ();
$reader->write_alias($hash->{item});
is_deeply(\@Fixture::FetchHash::events, ['STORE item'], 'assigning the alias keeps the tied store');
is($hash->{item}, 'updated', 'the change reaches the tied hash');

done_testing();
