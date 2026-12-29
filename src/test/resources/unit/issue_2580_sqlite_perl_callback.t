use strict;
use warnings;
use Test::More;
use DBI;

my $dbh = DBI->connect('dbi:SQLite:dbname=:memory:', '', '')
    or die $DBI::errstr;
ok($dbh->can('sqlite_create_function'), 'SQLite handle provides sqlite_create_function');
$dbh->sqlite_create_function('uc_last', 1, sub { uc $_[0] });
my ($value) = $dbh->selectrow_array("SELECT uc_last('hello')");
is($value, 'HELLO', 'SQL invokes the Perl scalar callback');

$dbh->sqlite_create_function('sum_pair', 2, sub { $_[0] + $_[1] });
my ($sum) = $dbh->selectrow_array('SELECT sum_pair(17, 25)');
is($sum, 42, 'callback receives each SQL argument in order');

$dbh->disconnect;
done_testing();
