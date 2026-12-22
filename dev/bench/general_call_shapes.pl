package PerlOnJava::Bench::CallShapes;
use strict;
use warnings;

sub arg_implicit { $_[0] + 1 }
sub arg_explicit { return $_[0] + 1 }
sub literal { 18 }

{
    package PerlOnJava::Bench::General;
    sub new { my ($class, %args) = @_; return bless { %args }, $class }
    sub implicit { $_[0]->{value} }
    sub self { my ($self) = @_; return $self->{value} }
    sub add { my ($self, $value) = @_; return $self->{value} + $value }
    sub receiver { my ($self) = @_; return $self }
}

my $object = bless { value => 23 }, 'PerlOnJava::Bench::General';
my $argument = 1;
my $constant = 17;
my $closure = sub { $constant + 1 };

sub batch_implicit { my $result; for (1 .. 512) { $result = arg_implicit($argument) } return $result }
sub batch_explicit { my $result; for (1 .. 512) { $result = arg_explicit($argument) } return $result }
sub batch_literal { my $result; for (1 .. 512) { $result = literal() } return $result }
sub batch_closure { my $result; for (1 .. 512) { $result = $closure->() } return $result }
sub batch_get_implicit { my $result; for (1 .. 512) { $result = $object->implicit() } return $result }
sub batch_get_self { my $result; for (1 .. 512) { $result = $object->self() } return $result }
sub batch_add_lexical { my $result; for (1 .. 512) { $result = $object->add($argument) } return $result }
sub batch_add_literal { my $result; for (1 .. 512) { $result = $object->add(1) } return $result }
sub batch_add_unused { my $result; for (1 .. 512) { $result = $object->add($argument, 0) } return $result }
sub batch_return_self { my $result; for (1 .. 512) { $result = ref($object->receiver()) } return $result }
sub batch_object {
    my $result;
    for (1 .. 512) {
        my $value = PerlOnJava::Bench::General->new(value => 23);
        $result = $value->{value};
    }
    return $result;
}
sub batch_small_array {
    my $result;
    for (1 .. 512) {
        my @values = (1, 2, 3);
        push @values, $argument;
        $result = scalar @values;
    }
    return $result;
}

sub get_batch {
    my ($workload) = @_;
    my %batches = (
        call_lexical_implicit => \&batch_implicit,
        call_lexical_explicit => \&batch_explicit,
        call_literal => \&batch_literal,
        closure_constant => \&batch_closure,
        method_get_implicit => \&batch_get_implicit,
        method_get_self => \&batch_get_self,
        method_add_lexical => \&batch_add_lexical,
        method_add_literal => \&batch_add_literal,
        method_add_unused_arg => \&batch_add_unused,
        method_return_self => \&batch_return_self,
        object_construct_release => \&batch_object,
        small_array_construct_push => \&batch_small_array,
    );
    my %expected = (
        call_lexical_implicit => '2', call_lexical_explicit => '2',
        call_literal => '18', closure_constant => '18',
        method_get_implicit => '23', method_get_self => '23',
        method_add_lexical => '24', method_add_literal => '24',
        method_add_unused_arg => '24',
        method_return_self => 'PerlOnJava::Bench::General',
        object_construct_release => '23',
        small_array_construct_push => '4',
    );
    my %callees = (
        call_lexical_implicit => \&arg_implicit,
        call_lexical_explicit => \&arg_explicit,
        call_literal => \&literal,
        closure_constant => $closure,
        method_get_implicit => \&PerlOnJava::Bench::General::implicit,
        method_get_self => \&PerlOnJava::Bench::General::self,
        method_add_lexical => \&PerlOnJava::Bench::General::add,
        method_add_literal => \&PerlOnJava::Bench::General::add,
        method_add_unused_arg => \&PerlOnJava::Bench::General::add,
        method_return_self => \&PerlOnJava::Bench::General::receiver,
        object_construct_release => \&PerlOnJava::Bench::General::new,
    );
    return ($batches{$workload} || die("unknown workload: $workload\n"),
            $expected{$workload}, $callees{$workload});
}

1;
