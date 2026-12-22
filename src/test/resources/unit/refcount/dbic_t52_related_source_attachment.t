use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

# Keep the ResultSource attachment check at the DBIx related-resultset
# ownership handoff, before the next row access obscures where detachment began.
BEGIN {
    my $root = $ENV{DBIC_CLASS_TEST_ROOT};
    plan skip_all => 'set DBIC_CLASS_TEST_ROOT to a DBIx::Class checkout'
        unless defined($root) && -d "$root/t/lib" && -d "$root/lib";

    $ENV{DBICTEST_NO_MAKEFILE_VERIFICATION} ||= 1;
    $ENV{AUTOMATED_TESTING} ||= 1;
    unshift @INC, "$root/t/lib", "$root/lib";
    require DBICTest::RunMode;
}

require DBICTest;
require Errno;
require DBI;
require DBD::SQLite;
require FileHandle;
require Moo;

my @weak_objects;
sub track_weak {
    my ($object) = @_;
    return $object unless ref $object;
    push @weak_objects, $object;
    weaken($weak_objects[-1]);
    return $object;
}

{
    my $phantom = track_weak(DBICTest->init_schema(sqlite_use_file => 0));
    track_weak($phantom->storage);
    track_weak($phantom->source($_)) for $phantom->sources;

    my @chain = (
        sub { shift->source('Artist') },
        sub { shift->resultset },
        sub { shift->result_source },
        sub { shift->schema },
        sub { shift->resultset('Artist') },
        sub { shift->find_or_create({ name => 'detachable' }) },
        sub { shift->result_source },
        sub { shift->schema },
        sub { shift->clone },
        sub { shift->resultset('CD') },
        sub { shift->next },
        sub { shift->artist },
        sub { shift->search_related('cds') },
    );

    for my $step (@chain) {
        $phantom = track_weak(scalar $step->($phantom));
    }

    is(ref($phantom), 'DBICTest::BaseResultSet',
        'search_related returned the related ResultSet');
    is(ref($phantom->{result_source}{schema}), 'DBICTest::Schema',
        'related ResultSource remains attached to its Schema');
}

done_testing();
