use strict;
use warnings;
use DBI;
use Test::More;

my $dbh = DBI->connect(
    'dbi:SQLite:dbname=:memory:', '', '',
    { RaiseError => 1, AutoCommit => 0 },
);
$dbh->do('CREATE TABLE tx (value INTEGER)');
$dbh->do('INSERT INTO tx VALUES (1)');
$dbh->commit;
ok(!$dbh->{AutoCommit}, 'commit preserves disabled AutoCommit');
$dbh->do('INSERT INTO tx VALUES (2)');
$dbh->rollback;
ok(!$dbh->{AutoCommit}, 'rollback preserves disabled AutoCommit');
$dbh->disconnect;

done_testing();
