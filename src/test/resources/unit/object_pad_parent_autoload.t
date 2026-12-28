use strict;
use warnings;
use Test::More;
use lib 'src/test/resources/unit/lib';

my $loaded = eval q{
    use Object::Pad;
    class ClassChildAutoload::Available :isa(ClassParentAutoload::Available) {}
    1;
};
if (!$loaded && $@ =~ /Can't locate Object\/Pad\.pm/) {
    plan skip_all => 'Object::Pad is not installed in system Perl';
}
die $@ unless $loaded;

is(ClassChildAutoload::Available->new->marker, 42,
    ':isa loads an available parent from another namespace');
ok($INC{'ClassParentAutoload/Available.pm'}, 'parent is loaded through require');

my $missing = eval q{
    use Object::Pad;
    class ClassChildAutoload::Missing :isa(ClassParentAutoload::Missing) {}
    1;
};
ok(!$missing, ':isa rejects a missing parent');
like($@, qr/Can't locate ClassParentAutoload\/Missing\.pm in \@INC/,
    'missing parent has the normal require diagnostic');

done_testing();
