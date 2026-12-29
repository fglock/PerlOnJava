use strict;
use warnings;
use Test::More;

# A callee may take and drop a reference to an element of an escaped @_ while
# the escaping call frame is still active. The element cell stays owned by the
# escaped array, so retaining it when the frame ends must not fail.

our $stored;

sub inspect_cell {
    my ($unused, $args) = @_;
    my $ref = \($args->[0]);
    return ${$ref};
}

sub escape_args {
    my $holder = shift;
    $holder->{args} = \@_;
    return inspect_cell($holder, \@_);
}

{
    my $holder = {};
    is(eval { escape_args($holder, 'literal') }, 'literal',
        'reference to a temporary argument cell of an escaped @_');
    is($@, '', 'no error retaining the escaped temporary cell');
    is_deeply($holder->{args}, ['literal'], 'escaped array keeps the argument');
}

{
    my $holder = {};
    my @fields = ('', ' ', 'x', '');
    is(eval { escape_args($holder, @fields) }, '',
        'reference to an array-element argument cell of an escaped @_');
    is($@, '', 'no error retaining the escaped array-element cell');
    is_deeply($holder->{args}, \@fields, 'escaped array keeps the aliased elements');
}

{
    my $holder = {};
    my $name = 'a';
    is(eval { escape_args($holder, $name, 'b') }, 'a',
        'reference to a scalar-variable argument cell of an escaped @_');
    is($@, '', 'no error retaining the escaped scalar cell');
    is_deeply($holder->{args}, ['a', 'b'], 'escaped array keeps both arguments');
}

done_testing();
