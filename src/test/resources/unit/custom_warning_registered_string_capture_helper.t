use strict;
use warnings;
use Test::More;
use Test2::Tools::Warnings ();

{
    package Neo4j::Types;
    use warnings::register;

    sub emit_warning {
        warnings::warnif('Neo4j::Types', 'registered Neo4j::Types warning');
    }
}

my $enabled = Test2::Tools::Warnings::warnings {
    Neo4j::Types::emit_warning();
};
is(scalar @$enabled, 1, 'registered string category reaches the capture helper');
like($enabled->[0] // '', qr/^registered Neo4j::Types warning/,
    'enabled warning keeps its payload');

my $suppressed = Test2::Tools::Warnings::warnings {
    no warnings 'Neo4j::Types';
    Neo4j::Types::emit_warning();
};
is_deeply($suppressed, [],
    'registered string category suppression works through the capture helper');

done_testing();
