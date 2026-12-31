use strict;
use warnings;
use Test::More;

{
    package InlineIndirectParent;
    sub new {
        my ($class) = @_;
        die "reentered parent constructor with $class" if $class ne __PACKAGE__;
        my $subclass = $class . '::Numeric';
        return (new $subclass);
    }

    package InlineIndirectParent::Numeric;
    our @ISA = ('InlineIndirectParent');
    sub new { return bless {}, shift }
}

my $object = eval { InlineIndirectParent->new };
is(ref($object), 'InlineIndirectParent::Numeric', 'indirect new dispatches to the computed class')
    or diag $@;

{
    package InlineIndirectForward;
    sub dispatch;
    sub dispatch {
        my ($argument) = @_;
        return 'direct sub' unless ref($argument);
        my $next = $$argument;
        return dispatch $next;
    }
}

my $target = 'the next argument';
is(InlineIndirectForward::dispatch(\$target), 'direct sub',
    'a preceding forward declaration retains recursive function dispatch');

sub recursive_count {
    my ($depth) = @_;
    return $depth ? 1 + recursive_count($depth - 1) : 0;
}
is(recursive_count(3), 3, 'an explicit parenthesized recursive call stays direct');

done_testing();
