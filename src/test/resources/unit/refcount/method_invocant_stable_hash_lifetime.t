use strict;
use warnings;
use Test::More;

# A method that only reads literal hash fields and adds or divides by an
# integer argument may be dispatched without a separate invocant hold. Its
# invocant must still live exactly as long as its Perl owners.

my @log;

package StableHashCounter;
sub new { my ($class, %args) = @_; return bless { %args }, $class }
sub add { my ($self, $value) = @_; return $self->{value} + $value }
sub div { my ($self, $value) = @_; return $self->{value} / $value }
sub DESTROY { push @log, "destroy:$_[0]{value}" }

package main;

{
    my $object = StableHashCounter->new(value => 40);
    my $sum = 0;
    $sum = $object->add($_) for 1 .. 3;
    is($sum, 43, 'repeated literal-field method calls return the field sum');
    is(scalar(@log), 0, 'invocant stays alive across repeated calls');
}
is_deeply(\@log, ['destroy:40'], 'invocant is destroyed once at scope exit');

@log = ();
is(StableHashCounter->new(value => 2)->add(3), 5,
    'temporary invocant returns the correct result');
is_deeply(\@log, ['destroy:2'], 'temporary invocant is destroyed after the statement');

@log = ();
our $global = StableHashCounter->new(value => 8);
is($global->add(1), 9, 'package-variable invocant returns the correct result');
is(scalar(@log), 0, 'package-variable invocant stays alive after the call');
undef $global;
is_deeply(\@log, ['destroy:8'], 'package-variable invocant destroyed when cleared');

@log = ();
{
    my $object = StableHashCounter->new(value => 7);
    is($object->div(7), 1, 'division without error returns the quotient');
}
is_deeply(\@log, ['destroy:7'], 'invocant destroyed after a division call');

done_testing();
