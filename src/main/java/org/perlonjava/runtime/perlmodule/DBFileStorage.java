package org.perlonjava.runtime.perlmodule;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** The portable on-disk format for keyed DB_File databases. */
final class DBFileStorage implements AutoCloseable {
    enum Kind { HASH, BTREE }

    record Row(long id, byte[] key, byte[] value, long bucket) {}

    record OpenMode(boolean readOnly, boolean create, boolean exclusive, boolean truncate, int permissions) {}

    static final class FormatException extends SQLException {
        FormatException(String message) {
            super(message);
        }
    }

    private static final int APPLICATION_ID = 0x504a4446; // PJDF
    private static final int FORMAT_VERSION = 1;
    private static final String SCHEMA = """
            CREATE TABLE db_file_rows (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                key BLOB NOT NULL,
                value BLOB NOT NULL,
                bucket INTEGER NOT NULL
            )
            """;
    private static final String SELECT_ROWS = "SELECT id, key, value, bucket FROM db_file_rows";

    private final Connection connection;
    private final Kind kind;

    private DBFileStorage(Connection connection, Kind kind) {
        this.connection = connection;
        this.kind = kind;
    }

    static DBFileStorage open(Path file, OpenMode mode, Kind kind, boolean duplicates)
            throws IOException, SQLException {
        boolean created = prepareFile(file, mode);
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(mode.readOnly() && !created);
        if (file != null) {
            config.resetOpenMode(SQLiteOpenMode.CREATE);
        }
        config.setBusyTimeout(5000);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        String location = file == null ? ":memory:" : file.toUri().toASCIIString();
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + location, config.toProperties());
        DBFileStorage storage = new DBFileStorage(connection, kind);
        try {
            if (file == null || created || Files.size(file) == 0 && !mode.readOnly()) {
                storage.inTransaction(() -> {
                    if (storage.hasFormat()) {
                        storage.checkFormat(kind, duplicates);
                    } else {
                        storage.initialize(kind, duplicates);
                    }
                    return null;
                });
            } else {
                storage.checkFormat(kind, duplicates);
            }
            if (mode.truncate() && !mode.readOnly()) {
                storage.execute("DELETE FROM db_file_rows");
            }
            return storage;
        } catch (IOException | SQLException | RuntimeException error) {
            try {
                storage.close();
            } catch (SQLException closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    static boolean prepareFile(Path file, OpenMode mode) throws IOException {
        if (file == null || !mode.create()) {
            return false;
        }
        try {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(permissions(mode.permissions())));
            } else {
                Files.createFile(file);
            }
            return true;
        } catch (FileAlreadyExistsException error) {
            if (mode.exclusive()) {
                throw error;
            }
            return false;
        }
    }

    private static Set<PosixFilePermission> permissions(int mode) {
        Set<PosixFilePermission> result = EnumSet.noneOf(PosixFilePermission.class);
        PosixFilePermission[] permissionOrder = PosixFilePermission.values();
        for (int bit = 0; bit < permissionOrder.length; bit++) {
            if ((mode & (0400 >> bit)) != 0) {
                result.add(permissionOrder[bit]);
            }
        }
        return result;
    }

    private void initialize(Kind kind, boolean duplicates) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA application_id = " + APPLICATION_ID);
            statement.execute("PRAGMA user_version = " + FORMAT_VERSION);
            statement.execute(SCHEMA);
            statement.execute("CREATE INDEX db_file_key ON db_file_rows(key)");
            statement.execute("CREATE TABLE db_file_options (kind TEXT NOT NULL, duplicates INTEGER NOT NULL)");
        }
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO db_file_options VALUES (?, ?)")) {
            statement.setString(1, kind.name());
            statement.setBoolean(2, duplicates);
            statement.executeUpdate();
        }
    }

    private boolean hasFormat() throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA application_id")) {
            return result.next() && result.getInt(1) == APPLICATION_ID;
        }
    }

    private void checkFormat(Kind kind, boolean duplicates) throws SQLException {
        if (!hasFormat()) {
            throw new FormatException("Not a PerlOnJava DB_File database");
        }
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            if (!result.next() || result.getInt(1) != FORMAT_VERSION) {
                throw new FormatException("Unsupported PerlOnJava DB_File database version");
            }
        }
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT kind, duplicates FROM db_file_options")) {
            if (!result.next() || !kind.name().equals(result.getString(1)) || duplicates != result.getBoolean(2)) {
                throw new FormatException("Database type or duplicate option does not match the stored DB_File format");
            }
        }
    }

    @FunctionalInterface
    interface Change<T> {
        T run() throws SQLException;
    }

    <T> T inTransaction(Change<T> change) throws SQLException {
        connection.setAutoCommit(false);
        try {
            T result = change.run();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException error) {
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                error.addSuppressed(rollbackError);
            }
            throw error;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    Row fetch(byte[] key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                SELECT_ROWS + " WHERE key = ? ORDER BY id DESC LIMIT 1")) {
            statement.setBytes(1, key);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? row(result) : null;
            }
        }
    }

    List<Row> rows() throws SQLException {
        String order = switch (kind) {
            case BTREE -> "key, id DESC";
            case HASH -> "bucket, id";
        };
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(SELECT_ROWS + " ORDER BY " + order)) {
            List<Row> rows = new ArrayList<>();
            while (result.next()) {
                rows.add(row(result));
            }
            return rows;
        }
    }

    private static Row row(ResultSet result) throws SQLException {
        return new Row(result.getLong(1), result.getBytes(2), result.getBytes(3), result.getLong(4));
    }

    long insert(byte[] key, byte[] value, long bucket) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO db_file_rows(key, value, bucket) VALUES (?, ?, ?) RETURNING id")) {
            statement.setBytes(1, key);
            statement.setBytes(2, value);
            statement.setLong(3, bucket);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("No DB_File row was inserted");
                }
                return result.getLong(1);
            }
        }
    }

    int replace(long id, byte[] value) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("UPDATE db_file_rows SET value = ? WHERE id = ?")) {
            statement.setBytes(1, value);
            statement.setLong(2, id);
            return statement.executeUpdate();
        }
    }

    int delete(long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM db_file_rows WHERE id = ?")) {
            statement.setLong(1, id);
            return statement.executeUpdate();
        }
    }

    int delete(byte[] key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM db_file_rows WHERE key = ?")) {
            statement.setBytes(1, key);
            return statement.executeUpdate();
        }
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }
}
