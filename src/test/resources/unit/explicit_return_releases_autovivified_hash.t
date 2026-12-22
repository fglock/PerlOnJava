use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

my $weak_related;
{
    my $row = Local::Row->new({ child => { value => 1 } });
    is($row->{_relationship_data}{child}{value}, 1,
        'returned row keeps its related data');

    $weak_related = $row->{_relationship_data};
    weaken($weak_related);
    undef $row;
}

ok(!defined($weak_related),
    'autovivified related hash is released with the returned row');

done_testing();

package Local::Row;

sub new {
    my ($class, $attrs) = @_;
    my $new = {};
    my $source = undef;
    my $source_handle = undef;
    my $column_relations = undef;
    my ($related, $inflated);
    my $key = 'child';
    my $info = undef;
    my $accessor = undef;
    my $related_object = $attrs->{$key};
    my $total = undef;
    my $objects = undef;

    $related->{$key} = $related_object;
    $new->{_relationship_data} = $related if $related;

    return bless $new, $class;
}
