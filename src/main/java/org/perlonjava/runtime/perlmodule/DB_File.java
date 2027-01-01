package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.io.ClosedIOHandle;
import org.perlonjava.runtime.operators.ReferenceOperators;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/** Java implementation of DB_File's Berkeley DB 1.x Perl interface. */
public final class DB_File extends PerlModuleBase {
    public static final String VERSION = "1.861";

    private static final String HANDLE = "__perlonjava_db_file";
    private static final int CURSOR = 1;
    private static final int FIRST = 3;
    private static final int IAFTER = 4;
    private static final int IBEFORE = 5;
    private static final int LAST = 6;
    private static final int NEXT = 7;
    private static final int NOOVERWRITE = 8;
    private static final int PREV = 9;
    private static final int SETCURSOR = 10;
    private static final int RECNOSYNC = 11;

    // Public constants follow the 1.85 interface used by the upstream wrapper.
    private static final Map<String, Long> CONSTANTS = Map.ofEntries(
            Map.entry("BTREEMAGIC", 340322L), Map.entry("BTREEVERSION", 3L),
            Map.entry("DB_LOCK", 0x20000000L), Map.entry("DB_SHMEM", 0x40000000L),
            Map.entry("DB_TXN", 0x80000000L),
            Map.entry("HASHMAGIC", 398689L), Map.entry("HASHVERSION", 2L),
            Map.entry("MAX_PAGE_NUMBER", 0xffffffffL), Map.entry("MAX_REC_NUMBER", 0xffffffffL),
            Map.entry("MAX_PAGE_OFFSET", 0xffffL),
            Map.entry("RET_ERROR", -1L), Map.entry("RET_SPECIAL", 1L), Map.entry("RET_SUCCESS", 0L),
            Map.entry("R_CURSOR", (long) CURSOR), Map.entry("R_DUP", 1L),
            Map.entry("R_FIRST", (long) FIRST), Map.entry("R_FIXEDLEN", 1L),
            Map.entry("R_IAFTER", (long) IAFTER), Map.entry("R_IBEFORE", (long) IBEFORE),
            Map.entry("R_LAST", (long) LAST), Map.entry("R_NEXT", (long) NEXT), Map.entry("R_NOKEY", 2L),
            Map.entry("R_NOOVERWRITE", (long) NOOVERWRITE), Map.entry("R_PREV", (long) PREV),
            Map.entry("R_RECNOSYNC", (long) RECNOSYNC), Map.entry("R_SETCURSOR", (long) SETCURSOR),
            Map.entry("R_SNAPSHOT", 4L), Map.entry("__R_UNUSED", 2L));

    // These are the portable values exported by the bundled Fcntl.pm.
    private static final int ACCESS_MODE = 03;
    private static final int READ_ONLY = 0;
    private static final int READ_WRITE = 2;
    private static final int CREATE = 0100;
    private static final int EXCLUSIVE = 0200;
    private static final int TRUNCATE = 01000;
    private static final int NO_FOLLOW = 0400000;

    private static final String STORE_KEY = "filter_store_key";
    private static final String STORE_VALUE = "filter_store_value";
    private static final String FETCH_KEY = "filter_fetch_key";
    private static final String FETCH_VALUE = "filter_fetch_value";

    private DB_File() {
        super("DB_File", false);
    }

    public static void initialize() throws NoSuchMethodException {
        DB_File module = new DB_File();
        for (String method : List.of("constant", "DoTie_", "DESTROY", "UNTIE", "DELETE", "EXISTS", "FETCH",
                "STORE", "FIRSTKEY", "NEXTKEY", "length", "get", "put", "del", "seq", "sync", "fd",
                STORE_KEY, STORE_VALUE, FETCH_KEY, FETCH_VALUE)) {
            module.registerMethod(method, null);
        }
        module.registerMethod("FETCHSIZE", "length", null);
        for (String method : List.of("push", "pop", "shift", "unshift")) {
            module.registerMethod(method, method + "Record", null);
            module.registerMethod(method.toUpperCase(java.util.Locale.ROOT), method + "Record", null);
        }
        GlobalVariable.getGlobalVariable("DB_File::db_version").set(1);
        GlobalVariable.getGlobalVariable("DB_File::db_ver").set(1);
        GlobalVariable.getGlobalVariable("DB_File::db_185_compat").set(0);
    }

