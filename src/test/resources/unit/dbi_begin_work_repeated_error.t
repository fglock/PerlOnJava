use strict;
use warnings;
use Test::More;
use DBI;

my $dbh = DBI->connect('dbi:SQLite:dbname=:memory:', '', '', {
    RaiseError => 1,
    PrintError => 0,
});
ok($dbh, 'connected to SQLite');

ok($dbh->begin_work, 'first begin_work succeeds');
ok(!$dbh->{AutoCommit}, 'AutoCommit is off during transaction');

my $ok = eval { $dbh->begin_work; 1 };
my $err = $@;
ok(!$ok, 'repeated begin_work fails');
like($err, qr/DBD::SQLite::db begin_work failed: Already in a transaction/,
    'repeated begin_work reports DBI/DBD::SQLite error');
like($dbh->errstr, qr/Already in a transaction/,
    'dbh->errstr reports Already in a transaction');

ok($dbh->rollback, 'rollback completes active transaction');
ok($dbh->{AutoCommit}, 'AutoCommit restored after rollback');

ok($dbh->begin_work, 'begin_work succeeds again after rollback');
ok($dbh->commit, 'commit completes second transaction');
ok($dbh->{AutoCommit}, 'AutoCommit restored after commit');

$dbh->disconnect;
done_testing();
