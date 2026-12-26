package DBD::SQLite;
use strict;
use warnings;

our $VERSION = '1.74';

# Match the public compatibility variable provided by CPAN's DBD::SQLite.
# Consumers such as Locale::Unicode::Data inspect this before opening a
# connection to reject SQLite engines that are too old.  Xerial sqlite-jdbc
# 3.55.0.0 embeds SQLite 3.55.0.
our $sqlite_version = '3.55.0';

# Inherit the driver factory + handle classes from DBD::JDBC. We only
# need to implement DSN translation. Real DBI discovers DBD::SQLite via
# install_driver, calls SQLite->driver (inherited), gets a drh, then
# calls $drh->connect which routes to DBD::JDBC::dr::connect (registered
# in Java) — that function consults SQLite->_dsn_to_jdbc to map the
# DSN suffix to a JDBC URL.
#
# This is NOT the CPAN DBD::SQLite (XS wrapper around sqlite3). It is
# a PerlOnJava shim that delegates to Xerial's sqlite-jdbc driver
# bundled with PerlOnJava.

use DBI ();
use DBD::JDBC ();
our @ISA = ('DBD::JDBC');

{
    package DBD::SQLite::dr;
    our @ISA = ('DBD::JDBC::dr');

    # Override connect to translate the DSN before the Java entrypoint
    # takes over. We call the Java-registered DBD::JDBC::dr::connect
    # with the translated URL.
    sub connect {
        my ($drh, $dbname, $user, $pass, $attr) = @_;
        my $jdbc_url = DBD::SQLite->_dsn_to_jdbc($dbname);
        my $dbh = DBD::JDBC::dr::connect($drh, $jdbc_url, $user, $pass, $attr);
        if ($dbh) {
            # The Java layer blesses the dbh into DBD::JDBC::db; re-bless
            # into DBD::SQLite::db so ref($dbh) eq 'DBD::SQLite::db' and
            # any SQLite-specific method dispatch resolves on MRO.
            $dbh = bless $dbh, 'DBD::SQLite::db';
            $dbh->{ImplementorClass} = ref($dbh);
            # Back-reference from dbh to its drh. Java's connect() doesn't
            # set this; without it, DBIx::Class::Storage::DBI::_determine_driver
            # can't read $dbh->{Driver}{Name} and falls back to the GenericSubQ
            # LIMIT dialect, which rejects unordered resultsets. This causes
            # t/52leaks.t, t/101populate_rs.t and similar to explode.
            $dbh->{Driver} = $drh;
        }
        return $dbh;
    }
}

{
    package DBD::SQLite::db;
    our @ISA = ('DBD::JDBC::db');

    # Data::ObjectDriver's SQLite adapter uses DBI's func() dispatch to read
    # the connection-local auto-generated key after an insert.  DBD::SQLite
    # exposes this SQLite function as a driver method; provide the same method
    # through our JDBC-backed shim.
    sub last_insert_rowid {
        my ($dbh) = @_;
        return $dbh->selectrow_array('SELECT last_insert_rowid()');
    }

    sub sqlite_create_function {
        my ($dbh, $name, $num_args, $callback) = @_;
        return DBI::_jdbc_sqlite_create_function($dbh, $name, $num_args, $callback);
    }
}

{
    package DBD::SQLite::st;
    our @ISA = ('DBD::JDBC::st');
}

# Translate Perl DBI DSN to JDBC URL for SQLite
# Handles:
#   dbname=:memory:       -> jdbc:sqlite::memory:
#   :memory:              -> jdbc:sqlite::memory:
#   dbname=/path/to/db    -> jdbc:sqlite:/path/to/db
#   /path/to/db           -> jdbc:sqlite:/path/to/db
#   dbname=file.db        -> jdbc:sqlite:file.db
#   uri=file:/path/to/db  -> jdbc:sqlite:file:/path/to/db
sub _dsn_to_jdbc {
    my ($class, $dsn_rest) = @_;

    my $dbname;
    if ($dsn_rest =~ /(?:^|;)uri=(.+?)(?:;|$)/i) {
        # DBD::SQLite's URI filename form is an explicit `uri=` DSN
        # component. Preserve the complete file URI, including its query
        # parameters (for example mode=rwc or cache=shared), for SQLite JDBC.
        $dbname = $1;
    } elsif ($dsn_rest =~ /(?:^|;)dbname=(.+?)(?:;|$)/) {
        $dbname = $1;
    } elsif ($dsn_rest =~ /(?:^|;)database=(.+?)(?:;|$)/i) {
        $dbname = $1;
    } elsif ($dsn_rest =~ /^:memory:$/) {
        $dbname = ':memory:';
    } elsif ($dsn_rest !~ /=/) {
        $dbname = $dsn_rest;
    } else {
        $dbname = ':memory:';
    }

    return "jdbc:sqlite:$dbname";
}

1;

__END__

=head1 NAME

DBD::SQLite - PerlOnJava SQLite driver via JDBC (sqlite-jdbc)

=head1 SYNOPSIS

    use DBI;
    my $dbh = DBI->connect("dbi:SQLite:dbname=:memory:", "", "");
    my $dbh = DBI->connect("dbi:SQLite::memory:", "", "");
    my $dbh = DBI->connect("dbi:SQLite:dbname=/path/to/db.sqlite", "", "");

=head1 DESCRIPTION

This is a PerlOnJava compatibility shim that translates Perl DBI DSN format
to JDBC URL format for the Xerial sqlite-jdbc driver bundled with PerlOnJava.

It inherits handle architecture from L<DBD::JDBC>, which bridges
upstream DBI's driver-architecture expectations to PerlOnJava's
Java-backed JDBC methods.

=cut