    private static final class Handle {
        private final DBFileStorage keyed;
        private final DBFileRecords records;
        private final Path filename;
        private final boolean tree;
        private final boolean duplicates;
        private final boolean readOnly;
        private RuntimeIO fdHandle;
        private DBFileStorage.Row cursor;
        private int recordCursor = -1;
        private boolean filtering;
        private String activeCallback;

        private Handle(DBFileStorage keyed, DBFileRecords records, Path filename, boolean tree,
                       boolean duplicates, boolean readOnly) {
            this.keyed = keyed;
            this.records = records;
            this.filename = filename;
            this.tree = tree;
            this.duplicates = duplicates;
            this.readOnly = readOnly;
        }
    }

    private static RuntimeScalar arg(RuntimeArray args, int index) {
        return index < args.size() ? args.get(index) : scalarUndef;
    }

    private static boolean defined(RuntimeScalar value) {
        return value.type != RuntimeScalarType.UNDEF;
    }

    private static RuntimeList status(int value) {
        return new RuntimeScalar(value).getList();
    }

    private static void setError(String errno, String message) {
        RuntimeScalar constant = GlobalVariable.getGlobalCodeRef("Errno::" + errno);
        if (defined(constant)) {
            RuntimeScalar code = RuntimeCode.apply(constant, new RuntimeArray(), RuntimeContextType.SCALAR).scalar();
            GlobalVariable.getGlobalVariable("main::!").set(code);
        } else {
            GlobalVariable.getGlobalVariable("main::!").set(message);
        }
        GlobalVariable.getGlobalVariable("DB_File::Error").set(message);
    }

    private static int failure(String errno, String message) {
        setError(errno, message);
        return -1;
    }

