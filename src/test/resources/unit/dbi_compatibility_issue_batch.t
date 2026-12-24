use strict;
use warnings;
use Test::More tests => 16;
use DBI;
use DBD::SQLite::Constants;

{
    package DBI::TestRoot;
    our @ISA = ('DBI');
}
{
    package DBI::TestRoot::db;
    our @ISA = ('DBI::db');
}
{
    package DBI::TestRoot::st;
    our @ISA = ('DBI::st');
}

my $dbh = DBI->connect('dbi:SQLite:dbname=:memory:', '', '', {
    RootClass => 'DBI::TestRoot',
}) or die DBI->errstr;

is($dbh->{Name}, 'dbname=:memory:', 'DBH Name keeps the Perl DSN');
my @rows = eval { $dbh->selectall_array('SELECT ? AS n', { Slice => {} }, 7) };
is($rows[0] && $rows[0]{n}, 7,
    'selectall_array returns rows in list context with bind values');
my $row_count = eval { scalar $dbh->selectall_array('SELECT 1') };
is($row_count, 1, 'selectall_array returns the row count in scalar context');
ok(scalar(grep { $_ eq 'SQLite' } DBI->available_drivers()),
    'available_drivers lists the bundled SQLite driver');
ok(eval { DBI->require_version(1.0201); 1 },
    'DBI inherits Exporter require_version');
ok(eval { DBD::SQLite::Constants->import(':result_codes'); 1 },
    'the :result_codes export tag imports successfully');
is(eval { SQLITE_OK() }, 0, ':result_codes exports SQLITE_OK');
is(eval { SQLITE_BUSY() }, 5, ':result_codes exports SQLITE_BUSY');

$dbh->do('CREATE TABLE ids (id INTEGER PRIMARY KEY)');
$dbh->do('INSERT INTO ids DEFAULT VALUES');
is(eval { $dbh->func('last_insert_rowid') }, 1,
    'RootClass handle retains SQLite implementor method dispatch');

ok($DBI::DBI_methods{common}{func}, 'DBI common method metadata includes func');

for my $method (qw(do selectrow_array begin_work commit rollback selectall_array)) {
    ok($DBI::DBI_methods{db}{$method}, "DBI method metadata includes $method");
}
