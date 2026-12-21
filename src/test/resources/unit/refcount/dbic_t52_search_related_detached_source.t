use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

# Keep the clone and weakly tracked schema sources in DBIx::Class's
# search_related phantom chain. Dropping either changes the lifetime shape and
# can hide a detached ResultSource during the second `next`.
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

my $completed = 0;
my $failure;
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
        sub { shift->result_source },
        sub { shift->schema },
        sub { shift->clone },
        sub { shift->resultset('CD') },
        sub { shift->next },
        sub { shift->artist },
        sub { shift->search_related('cds') },
        sub { shift->next },
    );
    eval {
        for my $step (@chain) {
            $phantom = track_weak(scalar $step->($phantom));
        }
        $completed = 1;
        1;
    } or $failure = $@ || 'search_related chain exited without an exception';
}

ok($completed, 'search_related chain completes without a detached ResultSource');
diag($failure) if !$completed && defined $failure;
is(scalar(grep { defined } @weak_objects), 0,
    'chain results, schema sources, and storage are released');

done_testing();