    private static int failure(Exception error) {
        String errno = switch (error) {
            case NoSuchFileException ignored -> "ENOENT";
            case FileAlreadyExistsException ignored -> "EEXIST";
            case AccessDeniedException ignored -> "EACCES";
            case InvalidPathException ignored -> "EINVAL";
            case DBFileStorage.FormatException ignored -> "EINVAL";
            case SQLException sql when sql.getErrorCode() == 5 || sql.getErrorCode() == 6 -> "EBUSY";
            case SQLException sql when sql.getErrorCode() == 8 -> "EPERM";
            case SQLException sql when sql.getErrorCode() == 26 -> "EINVAL";
            default -> "EIO";
        };
        return failure(errno, error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }

    private static byte[] bytes(RuntimeScalar value) {
        if (!defined(value)) {
            return new byte[0];
        }
        String string = value.toString();
        if (string.chars().anyMatch(character -> character > 255)) {
            throw new PerlCompilerException("Wide character in DB_File operation");
        }
        return string.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Handle handle(RuntimeHash self) {
        if (self.get(HANDLE).value instanceof Handle state) {
            return state;
        }
        throw new PerlCompilerException("DB_File database handle is closed");
    }

    private static RuntimeScalar filter(RuntimeHash self, RuntimeScalar value, String name) {
        RuntimeScalar callback = self.get(name);
        if (!defined(callback)) {
            return value;
        }
        Handle state = handle(self);
        if (state.filtering) {
            throw new PerlCompilerException("recursion detected in " + name);
        }
        RuntimeScalar previous = GlobalVariable.getGlobalVariable("main::_");
        boolean savedAlias = GlobalVariable.isTemporaryGlobalAlias("main::_");
        RuntimeScalar current = new RuntimeScalar(value);
        state.filtering = true;
        GlobalVariable.aliasTemporaryGlobalVariable("main::_", current);
        try {
            RuntimeCode.apply(callback, new RuntimeArray(), RuntimeContextType.VOID);
            return current;
        } finally {
            GlobalVariable.restoreTemporaryGlobalVariable("main::_", previous, savedAlias);
            state.filtering = false;
        }
    }

    private static RuntimeList setFilter(RuntimeArray args, String name) {
        RuntimeHash self = args.get(0).hashDeref();
        RuntimeScalar callback = arg(args, 1);
        if (defined(callback) && !(callback.value instanceof RuntimeCode)) {
            throw new PerlCompilerException(name + " expects a code reference or undef");
        }
        RuntimeScalar previous = new RuntimeScalar(self.get(name));
        self.put(name, new RuntimeScalar(callback));
        return previous.getList();
    }

    private static long invokeCallback(RuntimeHash self, String name, RuntimeScalar... values) {
        Handle state = handle(self);
        String previous = state.activeCallback;
        if (name.equals(previous)) {
            throw new PerlCompilerException("DB_File " + name + ": recursion detected");
        }
        state.activeCallback = name;
        try {
            return RuntimeCode.apply(self.get(name), new RuntimeArray(values), RuntimeContextType.SCALAR)
                    .scalar().getLong();
        } finally {
            state.activeCallback = previous;
        }
    }

    public static RuntimeList constant(RuntimeArray args, int ctx) {
        String name = arg(args, 0).toString();
        Long value = CONSTANTS.get(name);
        if (value == null) {
            return new RuntimeScalar(name + " is not a valid DB_File macro").getList();
        }
        return new RuntimeList(scalarUndef, new RuntimeScalar(value));
    }

    public static RuntimeList DoTie_(RuntimeArray args, int ctx) {
        boolean hash = arg(args, 0).getBoolean();
        RuntimeScalar config = arg(args, 5);
        String kind = "DB_File::HASHINFO";
        RuntimeHash options = new RuntimeHash();
        if (defined(config)) {
            if (!(config.value instanceof RuntimeHash hashConfig) || hashConfig.blessId == 0) {
                throw new PerlCompilerException("DB_File type must be a DB_File configuration object");
            }
            kind = NameNormalizer.getBlessStr(hashConfig.blessId);
            if (!List.of("DB_File::HASHINFO", "DB_File::BTREEINFO", "DB_File::RECNOINFO").contains(kind)) {
                throw new PerlCompilerException("DB_File type must be a DB_File configuration object");
            }
            options = hashConfig.get("GOT").hashDeref();
        }
        boolean recno = kind.equals("DB_File::RECNOINFO");
        boolean tree = kind.equals("DB_File::BTREEINFO");
        if (hash == recno) {
            throw new PerlCompilerException(hash ? "DB_File can only tie an array to a DB_RECNO database"
                    : "DB_File can only tie an associative array to a " + (tree ? "DB_BTREE" : "DB_HASH") + " database");
        }
        int flags = defined(arg(args, 3)) ? args.get(3).getInt() : CREATE | READ_WRITE;
        int access = flags & ACCESS_MODE;
        if ((access != READ_ONLY && access != READ_WRITE)
                || (flags & ~(ACCESS_MODE | CREATE | EXCLUSIVE | TRUNCATE | NO_FOLLOW)) != 0) {
            failure("EINVAL", "Unsupported DB_File open flags");
            return scalarUndef.getList();
        }
        int permissions = defined(arg(args, 4)) ? args.get(4).getInt() : 0666;
        DBFileStorage.OpenMode mode = new DBFileStorage.OpenMode(access == READ_ONLY, (flags & CREATE) != 0,
                (flags & EXCLUSIVE) != 0, (flags & TRUNCATE) != 0, permissions);
        long kindFlags = options.get("flags").getLong();
        if (tree && (kindFlags & ~1L) != 0 || recno && (kindFlags & ~7L) != 0) {
            failure("EINVAL", "Unsupported DB_File database flags");
            return scalarUndef.getList();
        }
        boolean duplicates = tree && (kindFlags & 1) != 0;
        RuntimeHash self = new RuntimeHash();
        for (String callback : List.of("hash", "compare", "prefix")) {
            RuntimeScalar code = options.get(callback);
            if (defined(code)) {
                if (!(code.value instanceof RuntimeCode)) {
                    throw new PerlCompilerException("Key '" + callback + "' not associated with a code reference");
                }
                self.put(callback, new RuntimeScalar(code));
            }
        }
        if (defined(self.get("prefix"))) {
            failure("EOPNOTSUPP", "DB_File B-tree prefix compression requires a native Berkeley DB backend");
            return scalarUndef.getList();
        }
        if (recno && ((kindFlags & 2) != 0 || defined(options.get("bfname")))) {
            failure("EOPNOTSUPP", "DB_File R_NOKEY and RECNO bfname require a native Berkeley DB backend");
            return scalarUndef.getList();
        }
        try {
            Path filename = defined(arg(args, 2)) ? Path.of(args.get(2).toString()) : null;
            if (filename != null && !mode.create() && !Files.exists(filename)) {
                throw new NoSuchFileException(filename.toString());
            }
            if (filename != null && (flags & NO_FOLLOW) != 0 && Files.isSymbolicLink(filename)) {
                failure("ELOOP", "DB_File will not follow a symbolic link");
                return scalarUndef.getList();
            }
            Handle state;
            if (recno) {
                boolean fixed = (kindFlags & 1) != 0;
                int recordLength = fixed ? options.get("reclen").getInt() : 0;
                if (fixed && recordLength <= 0) {
                    failure("EINVAL", "DB_File fixed-length RECNO requires a positive reclen");
                    return scalarUndef.getList();
                }
                byte delimiter = fixed ? (byte) ' ' : (byte) '\n';
                RuntimeScalar bval = options.get("bval");
                if (defined(bval)) {
                    int type = RuntimeScalarType.effectiveType(bval);
                    if (type == RuntimeScalarType.INTEGER || type == RuntimeScalarType.DOUBLE) {
                        delimiter = (byte) bval.getInt();
                    } else {
                        byte[] bvalBytes = bytes(bval);
                        delimiter = bvalBytes.length == 0 ? 0 : bvalBytes[0];
                    }
                }
                state = new Handle(null, new DBFileRecords(filename, mode, recordLength, delimiter),
                        filename, false, false, mode.readOnly());
            } else {
                DBFileStorage.Kind type = tree ? DBFileStorage.Kind.BTREE : DBFileStorage.Kind.HASH;
                state = new Handle(DBFileStorage.open(filename, mode, type, duplicates),
                        null, filename, tree, duplicates, mode.readOnly());
            }
            self.put(HANDLE, new RuntimeScalar(state));
            if (!tree && !recno && defined(self.get("hash"))) {
                // The native hash backend probes the callback compatibility at open.
                invokeCallback(self, "hash", new RuntimeScalar("%$sniglet^&"));
            }
            return ReferenceOperators.bless(self.createReference(), args.get(1)).getList();
        } catch (IOException | SQLException | InvalidPathException error) {
            failure(error);
            return scalarUndef.getList();
        }
    }

    public static RuntimeList DESTROY(RuntimeArray args, int ctx) {
        if (!(arg(args, 0).value instanceof RuntimeHash self) || !(self.get(HANDLE).value instanceof Handle state)) {
            return status(0);
        }
        self.put(HANDLE, new RuntimeScalar());
        try {
            if (state.fdHandle != null) {
                state.fdHandle.close();
                state.fdHandle = null;
            }
            if (state.keyed != null) {
                state.keyed.close();
            } else {
                state.records.close();
            }
            return status(0);
        } catch (IOException | SQLException error) {
            return status(failure(error));
        }
    }

    public static RuntimeList UNTIE(RuntimeArray args, int ctx) {
        // A failed tie can leave a placeholder with no database to flush.
        if (!(arg(args, 0).value instanceof RuntimeHash self) || !(self.get(HANDLE).value instanceof Handle state)) {
            return status(0);
        }
        // Flush RECNO records even when another reference keeps the handle alive.
        try {
            if (state.records != null) {
                state.records.sync();
            }
            return status(0);
        } catch (IOException error) {
            return status(failure(error));
        }
    }

    private static int compare(RuntimeHash self, byte[] first, byte[] second) {
        if (defined(self.get("compare"))) {
            return Long.compare(invokeCallback(self, "compare", new RuntimeScalar(first), new RuntimeScalar(second)), 0);
        }
        return Arrays.compareUnsigned(first, second);
    }

    private static DBFileStorage.Row find(RuntimeHash self, byte[] key) throws SQLException {
        DBFileStorage storage = handle(self).keyed;
        if (!defined(self.get("compare"))) {
            return storage.fetch(key);
        }
        for (DBFileStorage.Row row : storage.rows()) {
            if (compare(self, key, row.key()) == 0) {
                return row;
            }
        }
        return null;
    }

    private static List<DBFileStorage.Row> rows(RuntimeHash self) throws SQLException {
        List<DBFileStorage.Row> rows = handle(self).keyed.rows();
        if (defined(self.get("compare"))) {
            rows.sort((a, b) -> {
                int order = compare(self, a.key(), b.key());
                return order == 0 ? Long.compare(b.id(), a.id()) : order;
            });
        }
        return rows;
    }

    private static int recordIndex(Handle state, RuntimeScalar key) {
        long index = defined(key) ? key.getLong() : 0;
        if (index < 0) {
            index += state.records.size();
            if (index < 0) {
                throw new PerlCompilerException("Modification of non-creatable array value attempted, subscript " + key);
            }
        }
        return index >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) index;
    }

    private static int readOnly() {
        return failure("EPERM", "DB_File database is read-only");
    }

    private static byte[] lookup(RuntimeHash self, RuntimeScalar key) throws SQLException {
        Handle state = handle(self);
        if (state.records != null) {
            return state.records.get(recordIndex(state, key));
        }
        byte[] binaryKey = bytes(key);
        if (defined(self.get("hash"))) {
            invokeCallback(self, "hash", new RuntimeScalar(binaryKey));
        }
        DBFileStorage.Row row = find(self, binaryKey);
        return row == null ? null : row.value();
    }

    public static RuntimeList FETCH(RuntimeArray args, int ctx) {
        RuntimeHash self = args.get(0).hashDeref();
        try {
            byte[] data = lookup(self, filter(self, arg(args, 1), STORE_KEY));
            return data == null ? scalarUndef.getList() : filter(self, new RuntimeScalar(data), FETCH_VALUE).getList();
        } catch (SQLException error) {
            failure(error);
            return scalarUndef.getList();
        }
    }

    public static RuntimeList EXISTS(RuntimeArray args, int ctx) {
        RuntimeHash self = args.get(0).hashDeref();
        try {
            return (lookup(self, filter(self, arg(args, 1), STORE_KEY)) == null ? scalarFalse : scalarTrue).getList();
        } catch (SQLException error) {
            failure(error);
            return scalarFalse.getList();
        }
    }

    public static RuntimeList get(RuntimeArray args, int ctx) {
        RuntimeHash self = args.get(0).hashDeref();
        if (arg(args, 3).getInt() != 0) {
            return status(failure("EINVAL", "Unsupported DB_File get flags"));
        }
        try {
            byte[] data = lookup(self, filter(self, arg(args, 1), STORE_KEY));
            if (data == null) {
                return status(1);
            }
            args.get(2).set(filter(self, new RuntimeScalar(data), FETCH_VALUE));
            return status(0);
        } catch (SQLException error) {
            return status(failure(error));
        }
    }

    private static int putRecord(RuntimeHash self, RuntimeScalar key, RuntimeScalar value, int flags,
                                 RuntimeScalar outputKey) {
        Handle state = handle(self);
        byte[] data = bytes(value);
        if (!state.records.fits(data)) {
            return failure("EINVAL", "Value exceeds DB_File fixed record length");
        }
        if (flags == CURSOR) {
            if (state.recordCursor < 0 || state.recordCursor >= state.records.size()) {
                return failure("EINVAL", "DB_File RECNO cursor is not positioned");
            }
            state.records.set(state.recordCursor, data);
            return 0;
        }
        int index = recordIndex(state, key);
        if (index == Integer.MAX_VALUE) {
            return failure("EFBIG", "DB_File record number is too large");
        }
        switch (flags) {
            case IAFTER, IBEFORE -> {
                int size = state.records.size();
                if (index >= size && !(index == 0 && size == 0 && flags == IBEFORE)) {
                    return 1;
                }
                int inserted = index + (flags == IAFTER ? 1 : 0);
                state.records.insert(inserted, data);
                if (state.recordCursor >= inserted) {
                    state.recordCursor++;
                }
                outputKey.set(filter(self, new RuntimeScalar(inserted), FETCH_KEY));
            }
            case NOOVERWRITE, 0, SETCURSOR -> {
                if (flags == NOOVERWRITE && index < state.records.size()) {
                    return 1;
                }
                state.records.set(index, data);
                if (flags == SETCURSOR) {
                    state.recordCursor = index;
                }
            }
            default -> {
                return failure("EINVAL", "Unsupported DB_File RECNO put flags");
            }
        }
        return 0;
    }

    private static long hashBucket(RuntimeHash self, byte[] key) {
        if (defined(self.get("hash"))) {
            return invokeCallback(self, "hash", new RuntimeScalar(key)) & 0xffffffffL;
        }
        // DB 1.x starts with two hash buckets. Keep that traversal order
        // stable on reopen while SQLite's BLOB index handles key lookup.
        int hash = 0;
        for (byte value : key) {
            hash = 33 * hash + Byte.toUnsignedInt(value);
        }
        return hash & 1;
    }

    private static int putKeyed(RuntimeHash self, RuntimeScalar key, RuntimeScalar value, int flags)
            throws SQLException {
        Handle state = handle(self);
        byte[] binaryKey = bytes(key);
        byte[] data = bytes(value);
        if (flags == CURSOR && state.tree) {
            if (state.cursor == null) {
                return failure("EINVAL", "DB_File B-tree cursor is not positioned");
            }
            return state.keyed.replace(state.cursor.id(), data) == 1 ? 0 : 1;
        }
        if (flags != 0 && flags != NOOVERWRITE && !(flags == SETCURSOR && state.tree)) {
            return failure("EINVAL", "Unsupported DB_File keyed put flags");
        }
        long bucket = state.tree ? 0 : hashBucket(self, binaryKey);
        DBFileStorage.Row row = state.keyed.inTransaction(() -> {
            DBFileStorage.Row old = find(self, binaryKey);
            if (old != null && flags == NOOVERWRITE) {
                return null;
            }
            if (old == null || state.duplicates) {
                long id = state.keyed.insert(binaryKey, data, bucket);
                return new DBFileStorage.Row(id, binaryKey, data, bucket);
            }
            state.keyed.replace(old.id(), data);
            return new DBFileStorage.Row(old.id(), old.key(), data, old.bucket());
        });
        if (row == null) {
            return 1;
        }
        if (flags == SETCURSOR) {
            state.cursor = row;
        }
        return 0;
    }

    private static RuntimeList putWithFlags(RuntimeArray args, int flags) {
        RuntimeHash self = args.get(0).hashDeref();
        Handle state = handle(self);
        if (state.readOnly) {
            return status(readOnly());
        }
        RuntimeScalar key = filter(self, arg(args, 1), STORE_KEY);
        RuntimeScalar value = filter(self, arg(args, 2), STORE_VALUE);
        try {
            return status(state.records == null ? putKeyed(self, key, value, flags)
                    : putRecord(self, key, value, flags, arg(args, 1)));
        } catch (SQLException error) {
            return status(failure(error));
        }
    }

    public static RuntimeList put(RuntimeArray args, int ctx) {
        return putWithFlags(args, arg(args, 3).getInt());
    }

    public static RuntimeList STORE(RuntimeArray args, int ctx) {
        return putWithFlags(args, 0);
    }

    private static RuntimeList delete(RuntimeArray args, int flags) {
        RuntimeHash self = args.get(0).hashDeref();
        Handle state = handle(self);
        if (state.readOnly) {
            return status(readOnly());
        }
        RuntimeScalar key = filter(self, arg(args, 1), STORE_KEY);
        if (flags != 0 && flags != CURSOR) {
            return status(failure("EINVAL", "Unsupported DB_File delete flags"));
        }
        try {
            if (state.records != null) {
                int index = flags == CURSOR ? state.recordCursor : recordIndex(state, key);
                if (index < 0 || index >= state.records.size()) {
                    return status(1);
                }
                state.records.delete(index);
                if (state.recordCursor >= index) {
                    state.recordCursor--;
                }
                return status(0);
            }
            if (flags == CURSOR) {
                if (!state.tree || state.cursor == null) {
                    return status(failure("EINVAL", "DB_File B-tree cursor is not positioned"));
                }
                return status(state.keyed.delete(state.cursor.id()) == 0 ? 1 : 0);
            }
            byte[] binaryKey = bytes(key);
            if (defined(self.get("hash"))) {
                invokeCallback(self, "hash", new RuntimeScalar(binaryKey));
            }
            int removed = state.keyed.inTransaction(() -> {
                if (!defined(self.get("compare"))) {
                    return state.keyed.delete(binaryKey);
                }
                int count = 0;
                for (DBFileStorage.Row row : rows(self)) {
                    if (compare(self, row.key(), binaryKey) == 0) {
                        count += state.keyed.delete(row.id());
                    }
                }
                return count;
            });
            return status(removed == 0 ? 1 : 0);
        } catch (SQLException error) {
            return status(failure(error));
        }
    }

    public static RuntimeList del(RuntimeArray args, int ctx) {
        return delete(args, arg(args, 2).getInt());
    }

    public static RuntimeList DELETE(RuntimeArray args, int ctx) {
        return delete(args, 0);
    }

    private record Entry(RuntimeScalar key, RuntimeScalar value) {}

    private static int order(RuntimeHash self, DBFileStorage.Row first, DBFileStorage.Row second) {
        if (handle(self).tree) {
            int keyOrder = compare(self, first.key(), second.key());
            return keyOrder == 0 ? Long.compare(second.id(), first.id()) : keyOrder;
        }
        int bucket = Long.compare(first.bucket(), second.bucket());
        return bucket == 0 ? Long.compare(first.id(), second.id()) : bucket;
    }

    private static Entry step(RuntimeHash self, RuntimeScalar key, int flags) throws SQLException {
        Handle state = handle(self);
        if (state.records != null) {
            int index = switch (flags) {
                case FIRST -> 0;
                case LAST -> state.records.size() - 1;
                case NEXT -> state.recordCursor + 1;
                case PREV -> state.recordCursor < 0 ? state.records.size() - 1 : state.recordCursor - 1;
                case CURSOR -> recordIndex(state, key);
                default -> throw new IllegalArgumentException("Unsupported DB_File seq flags");
            };
            byte[] data = state.records.get(index);
            if (data == null) {
                return null;
            }
            state.recordCursor = index;
            return new Entry(new RuntimeScalar(index), new RuntimeScalar(data));
        }
        List<DBFileStorage.Row> rows = rows(self);
        if (rows.isEmpty()) {
            return null;
        }
        DBFileStorage.Row row = switch (flags) {
            case FIRST -> rows.getFirst();
            case LAST -> rows.getLast();
            case CURSOR -> {
                if (!state.tree) {
                    throw new IllegalArgumentException("DB_File R_CURSOR requires a B-tree or RECNO database");
                }
                byte[] binaryKey = bytes(key);
                yield rows.stream().filter(item -> compare(self, item.key(), binaryKey) >= 0).findFirst().orElse(null);
            }
            case NEXT -> rows.stream().filter(item -> state.cursor == null || order(self, item, state.cursor) > 0)
                    .findFirst().orElse(null);
            case PREV -> rows.reversed().stream()
                    .filter(item -> state.cursor == null || order(self, item, state.cursor) < 0).findFirst().orElse(null);
            default -> throw new IllegalArgumentException("Unsupported DB_File seq flags");
        };
        if (row == null) {
            return null;
        }
        state.cursor = row;
        return new Entry(new RuntimeScalar(row.key()), new RuntimeScalar(row.value()));
    }

    private static RuntimeList iterate(RuntimeArray args, int flags) {
        RuntimeHash self = args.get(0).hashDeref();
        try {
            Entry entry = step(self, scalarUndef, flags);
            return entry == null ? scalarUndef.getList() : filter(self, entry.key(), FETCH_KEY).getList();
        } catch (SQLException error) {
            failure(error);
            return scalarUndef.getList();
        }
    }

    public static RuntimeList FIRSTKEY(RuntimeArray args, int ctx) {
        return iterate(args, FIRST);
    }

    public static RuntimeList NEXTKEY(RuntimeArray args, int ctx) {
        return iterate(args, NEXT);
    }

    public static RuntimeList seq(RuntimeArray args, int ctx) {
        RuntimeHash self = args.get(0).hashDeref();
        try {
            Entry entry = step(self, filter(self, arg(args, 1), STORE_KEY), arg(args, 3).getInt());
            if (entry == null) {
                return status(1);
            }
            args.get(1).set(filter(self, entry.key(), FETCH_KEY));
            args.get(2).set(filter(self, entry.value(), FETCH_VALUE));
            return status(0);
        } catch (SQLException error) {
            return status(failure(error));
        } catch (IllegalArgumentException error) {
            return status(failure("EINVAL", error.getMessage()));
        }
    }

    public static RuntimeList sync(RuntimeArray args, int ctx) {
        Handle state = handle(args.get(0).hashDeref());
        int flags = arg(args, 1).getInt();
        if (flags != 0 && !(state.records != null && flags == RECNOSYNC)) {
            return status(failure("EINVAL", "Unsupported DB_File sync flags"));
        }
        try {
            if (state.records != null && flags != RECNOSYNC) {
                state.records.sync();
            }
            return status(0);
        } catch (IOException error) {
            return status(failure(error));
        }
    }

    public static RuntimeList fd(RuntimeArray args, int ctx) {
        Handle state = handle(args.get(0).hashDeref());
        if (state.filename == null) {
            return status(failure("EOPNOTSUPP", "In-memory DB_File database has no file descriptor"));
        }
        if (state.fdHandle == null || state.fdHandle.ioHandle == null
                || state.fdHandle.ioHandle instanceof ClosedIOHandle) {
            String mode = state.readOnly ? "<" : "+<";
            RuntimeIO fh = RuntimeIO.open(state.filename.toString(), mode);
            if (fh == null) {
                return status(-1);
            }
            state.fdHandle = fh;
        }
        return status(state.fdHandle.fileno().getInt());
    }

    public static RuntimeList length(RuntimeArray args, int ctx) {
        Handle state = handle(args.get(0).hashDeref());
        return status(state.records == null ? 0 : state.records.size());
    }

    private static RuntimeList addRecords(RuntimeArray args, boolean before) {
        RuntimeHash self = args.get(0).hashDeref();
        Handle state = handle(self);
        if (state.readOnly) {
            return status(readOnly());
        }
        if (state.records == null) {
            return status(failure("EINVAL", "DB_File array methods require a RECNO database"));
        }
        int insertAt = before ? 0 : state.records.size();
        for (int i = 1; i < args.size(); i++) {
            byte[] data = bytes(filter(self, args.get(i), STORE_VALUE));
            if (!state.records.fits(data)) {
                return status(failure("EINVAL", "Value exceeds DB_File fixed record length"));
            }
            state.records.insert(insertAt++, data);
        }
        if (before && state.recordCursor >= 0) {
            state.recordCursor += args.size() - 1;
        }
        return status(0);
    }

    private static RuntimeList removeRecord(RuntimeArray args, boolean first) {
        RuntimeHash self = args.get(0).hashDeref();
        Handle state = handle(self);
        if (state.records == null || state.records.size() == 0 || state.readOnly) {
            if (state.readOnly) {
                readOnly();
            }
            return scalarUndef.getList();
        }
        int index = first ? 0 : state.records.size() - 1;
        RuntimeScalar value = filter(self, new RuntimeScalar(state.records.get(index)), FETCH_VALUE);
        state.records.delete(index);
        if (state.recordCursor >= index) {
            state.recordCursor--;
        }
        return value.getList();
    }

    public static RuntimeList pushRecord(RuntimeArray args, int ctx) { return addRecords(args, false); }
    public static RuntimeList unshiftRecord(RuntimeArray args, int ctx) { return addRecords(args, true); }
    public static RuntimeList popRecord(RuntimeArray args, int ctx) { return removeRecord(args, false); }
    public static RuntimeList shiftRecord(RuntimeArray args, int ctx) { return removeRecord(args, true); }
    public static RuntimeList filter_store_key(RuntimeArray args, int ctx) { return setFilter(args, STORE_KEY); }
    public static RuntimeList filter_store_value(RuntimeArray args, int ctx) { return setFilter(args, STORE_VALUE); }
    public static RuntimeList filter_fetch_key(RuntimeArray args, int ctx) { return setFilter(args, FETCH_KEY); }
    public static RuntimeList filter_fetch_value(RuntimeArray args, int ctx) { return setFilter(args, FETCH_VALUE); }
}
