use strict;
use warnings;
use Test::More;

if (!eval { require Object::InsideOut; 1 }) {
    plan skip_all => 'Object::InsideOut is not installed';
}

my $ok = eval q{
    package Issue2086::Base;
    use Object::InsideOut;
    my %name :Field('Get' => 'get_name');

    package Issue2086::Child;
    use Object::InsideOut qw(Issue2086::Base);

    package main;
    my $object = Issue2086::Child->new();
    is(ref($object), 'Issue2086::Child', 'derived object is constructed');
    is($object->get_name(), undef, 'inherited read-only field accessor works');
    eval { $object->set_name('changed') };
    my $error = $@;

    is(ref($error), 'OIO::Method',
        'read-only accessor raises the generated Object::InsideOut method exception');
    is($error->error,
        'Can\'t locate object method "set_name" via package "Issue2086::Child"',
        'generated exception Fields method remains available through inheritance');
    1;
};
die $@ unless $ok;

done_testing();
