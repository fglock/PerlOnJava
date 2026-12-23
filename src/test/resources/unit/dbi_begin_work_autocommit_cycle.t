use strict;
use warnings;
use DBI;
use Test::More;

my $dbh = DBI->connect(
    'dbi:SQLite:dbname=:memory:', '', '',
    { RaiseError => 1, AutoCommit => 1 },
);
$dbh->do('CREATE TABLE tx (value INTEGER)');

ok($dbh->begin_work, 'begin the first transaction');
ok(!$dbh->{AutoCommit}, 'begin_work disables AutoCommit');
$dbh->do('INSERT INTO tx VALUES (1)');
ok($dbh->commit, 'commit the first transaction');
ok($dbh->{AutoCommit}, 'commit restores AutoCommit after begin_work');
is($dbh->selectrow_array('SELECT COUNT(*) FROM tx'), 1,
    'the first transaction committed');

ok($dbh->begin_work, 'begin another transaction after commit');
ok(!$dbh->{AutoCommit}, 'the second begin_work disables AutoCommit');
$dbh->do('INSERT INTO tx VALUES (2)');
ok($dbh->rollback, 'roll back the second transaction');
ok($dbh->{AutoCommit}, 'rollback restores AutoCommit after begin_work');
is($dbh->selectrow_array('SELECT COUNT(*) FROM tx'), 1,
    'the second transaction was rolled back');

$dbh->disconnect;
done_testing();
