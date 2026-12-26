use strict;
use warnings;
use Test::More;

{
    package Issue2301::Base;
    use fields qw(foo);
}
{
    package Issue2301::Child;
    use base qw(Issue2301::Base);
    use fields qw(bar);
}

ok(Issue2301::Child->isa('Issue2301::Base'), 'base establishes ISA');
is_deeply(
    [sort keys %Issue2301::Child::FIELDS],
    [qw(bar foo)],
    'child fields include inherited and declared fields',
);
is($Issue2301::Child::FIELDS{foo}, 1, 'inherited field retains its slot');
is($fields::attr{'Issue2301::Child'}[1], 5, 'inherited public field retains inherited attributes');
ok(base->can('inherit_fields'), 'base exposes inherit_fields');
fields::inherit('Issue2301::Manual', 'Issue2301::Base');
my $manual_fields;
{
    no strict 'refs';
    $manual_fields = \%{'Issue2301::Manual::FIELDS'};
}
is($manual_fields->{foo}, 1, 'fields::inherit copies inherited field slot');

my $object = bless { foo => 'parent', bar => 'child' }, 'Issue2301::Child';
is($object->{foo}, 'parent', 'inherited field can be read');
is($object->{bar}, 'child', 'child field can be read');

done_testing();
