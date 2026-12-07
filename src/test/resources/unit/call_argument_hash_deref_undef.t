use strict;
use warnings;
use Test::More;

# Call arguments are lvalue context: a hash dereference of an undefined
# value passes an empty list instead of dying, as an rvalue dereference does.

sub count { scalar @_ }

my %args;
is eval { count(%{ $args{parameters} }) }, 0, 'f(%{ $hash{missing} }) passes no elements';
is $@, '', 'no error for an undefined element dereferenced in call arguments';

my $undef;
is eval { count(%$undef) }, 0, 'f(%$undef) passes no elements';
is $@, '', 'no error for an undefined scalar dereferenced in call arguments';

my $full = { a => 1, b => 2 };
is count(%$full), 4, 'f(%$ref) still passes key/value pairs';
is count(%$full, %{ { c => 3 } }), 6, 'several hash dereference arguments';

my $fresh;
my $rvalue = eval { my %copy = %$fresh; 1 };
ok !$rvalue, 'rvalue dereference of an undefined value still dies under strict refs';
like $@, qr/^Can't use an undefined value as a HASH reference/, 'rvalue error message';

done_testing;
