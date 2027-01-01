use strict;
use warnings;
use Test::More;
use DBI;
use DBD::ExampleP;

{
    package DBD::MockMetaDriver;
    our $drh;
    sub driver {
        return $drh if $drh;
        $drh = DBI::_new_drh('DBD::MockMetaDriver::dr', {
            Name    => 'MockMetaDriver',
            Version => '0.01',
        });
        return $drh;
    }

    package DBD::MockMetaDriver::dr;
    our $imp_data_size = 0;
    our @ISA = qw(DBD::_::dr);
    sub connect {
        my ($drh, $dbname, $user, $auth, $attr) = @_;
        my $dbh = DBI::_new_dbh($drh, {
            Name => $dbname,
        });
        $dbh->STORE('Active', 1);
        return $dbh;
    }

    package DBD::MockMetaDriver::db;
    our $imp_data_size = 0;
    our @ISA = qw(DBD::_::db);
    our @calls;
    sub STORE {
        my ($dbh, $attr, $val) = @_;
        if ($attr eq 'AutoCommit') {
            $dbh->{mock_autocommit} = $val;
            return 1;
        }
        return $dbh->SUPER::STORE($attr, $val);
    }
    sub FETCH {
        my ($dbh, $attr) = @_;
        return $dbh->{mock_autocommit} if $attr eq 'AutoCommit';
        return $dbh->SUPER::FETCH($attr);
    }
    sub disconnect {
        my ($dbh) = @_;
        $dbh->STORE('Active', 0);
        return 1;
    }
    sub get_info {
        my ($dbh, $info_type) = @_;
        push @calls, ['get_info', $info_type];
        return '"' if $info_type == 29;
        return '.';
    }
    sub table_info {
        my ($dbh, @args) = @_;
        push @calls, ['table_info', @args];
        return 'mock_table_info';
    }
    sub column_info {
        my ($dbh, @args) = @_;
        push @calls, ['column_info', @args];
        return 'mock_column_info';
    }
    sub primary_key_info {
        my ($dbh, @args) = @_;
        push @calls, ['primary_key_info', @args];
        return 'mock_primary_key_info';
    }
    sub primary_key {
        my ($dbh, @args) = @_;
        push @calls, ['primary_key', @args];
        return ('id');
    }
    sub foreign_key_info {
        my ($dbh, @args) = @_;
        push @calls, ['foreign_key_info', @args];
        return 'mock_foreign_key_info';
    }
    sub type_info {
        my ($dbh, @args) = @_;
        push @calls, ['type_info', @args];
        return { TYPE_NAME => 'VARCHAR' };
    }
}

$INC{'DBD/MockMetaDriver.pm'} = __FILE__;

my $ex_dbh = DBI->connect('dbi:ExampleP:', '', '', { RaiseError => 1, PrintError => 0 });
ok($ex_dbh, 'connected to DBD::ExampleP');
is($ex_dbh->get_info(29), '"', 'DBD::ExampleP get_info(29) returns identifier quote char');
is($ex_dbh->quote_identifier('foo', 'bar'), '"foo"."bar"',
    'quote_identifier uses non-JDBC get_info(29)');
$ex_dbh->disconnect;

my $mock_dbh = DBI->connect('dbi:MockMetaDriver:test', '', '', { RaiseError => 1, PrintError => 0 });
ok($mock_dbh, 'connected to mock non-JDBC driver');
is($mock_dbh->get_info(29), '"', 'mock get_info delegates to driver');
is($mock_dbh->quote_identifier('tbl'), '"tbl"', 'mock quote_identifier works via get_info');
is($mock_dbh->table_info('', '', '%', 'TABLE'), 'mock_table_info', 'table_info delegates');
is($mock_dbh->column_info('', '', 'tbl', '%'), 'mock_column_info', 'column_info delegates');
is($mock_dbh->primary_key_info('', '', 'tbl'), 'mock_primary_key_info', 'primary_key_info delegates');
is_deeply([$mock_dbh->primary_key('', '', 'tbl')], ['id'], 'primary_key delegates');
is($mock_dbh->foreign_key_info('', '', 'a', '', '', 'b'), 'mock_foreign_key_info', 'foreign_key_info delegates');
is_deeply($mock_dbh->type_info(12), { TYPE_NAME => 'VARCHAR' }, 'type_info delegates');
ok(scalar(@DBD::MockMetaDriver::db::calls) >= 7, 'driver metadata methods were invoked');
$mock_dbh->disconnect;

done_testing();
