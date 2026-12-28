package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.ReferenceOperators;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.sqlite.Function;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.Enumeration;
import java.util.Map;
import java.util.Properties;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;

/**
 * DBI (Database Independent Interface) module implementation for PerlonJava.
 * This class provides database connectivity and operations similar to Perl's DBI module.
 * <p>
 * Note: Some methods are defined in src/main/perl/lib/DBI.pm
 */
public class DBI extends PerlModuleBase {

    private static final int DBI_ERROR_CODE = 2000000000;  // Default $DBI::stderr value
    private static final String GENERAL_ERROR_STATE = "S1000";

    /**
     * Constructor initializes the DBI module.
     */
    public DBI() {
        super("DBI", false);
    }

    /**
     * Initializes and registers all DBI methods.
     * This method must be called before using any DBI functionality.
     */
    public static void initialize() {
        // Create new DBI instance
        DBI dbi = new DBI();
        try {
            // Register all supported DBI methods
            dbi.registerMethod("connect", null);
            dbi.registerMethod("prepare", null);
            dbi.registerMethod("execute", null);
            dbi.registerMethod("fetchrow_arrayref", null);
            dbi.registerMethod("fetchrow_hashref", null);
            dbi.registerMethod("rows", null);
            dbi.registerMethod("disconnect", null);
            dbi.registerMethod("finish", null);
            dbi.registerMethod("last_insert_id", null);
            dbi.registerMethod("begin_work", null);
            dbi.registerMethod("commit", null);
            dbi.registerMethod("rollback", null);
            dbi.registerMethod("bind_param", null);
            dbi.registerMethod("bind_param_inout", null);
            dbi.registerMethod("bind_col", null);
            dbi.registerMethod("table_info", null);
            dbi.registerMethod("column_info", null);
            dbi.registerMethod("primary_key_info", null);
            dbi.registerMethod("primary_key", null);
            dbi.registerMethod("foreign_key_info", null);
            dbi.registerMethod("type_info", null);
            dbi.registerMethod("ping", null);
            dbi.registerMethod("available_drivers", null);
            dbi.registerMethod("_jdbc_data_sources", "data_sources", null);
            dbi.registerMethod("get_info", null);
            dbi.registerMethod("_handle_owned_by_current_runtime", null);
            dbi.registerMethod("_jdbc_sqlite_create_function", "sqlite_create_function", null);

            // Keep stable private entry points for the Perl wrappers in DBI.pm.
            // Capturing \&DBI::finish (and the other public names) while the
            // same file replaces those globs is sensitive to compiler/backend
            // materialization order.  Private aliases make the Java-to-Perl
            // handoff explicit and identical for JVM and interpreter code.
            dbi.registerMethod("_jdbc_connect", "connect", null);
            dbi.registerMethod("_jdbc_prepare", "prepare", null);
            dbi.registerMethod("_jdbc_execute", "execute", null);
            dbi.registerMethod("_jdbc_finish", "finish", null);
            dbi.registerMethod("_jdbc_disconnect", "disconnect", null);
            dbi.registerMethod("_jdbc_ping", "ping", null);
            dbi.registerMethod("_jdbc_begin_work", "begin_work", null);
            dbi.registerMethod("_jdbc_commit", "commit", null);
            dbi.registerMethod("_jdbc_rollback", "rollback", null);
            dbi.registerMethod("_jdbc_fetchrow_arrayref", "fetchrow_arrayref", null);
            dbi.registerMethod("_jdbc_fetchrow_hashref", "fetchrow_hashref", null);
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing DBI method: " + e.getMessage());
        }
    }

    /**
     * Executes a DBI operation with standardized error handling.
     *
     * @param operation  The operation to execute
     * @param handle     The database or statement handle for error context
     * @param methodName The name of the method being executed (for error messages)
     * @return RuntimeList result from the operation or error result
     */
    private static RuntimeList executeWithErrorHandling(DBIOperation operation, RuntimeHash handle, String methodName) {
        return executeWithErrorHandling(operation, handle, null, methodName);
    }

    private static RuntimeList executeWithErrorHandling(DBIOperation operation, RuntimeHash handle, RuntimeHash secondHandle, String methodName) {
        try {
            return operation.execute();
        } catch (DBIThreadOwnershipException e) {
            // Ownership violations are unconditional DBI handle errors. They
            // must not be converted into RaiseError/PrintError state.
            throw new PerlCompilerException(e.getMessage());
        } catch (SQLException e) {
            setError(handle, e);
            if (secondHandle != null) setError(secondHandle, e);
        } catch (Exception e) {
            SQLException sqlEx = new SQLException(e.getMessage(), GENERAL_ERROR_STATE, DBI_ERROR_CODE);
            setError(handle, sqlEx);
            if (secondHandle != null) setError(secondHandle, sqlEx);
        }
        RuntimeScalar msg = new RuntimeScalar("DBI " + methodName + " failed: " + getGlobalVariable("DBI::errstr"));
        if (handle.get("RaiseError").getBoolean()) {
            throw new PerlCompilerException(msg.toString());
        }
        if (handle.get("PrintError").getBoolean()) {
            WarnDie.warn(msg, RuntimeScalarCache.scalarEmptyString);
        }
        return new RuntimeList();
    }

    /**
     * Establishes a database connection using the provided credentials.
     *
     * @param args RuntimeArray containing connection parameters:
     *             [0] - DBI object
     *             [1] - DSN (Data Source Name) in format "jdbc:protocol:database:host"
     *             [2] - Username
     *             [3] - Password
     *             [4] - \%attr (optional)
     * @param ctx  Context parameter
     * @return RuntimeList containing database handle (dbh)
     */
    public static RuntimeList connect(RuntimeArray args, int ctx) {
        RuntimeHash dbh = new RuntimeHash();
        String jdbcUrl = args.size() > 1 ? args.get(1).toString() : "";

        return executeWithErrorHandling(() -> {
            // Extract connection parameters from args, defaulting user/pass to empty
            String username = args.size() > 2 ? args.get(2).toString() : "";
            String password = args.size() > 3 ? args.get(3).toString() : "";
            dbh.put("Username", new RuntimeScalar(username));
            dbh.put("Password", new RuntimeScalar(password));
            RuntimeScalar attr = args.size() > 4 ? args.get(4) : new RuntimeScalar();

            // Set dbh attributes. Use `new RuntimeScalar(bool)` (mutable) instead
            // of the shared readonly `scalarTrue`/`scalarFalse`, because user
            // code frequently does `$dbh->{AutoCommit} = 0` and a hash slot
            // holding a readonly scalar triggers "Modification of a read-only
            // value" on direct assignment. Seen in DBIC t/storage/txn.t line 382.
            dbh.put("ReadOnly", new RuntimeScalar(false));
            dbh.put("AutoCommit", new RuntimeScalar(true));
            dbh.put("FetchHashKeyName", new RuntimeScalar("NAME"));

            // Handle credentials file if specified in attributes
            Properties props = new Properties();
            props.setProperty("user", dbh.get("Username").toString());
            props.setProperty("password", dbh.get("Password").toString());

            if (attr.type == RuntimeScalarType.HASHREFERENCE) {
                RuntimeHash attrHash = attr.hashDeref();
                if (attrHash.get("credentials").getDefinedBoolean()) {
                    String credentialsPath = attrHash.get("credentials").toString();
                    props.setProperty("credentials", credentialsPath);
                }
                // add other attributes to dbh
                dbh.setFromList(new RuntimeList(dbh, attrHash));
            }

            // Establish database connection with properties
            Connection conn = DriverManager.getConnection(jdbcUrl, props);

            if (jdbcUrl.toLowerCase().contains("sqlite")) {
                registerSqliteRegexp(conn);
                SQLitePerlTokenizer.install(conn);
            }

            // Remove password from dbh hash
            dbh.delete(new RuntimeScalar("Password"));

            // Create database handle (dbh) hash and store connection
            dbh.put("connection", resourceScalar(conn));
            dbh.put("Active", new RuntimeScalar(true));
            dbh.put("Type", new RuntimeScalar("db"));
            dbh.put("Name", new RuntimeScalar(jdbcUrl));
            dbh.put("jdbc_url", new RuntimeScalar(jdbcUrl));

            // Create blessed reference for Perl compatibility
            // Use createReferenceWithTrackedElements() for Java-created anonymous hashes.
            // createReference() would set localBindingExists=true (designed for `my %hash; \%hash`),
            // which prevents DESTROY from firing via MortalList.flush(). Anonymous hashes
            // created in Java have no Perl lexical variable, so localBindingExists must be false.
            RuntimeScalar dbhRef = ReferenceOperators.bless(dbh.createReferenceWithTrackedElements(), new RuntimeScalar("DBI::db"));
            if (System.getenv("DBI_TRACE_DESTROY") != null) {
                System.err.println("DBI::connect created dbh=" + System.identityHashCode(dbh) + " url=" + jdbcUrl);
            }
            return dbhRef.getList();
        }, dbh, "connect('" + jdbcUrl + "','" + dbh.get("Username") + "',...) failed");
    }

    /**
     * Prepares an SQL statement for execution.
     *
     * @param args RuntimeArray containing:
     *             [0] - Database handle (dbh)
     *             [1] - SQL query string
     *             [2] - \%attr (optional)
     * @param ctx  Context parameter
     * @return RuntimeList containing statement handle (sth)
     */
    public static RuntimeList prepare(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();
        RuntimeHash sth = new RuntimeHash();

        return executeWithErrorHandling(() -> {
            if (args.size() < 2) {
                throw new IllegalStateException("Bad number of arguments for DBI->prepare");
            }

            // Extract database handle and SQL query
            String sql = args.get(1).toString();

            RuntimeScalar attr = args.get(2);   //  \%attr
            if (attr.type != RuntimeScalarType.HASHREFERENCE) {
                attr = new RuntimeHash().createReference();
            }
            // DBI statement handles inherit a defined set of attributes from
            // their parent database handle. Do not copy the whole dbh hash:
            // it contains CachedKids, which would make each cached statement
            // retain the cache (and every sibling statement) after disconnect.
            for (String key : new String[] {
                    "RaiseError", "PrintError", "RaiseWarn", "PrintWarn",
                    "HandleError", "HandleSetErr", "Warn", "LongTruncOk",
                    "ChopBlanks", "AutoCommit", "ReadOnly",
                    "ShowErrorStatement", "FetchHashKeyName", "LongReadLen",
                    "CompatMode", "Taint", "TaintIn", "TaintOut", "RootClass"
            }) {
                if (dbh.containsKey(key)) {
                    sth.put(key, dbh.get(key));
                }
            }
            for (Map.Entry<String, RuntimeScalar> entry : attr.hashDeref().elements.entrySet()) {
                sth.put(entry.getKey(), entry.getValue());
            }

            // sth starts inactive — Active becomes true only after execute() with results.
            // The setFromList above copies dbh's Active=true, which is wrong for sth.
            // Use mutable scalar (not scalarFalse) because Perl code does $sth->{Active} = 0
            sth.put("Active", new RuntimeScalar(false));

            // Get connection from database handle
            Connection conn = connection(dbh, "prepare");

            // Set AutoCommit attribute in case it was changed
            conn.setAutoCommit(dbh.get("AutoCommit").getBoolean());

            // Set ReadOnly attribute in case it was changed
            // Note: SQLite JDBC requires ReadOnly before connection is established;
            // suppress the error here since it's a driver limitation
            try {
                conn.setReadOnly(sth.get("ReadOnly").getBoolean());
            } catch (SQLException ignored) {
                // Some drivers (e.g., SQLite JDBC) can't change ReadOnly after connection
            }

            // Prepare statement
            PreparedStatement stmt = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);

            // Create statement handle (sth) hash
            sth.put("statement", resourceScalar(stmt));
            sth.put("sql", new RuntimeScalar(sql));
            sth.put("Statement", new RuntimeScalar(sql));
            sth.put("Type", new RuntimeScalar("st"));

            // Add NUM_OF_FIELDS by getting metadata
            int numFields = 0;
            try {
                ResultSetMetaData metaData = stmt.getMetaData();
                if (metaData != null) {
                    numFields = metaData.getColumnCount();
                }
            } catch (Exception e) {
                // Some drivers (e.g. sqlite-jdbc) throw on DDL statements
            }
            sth.put("NUM_OF_FIELDS", new RuntimeScalar(numFields));

            // Add NUM_OF_PARAMS by getting parameter count
            int numParams = 0;
            try {
                ParameterMetaData paramMetaData = stmt.getParameterMetaData();
                numParams = paramMetaData.getParameterCount();
            } catch (Exception e) {
                // Some drivers (e.g. sqlite-jdbc) throw on DDL/non-parameterized statements
            }
            sth.put("NUM_OF_PARAMS", new RuntimeScalar(numParams));

            // Do not give a not-yet-returned statement handle a strong edge
            // back to its database handle. Preparing can throw (for example,
            // on invalid SQL); an unreachable partial sth has no Perl owner
            // whose release could retire this edge when graph sweeps are off.
            // The Perl DBI wrapper installs its weak Database back-reference
            // after this method returns.
            sth.put("Database", dbh.createReference());

            // Create blessed reference for statement handle
            RuntimeScalar sthRef = ReferenceOperators.bless(
                    sth.createReferenceWithTrackedElements(), new RuntimeScalar("DBI::st"));

            // Store only the JDBC statement (not the full sth ref) for last_insert_id fallback.
            // Storing sthRef here would create a circular reference (dbh.sth → sth, sth.Database → dbh)
            // that prevents both objects from being garbage collected.
            dbh.put("sth", sth.get("statement"));

            return sthRef.getList();
        }, dbh, "prepare");
    }

    public static RuntimeList last_insert_id(RuntimeArray args, int ctx) {
        // argument can be either a dbh or a sth
        RuntimeHash dbh = args.get(0).hashDeref();
        String type = dbh.get("Type").toString();
        if (!type.equals("db")) {
            dbh = args.get(0).hashDeref().get("Database").hashDeref();
        }

        final RuntimeHash finalDbh = dbh;
        return executeWithErrorHandling(() -> {
            Connection conn = connection(finalDbh, "last_insert_id");

            // Use database-specific SQL to retrieve the last auto-generated ID.
            // This is more reliable than getGeneratedKeys() because it works
            // regardless of which statement was most recently prepared/executed.
            String jdbcUrl = conn.getMetaData().getURL();
            String sql;
            if (jdbcUrl.contains("sqlite")) {
                sql = "SELECT last_insert_rowid()";
            } else if (jdbcUrl.contains("mysql") || jdbcUrl.contains("mariadb")) {
                sql = "SELECT LAST_INSERT_ID()";
            } else if (jdbcUrl.contains("postgresql")) {
                sql = "SELECT lastval()";
            } else {
                // Generic fallback (H2, etc.): use getGeneratedKeys() on the last statement
                // dbh.sth now stores the raw JDBC Statement (not the full sth ref)
                RuntimeScalar stmtScalar = finalDbh.get("sth");
                if (stmtScalar != null && stmtScalar.value instanceof DBIHandleResource<?>) {
                    Statement stmt = resource(finalDbh, stmtScalar,
                            "last_insert_id", Statement.class);
                    ResultSet rs = stmt.getGeneratedKeys();
                    if (rs.next()) {
                        long id = rs.getLong(1);
                        return new RuntimeScalar(id).getList();
                    }
                }
                return scalarUndef.getList();
            }

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                if (rs.next()) {
                    long id = rs.getLong(1);
                    return new RuntimeScalar(id).getList();
                }
            }
            return scalarUndef.getList();
        }, finalDbh, "last_insert_id");
    }

    /**
     * Executes a prepared statement with optional parameters.
     *
     * @param args RuntimeArray containing:
     *             [0] - Statement handle (sth)
     *             [1..n] - Optional bind parameters
     * @param ctx  Context parameter
     * @return RuntimeList containing execution result
     */
    public static RuntimeList execute(RuntimeArray args, int ctx) {
        RuntimeHash sth = args.get(0).hashDeref();
        RuntimeHash dbh = sth.get("Database").hashDeref();

        // Clear previous error state on sth before executing
        setError(sth, null);

        return executeWithErrorHandling(() -> {
            if (args.isEmpty()) {
                throw new IllegalStateException("Bad number of arguments for DBI->execute");
            }

            // Metadata statement handles (from column_info, table_info, etc.)
            // don't have a PreparedStatement — result set is already available
            RuntimeScalar stmtScalar = sth.get("statement");
            if (stmtScalar == null || stmtScalar.type == RuntimeScalarType.UNDEF) {
                // Already "executed" by the metadata method — just return success
                sth.put("Executed", scalarTrue);
                dbh.put("Executed", scalarTrue);
                return new RuntimeScalar(-1).getList();
            }

            // Get prepared statement from statement handle
            PreparedStatement stmt = resource(sth, stmtScalar,
                    "execute", PreparedStatement.class);

            // Detect literal transaction SQL before execution
            // Strip leading comments (-- comment\n) for detection
            String sql = sth.get("sql").toString().trim();
            String strippedSql = sql;
            while (strippedSql.startsWith("--")) {
                int nlIdx = strippedSql.indexOf('\n');
                if (nlIdx >= 0) {
                    strippedSql = strippedSql.substring(nlIdx + 1).trim();
                } else {
                    break;
                }
            }
            String sqlUpper = strippedSql.toUpperCase();
            boolean isBegin = sqlUpper.startsWith("BEGIN");
            boolean isCommit = sqlUpper.startsWith("COMMIT") || sqlUpper.startsWith("END");
            boolean isRollback = sqlUpper.startsWith("ROLLBACK") && !sqlUpper.contains("SAVEPOINT");

            DBIHandleResource<?> connectionResource = connectionResource(dbh, "execute");
            Connection conn = connectionResource.requireCurrentOwner(
                    handleClass(dbh), "execute", Connection.class);

            // Intercept transaction control SQL — use JDBC API instead of executing
            // as SQL, because JDBC drivers (especially SQLite) don't handle literal
            // BEGIN/COMMIT/ROLLBACK properly when autocommit is enabled
            if (isBegin || isCommit || isRollback) {
                if (isBegin) {
                    boolean restoreAutoCommit = dbh.get("AutoCommit").getBoolean();
                    conn.setAutoCommit(false);
                    dbh.put("AutoCommit", new RuntimeScalar(false));
                    connectionResource.restoreAutoCommitAfterTransaction(restoreAutoCommit);
                } else if (isCommit) {
                    finishTransaction(dbh, conn, connectionResource, false);
                } else {
                    finishTransaction(dbh, conn, connectionResource, true);
                }
                sth.put("Executed", scalarTrue);
                dbh.put("Executed", scalarTrue);
                RuntimeHash result = new RuntimeHash();
                result.put("success", scalarTrue);
                result.put("has_resultset", scalarFalse);
                sth.put("execute_result", result.createReference());
                return new RuntimeScalar("0E0").getList();
            }

            // Bind parameters and execute the statement.
            // If the JDBC PreparedStatement is stale (e.g., invalidated by ROLLBACK),
            // re-prepare it and retry once.

            // Close any previous ResultSet to prevent JDBC resource leaks
            RuntimeScalar prevResultRef = sth.get("execute_result");
            if (prevResultRef != null && RuntimeScalarType.isReference(prevResultRef)) {
                try {
                    RuntimeHash prevResult = prevResultRef.hashDeref();
                    RuntimeScalar rsScalar = prevResult.get("resultset");
                    if (rsScalar != null && rsScalar.value instanceof DBIHandleResource<?>) {
                        resource(sth, rsScalar, "execute", ResultSet.class).close();
                    }
                } catch (Exception ignored) {
                    // Best effort — old result set may already be closed
                }
            }

            boolean retried = false;
            boolean hasResultSet = false;
            while (true) {
                try {
                    // Bind parameters to prepared statement
                    if (args.size() > 1) {
                        // Inline parameters passed to execute(@bind_values)
                        for (int i = 1; i < args.size(); i++) {
                            stmt.setObject(i, toJdbcValue(args.get(i)));
                        }
                    } else {
                        // Apply stored bound_params from bind_param() calls
                        RuntimeScalar boundParamsRef = sth.get("bound_params");
                        if (boundParamsRef != null && RuntimeScalarType.isReference(boundParamsRef)) {
                            RuntimeHash boundParams = boundParamsRef.hashDeref();
                            RuntimeScalar boundAttrsRef = sth.get("bound_attrs");
                            RuntimeHash boundAttrs = (boundAttrsRef != null && RuntimeScalarType.isReference(boundAttrsRef))
                                    ? boundAttrsRef.hashDeref() : null;
                            for (RuntimeScalar key : boundParams.keys().elements) {
                                int paramIndex = Integer.parseInt(key.toString());
                                RuntimeScalar val = boundParams.get(key.toString());
                                int sqlType = boundAttrs != null ? extractSqlType(boundAttrs.get(key.toString())) : 0;
                                if ((sqlType == 30 /* SQL_BLOB */
                                        || sqlType == -2 /* SQL_BINARY */
                                        || sqlType == -3 /* SQL_VARBINARY */
                                        || sqlType == -4 /* SQL_LONGVARBINARY */)
                                        && val.type != RuntimeScalarType.UNDEF) {
                                    // Treat each Perl character as a raw byte (ISO-8859-1)
                                    // so binary blobs like Storable::freeze() round-trip
                                    // through JDBC TEXT/BLOB columns without UTF-8 mangling.
                                    String s = val.toString();
                                    stmt.setBytes(paramIndex, s.getBytes(StandardCharsets.ISO_8859_1));
                                } else {
                                    stmt.setObject(paramIndex, toJdbcValue(val));
                                }
                            }
                        }
                    }

                    // Execute the statement and check for result set
                    hasResultSet = stmt.execute();
                    break; // Success — exit retry loop
                } catch (SQLException e) {
                    // SQLite JDBC invalidates PreparedStatements after ROLLBACK.
                    // Re-prepare the statement and retry once.
                    if (!retried && e.getMessage() != null
                            && e.getMessage().contains("not executing")) {
                        retried = true;
                        stmt = conn.prepareStatement(sql);
                        sth.put("statement", resourceScalar(stmt));
                        continue; // Retry with fresh statement
                    }
                    throw e; // Rethrow other errors
                }
            }

            // Create result hash with execution status
            RuntimeHash result = new RuntimeHash();
            result.put("success", new RuntimeScalar(true));
            result.put("has_resultset", new RuntimeScalar(hasResultSet));

            if (hasResultSet) {
                // Store result set if available
                ResultSet rs = stmt.getResultSet();
                result.put("resultset", resourceScalar(rs));

                // Get column metadata
                ResultSetMetaData metaData = rs.getMetaData();
                int columnCount = metaData.getColumnCount();

                // Create arrays for column names
                RuntimeArray columnNames = new RuntimeArray();
                RuntimeArray columnNamesLower = new RuntimeArray();
                RuntimeArray columnNamesUpper = new RuntimeArray();

                // Populate column name arrays
                for (int i = 1; i <= columnCount; i++) {
                    // String name = metaData.getColumnName(i);
                    String name = metaData.getColumnLabel(i);
                    RuntimeArray.push(columnNames, new RuntimeScalar(name));
                    RuntimeArray.push(columnNamesLower, new RuntimeScalar(name.toLowerCase()));
                    RuntimeArray.push(columnNamesUpper, new RuntimeScalar(name.toUpperCase()));
                }

                // Store column name arrays in statement handle
                sth.put("NAME", columnNames.createReference());
                sth.put("NAME_lc", columnNamesLower.createReference());
                sth.put("NAME_uc", columnNamesUpper.createReference());
            }

            sth.put("Executed", scalarTrue);
            dbh.put("Executed", scalarTrue);

            // Set Active based on whether we have results to fetch
            sth.put("Active", new RuntimeScalar(hasResultSet));

            // Store execution result in statement handle
            sth.put("execute_result", result.createReference());

            // Return value per DBI spec:
            // - For DML (INSERT/UPDATE/DELETE): number of rows affected, or "0E0" for 0 rows
            // - For SELECT: "0E0" (true zero; row count is not known until fetching)
            if (hasResultSet) {
                return new RuntimeScalar("0E0").getList();
            } else {
                int updateCount = stmt.getUpdateCount();
                if (updateCount == 0) {
                    return new RuntimeScalar("0E0").getList();
                }
                return new RuntimeScalar(updateCount).getList();
            }
        }, dbh, sth, "execute");
    }

    /**
     * Fetches the next row from a result set as an array.
     *
     * @param args RuntimeArray containing statement handle (sth)
     * @param ctx  Context parameter
     * @return RuntimeList containing row data or empty list if no more rows
     */
    public static RuntimeList fetchrow_arrayref(RuntimeArray args, int ctx) {
        // Get statement handle and result set
        RuntimeHash sth = args.get(0).hashDeref();
        RuntimeHash dbh = sth.get("Database").hashDeref();

        return executeWithErrorHandling(() -> {
            RuntimeHash executeResult = sth.get("execute_result").hashDeref();
            ResultSet rs = resource(sth, executeResult.get("resultset"),
                    "fetchrow_arrayref", ResultSet.class);

            // Fetch next row if available
            if (rs.next()) {
                RuntimeArray row = new RuntimeArray();
                ResultSetMetaData metaData = rs.getMetaData();
                int colCount = metaData.getColumnCount();
                boolean sqliteUnicode = usesSqliteUnicodeStrings(dbh);
                // DBD::SQLite normally returns byte strings. SQLite TEXT can also
                // contain arbitrary bytes, so sqliteTextScalar reads the raw bytes
                // before JDBC's String conversion can replace invalid UTF-8 sequences.
                for (int i = 1; i <= colCount; i++) {
                    Object obj = rs.getObject(i);
                    RuntimeScalar val;
                    if (obj instanceof byte[] bytes) {
                        // BLOB column — preserve bytes 1:1 by stuffing them into
                        // a Java String via ISO-8859-1 and tagging as BYTE_STRING.
                        val = new RuntimeScalar(new String(bytes, StandardCharsets.ISO_8859_1));
                        val.type = RuntimeScalarType.BYTE_STRING;
                    } else if (obj instanceof String && isSqliteConnection(dbh)) {
                        val = sqliteTextScalar(rs, i, sqliteUnicode);
                    } else {
                        val = RuntimeScalar.newScalarOrString(obj);
                        if (!sqliteUnicode && val.type == RuntimeScalarType.STRING && val.value instanceof String s) {
                            byte[] utf8Bytes = s.getBytes(StandardCharsets.UTF_8);
                            val.value = new String(utf8Bytes, StandardCharsets.ISO_8859_1);
                            val.type = RuntimeScalarType.BYTE_STRING;
                        }
                    }
                    RuntimeArray.push(row, val);
                }

                // Update bound columns if any (for bind_columns + fetch pattern)
                RuntimeScalar boundRef = sth.get("bound_columns");
                if (boundRef != null && boundRef.type != RuntimeScalarType.UNDEF) {
                    RuntimeHash boundColumns = boundRef.hashDeref();
                    for (int i = 1; i <= colCount; i++) {
                        RuntimeScalar ref = boundColumns.get(String.valueOf(i));
                        if (ref != null && ref.type != RuntimeScalarType.UNDEF) {
                            // Dereference the scalar ref and set its value
                            ref.scalarDeref().set(row.get(i - 1));
                        }
                    }
                }

                return row.createReference().getList();
            }

            // No more rows — mark statement as inactive (like real DBI)
            sth.put("Active", new RuntimeScalar(false));

            // Return empty array if no more rows
            return new RuntimeList();
        }, dbh, "fetchrow_arrayref");
    }

    /** Like Perl: {@code $sth->{$key} || $sth->{NAME}} for column label arrays. */
    /** Whether SQLite text results should be returned as Perl character strings. */
    private static boolean usesSqliteUnicodeStrings(RuntimeHash dbh) {
        RuntimeScalar sqliteUnicode = dbh.get("sqlite_unicode");
        if (sqliteUnicode != null && sqliteUnicode.getBoolean()) {
            return true;
        }
        // DBD::SQLite 1.68+ uses this mode for valid UTF-8 text while retaining
        // byte-string fallback for invalid UTF-8. Locale::Unicode::Data selects
        // it after connecting to read its bundled CLDR database.
        RuntimeScalar stringMode = dbh.get("sqlite_string_mode");
        if (stringMode != null
                && "DBD::SQLite::Constants::DBD_SQLITE_STRING_MODE_UNICODE_FALLBACK"
                        .equals(stringMode.toString())) {
            // The bundled constant sub can reach a hash assignment as its
            // fully qualified name on the interpreter/JVM Perl frontend.
            return true;
        }
        return stringMode != null && stringMode.getInt() == 5;
    }

    private static boolean isSqliteConnection(RuntimeHash dbh) {
        RuntimeScalar jdbcUrl = dbh.get("jdbc_url");
        if (jdbcUrl == null) {
            jdbcUrl = dbh.get("Name");
        }
        return jdbcUrl != null && jdbcUrl.toString().toLowerCase().startsWith("jdbc:sqlite:");
    }

    /**
     * SQLite TEXT can contain arbitrary bytes despite its storage class. JDBC's
     * getObject() decodes those bytes as UTF-8 and replaces invalid sequences;
     * fetch the raw column bytes so DBD::SQLite's byte-string behavior is kept.
     */
    private static RuntimeScalar sqliteTextScalar(ResultSet rs, int column, boolean sqliteUnicode)
            throws SQLException {
        byte[] bytes = rs.getBytes(column);
        if (!sqliteUnicode) {
            return new RuntimeScalar(bytes);
        }
        try {
            CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return new RuntimeScalar(decoded.toString());
        } catch (CharacterCodingException invalidUtf8) {
            return new RuntimeScalar(bytes);
        }
    }

    private static RuntimeArray columnNamesAttribute(RuntimeHash sth, String key) {
        if (sth == null) {
            return null;
        }
        String[] tryKeys = "NAME".equals(key) ? new String[] {"NAME"} : new String[] {key, "NAME"};
        for (String k : tryKeys) {
            RuntimeScalar ref = sth.get(k);
            if (ref == null || ref.type == RuntimeScalarType.UNDEF) {
                continue;
            }
            RuntimeArray arr = ref.arrayDeref();
            if (arr != null && !arr.isEmpty()) {
                return arr;
            }
        }
        return null;
    }

    /**
     * Fetches the next row from a result set as a hash reference.
     *
     * @param args RuntimeArray containing statement handle (sth)
     * @param ctx  Context parameter
     * @return RuntimeList containing row data as hash reference or empty hash if no more rows
     */
    public static RuntimeList fetchrow_hashref(RuntimeArray args, int ctx) {
        RuntimeHash sth = args.get(0).hashDeref();
        RuntimeHash dbh = sth.get("Database").hashDeref();

        return executeWithErrorHandling(() -> {
            // Handle pre-fetched rows (from PRAGMA-based column_info, etc.)
            RuntimeScalar pragmaRows = sth.get("_pragma_rows");
            if (pragmaRows != null && pragmaRows.type != RuntimeScalarType.UNDEF) {
                RuntimeArray rows = pragmaRows.arrayDeref();
                int idx = sth.get("_pragma_idx").getInt();
                if (idx < rows.size()) {
                    sth.put("_pragma_idx", new RuntimeScalar(idx + 1));
                    RuntimeHash row = rows.get(idx).hashDeref();
                    return row.createReference().getList();
                }
                return scalarUndef.getList();
            }

            RuntimeHash executeResult = sth.get("execute_result").hashDeref();
            ResultSet rs = resource(sth, executeResult.get("resultset"),
                    "fetchrow_hashref", ResultSet.class);

            // Fetch next row if available
            if (rs.next()) {
                RuntimeHash row = new RuntimeHash();
                ResultSetMetaData metaData = rs.getMetaData();

                // Match DBI.pm: fetchrow_hashref($sth, $name) reads $sth->{$name || FetchHashKeyName || 'NAME'}
                String nameStyle = null;
                if (args.size() > 1) {
                    RuntimeScalar nameArg = args.get(1);
                    if (nameArg != null && nameArg.type != RuntimeScalarType.UNDEF) {
                        String explicit = nameArg.toString();
                        if (explicit != null && !explicit.isEmpty()) {
                            nameStyle = explicit;
                        }
                    }
                }
                if (nameStyle == null) {
                    RuntimeScalar fk = sth.get("FetchHashKeyName");
                    if (fk != null && fk.type != RuntimeScalarType.UNDEF) {
                        String s = fk.toString();
                        if (!s.isEmpty()) {
                            nameStyle = s;
                        }
                    }
                }
                if (nameStyle == null) {
                    nameStyle = "NAME";
                }
                int colCount = metaData.getColumnCount();
                boolean sqliteUnicode = usesSqliteUnicodeStrings(dbh);
                RuntimeArray columnNames = columnNamesAttribute(sth, nameStyle);
                if (columnNames == null || columnNames.size() < colCount) {
                    throw new IllegalStateException(
                            "fetchrow_hashref: missing column NAME list for key \"" + nameStyle + "\"");
                }

                // For each column, add column name -> value pair to hash.
                // Use the same raw-byte handling as fetchrow_arrayref for SQLite TEXT.
                for (int i = 1; i <= colCount; i++) {
                    String columnName = columnNames.get(i - 1).toString();
                    Object value = rs.getObject(i);
                    RuntimeScalar val;
                    if (value instanceof byte[] bytes) {
                        val = new RuntimeScalar(new String(bytes, StandardCharsets.ISO_8859_1));
                        val.type = RuntimeScalarType.BYTE_STRING;
                    } else if (value instanceof String && isSqliteConnection(dbh)) {
                        val = sqliteTextScalar(rs, i, sqliteUnicode);
                    } else {
                        val = RuntimeScalar.newScalarOrString(value);
                        if (!sqliteUnicode && val.type == RuntimeScalarType.STRING && val.value instanceof String s) {
                            byte[] utf8Bytes = s.getBytes(StandardCharsets.UTF_8);
                            val.value = new String(utf8Bytes, StandardCharsets.ISO_8859_1);
                            val.type = RuntimeScalarType.BYTE_STRING;
                        }
                    }
                    row.put(columnName, val);
                }

                // Create reference for hash
                RuntimeScalar rowRef = row.createReference();
                return rowRef.getList();
            }

            // No more rows — mark statement as inactive (like real DBI)
            sth.put("Active", new RuntimeScalar(false));

            // Return undef if no more rows
            return scalarUndef.getList();
        }, dbh, "fetchrow_hashref");
    }

    /**
     * Returns the number of rows affected by the last statement execution.
     *
     * @param args RuntimeArray containing statement handle (sth)
     * @param ctx  Context parameter
     * @return RuntimeList containing row count (-1 if not available)
     */
    public static RuntimeList rows(RuntimeArray args, int ctx) {
        RuntimeHash sth = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.isEmpty()) {
                throw new IllegalStateException("Bad number of arguments for DBI->rows");
            }

            // Get statement handle
            PreparedStatement stmt = resource(sth, sth.get("statement"),
                    "rows", PreparedStatement.class);
            int rowCount = -1;

            // Try to get update count for DML operations
            try {
                rowCount = stmt.getUpdateCount();
            } catch (SQLException e) {
                return new RuntimeArray(new RuntimeScalar(-1)).getList();
            }

            // For SELECT queries, try to get result set row count
            if (rowCount == -1 && sth.elements.containsKey("resultset")) {
                ResultSet rs = resource(sth, sth.get("resultset"),
                        "rows", ResultSet.class);
                try {
                    // Move to last row to get total count
                    if (rs.last()) {
                        rowCount = rs.getRow();
                        // Reset cursor position
                        rs.beforeFirst();
                    }
                } catch (SQLException e) {
                    rowCount = -1;
                }
            }

            return new RuntimeArray(new RuntimeScalar(rowCount)).getList();
        }, sth, "rows");
    }

    /**
     * Closes the database connection and marks it as inactive.
     *
     * @param args RuntimeArray containing database handle (dbh)
     * @param ctx  Context parameter
     * @return RuntimeList containing empty hash reference
     */
    public static RuntimeList disconnect(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            Connection conn = connection(dbh, "disconnect");

            try {
                conn.close();
            } finally {
                SQLitePerlTokenizer.remove(conn);
            }
            dbh.put("Active", new RuntimeScalar(false));

            return new RuntimeHash().createReference().getList();
        }, dbh, "disconnect");
    }

    /**
     * Finishes a statement handle: drops any open {@link ResultSet} but keeps the
     * {@link PreparedStatement} usable for subsequent {@code execute()} calls.
     * <p>
     * Closing the JDBC {@code PreparedStatement} here breaks real DBI semantics and
     * modules that recycle handles (DBIx::Simple statement cache, etc.). Perl's driver
     * finish ends the active cursor, not the lifetime of the prepared statement.
     *
     * @param args RuntimeArray containing:
     *             [0] - Statement handle (sth)
     * @param ctx  Context parameter
     * @return RuntimeList containing true (1)
     */
    public static RuntimeList finish(RuntimeArray args, int ctx) {
        RuntimeHash sth = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            // Validate the statement owner even when no cursor is active. Native
            // DBI rejects finish() on an inherited handle unconditionally.
            RuntimeScalar statementSlot = sth.get("statement");
            if (statementSlot != null
                    && statementSlot.value instanceof DBIHandleResource<?>) {
                resource(sth, statementSlot, "finish", PreparedStatement.class);
            }
            RuntimeScalar prevResultRef = sth.get("execute_result");
            if (prevResultRef != null && RuntimeScalarType.isReference(prevResultRef)) {
                try {
                    RuntimeHash prevResult = prevResultRef.hashDeref();
                    RuntimeScalar rsScalar = prevResult.get("resultset");
                    if (rsScalar != null && rsScalar.value instanceof DBIHandleResource<?>) {
                        ResultSet rs = resource(sth, rsScalar, "finish", ResultSet.class);
                        if (!rs.isClosed()) rs.close();
                    }
                } catch (DBIThreadOwnershipException e) {
                    throw e;
                } catch (Exception ignored) {
                    // Best effort — cursor may already be closed.
                }
            }
            sth.put("Active", new RuntimeScalar(false));
            return new RuntimeScalar(1).getList();
        }, sth, "finish");
    }

    /**
     * Internal method to set error information on a handle.
     *
     * @param handle    The database or statement handle
     * @param exception The SQL exception that occurred
     */
    /**
     * Extracts a SQL type code from a bind_param attribute argument.
     * Real DBI accepts either a plain integer (e.g. SQL_BLOB == 30) or a
     * hashref with a TYPE key. Returns 0 if no type is set.
     */
    private static int extractSqlType(RuntimeScalar attr) {
        if (attr == null || attr.type == RuntimeScalarType.UNDEF) return 0;
        if (RuntimeScalarType.isReference(attr)) {
            RuntimeHash h = attr.hashDeref();
            RuntimeScalar t = h.get("TYPE");
            if (t != null && t.type != RuntimeScalarType.UNDEF) return t.getInt();
            return 0;
        }
        return attr.getInt();
    }

    /**
     * Converts a RuntimeScalar to a JDBC-compatible Java object.
     * <p>
     * Handles type conversion:
     * - INTEGER → Long (preserves exact integer values)
     * - DOUBLE → Long if whole number, else Double (matches Perl's stringification: 10.0 → "10")
     * - UNDEF → null (SQL NULL)
     * - STRING → String
     * - BYTE_STRING → String for valid UTF-8 bytes, byte[] for binary bytes
     * - References/blessed objects → String via toString() (triggers overload "" if present)
     */
    private static Object toJdbcValue(RuntimeScalar scalar) {
        if (scalar == null) return null;
        return switch (scalar.type) {
            case RuntimeScalarType.INTEGER -> scalar.value;
            case RuntimeScalarType.DOUBLE -> {
                double d = scalar.getDouble();
                // If the double is a whole number that fits in long, pass as Long
                // This matches Perl's stringification: 10.0 → "10"
                if (d == Math.floor(d) && !Double.isInfinite(d) && !Double.isNaN(d)
                        && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                    yield (long) d;
                }
                yield scalar.value;
            }
            case RuntimeScalarType.UNDEF -> null;
            case RuntimeScalarType.STRING -> scalar.value;
            case RuntimeScalarType.BYTE_STRING -> {
                // BYTE_STRING values may contain UTF-8 encoded data (from utf8::encode,
                // e.g., via DBIx::Class::UTF8Columns::store_column). In Perl 5, these
                // raw bytes go to DBD::SQLite which stores them as-is. JDBC works at the
                // character level, so we need to UTF-8 decode the bytes to get the actual
                // characters before passing to JDBC. This ensures that on fetch (where we
                // UTF-8 encode the result), the original bytes are recovered:
                //   INSERT: bytes → UTF-8 decode → chars → JDBC → SQLite
                //   SELECT: SQLite → JDBC → chars → UTF-8 encode → bytes (same)
                //
                // If the bytes are not valid UTF-8, pass them as bytes. Passing the
                // ISO-8859-1 carrier String to JDBC makes drivers encode high bytes as
                // UTF-8 text, corrupting binary payloads such as Storable streams.
                String s = (String) scalar.value;
                byte[] rawBytes = s.getBytes(StandardCharsets.ISO_8859_1);
                String decoded = new String(rawBytes, StandardCharsets.UTF_8);
                // Check if decoding introduced replacement characters (U+FFFD),
                // which indicates the bytes were not valid UTF-8
                if (decoded.indexOf('\uFFFD') < 0) {
                    yield decoded;
                } else {
                    yield rawBytes;
                }
            }
            default -> scalar.toString(); // Triggers overload "" for blessed refs
        };
    }

    /**
     * Normalizes JDBC error messages to match native driver format.
     * JDBC drivers (especially SQLite) wrap error messages with extra context:
     *   "[SQLITE_MISMATCH] Data type mismatch (datatype mismatch)"
     * Native drivers return just the core message:
     *   "datatype mismatch"
     * This method extracts the parenthesized message if present.
     */
    private static String normalizeErrorMessage(String message) {
        if (message == null) return null;
        // Match pattern: "[CODE] Description (actual message)" -> "actual message"
        // The parenthesized part at the end is the native error message
        int lastOpen = message.lastIndexOf('(');
        int lastClose = message.lastIndexOf(')');
        if (lastOpen >= 0 && lastClose > lastOpen && message.startsWith("[")) {
            return message.substring(lastOpen + 1, lastClose);
        }
        return message;
    }

    private static void setError(RuntimeHash handle, SQLException exception) {
        if (exception != null) {
            handle.put("err", new RuntimeScalar(exception.getErrorCode()));
            handle.put("errstr", new RuntimeScalar(normalizeErrorMessage(exception.getMessage())));
            handle.put("state", new RuntimeScalar(exception.getSQLState() != null ?
                    exception.getSQLState() : GENERAL_ERROR_STATE));
        } else {
            // Clear error state
            handle.put("err", scalarUndef);
            handle.put("errstr", scalarUndef);
            handle.put("state", new RuntimeScalar("00000"));
        }
        getGlobalVariable("DBI::err").set(handle.get("err"));
        getGlobalVariable("DBI::errstr").set(handle.get("errstr"));
    }

    private static RuntimeScalar resourceScalar(Object resource) {
        return new RuntimeScalar(DBIHandleResource.owned(resource));
    }

    private static Connection connection(RuntimeHash handle, String operation) {
        return connectionResource(handle, operation).requireCurrentOwner(
                handleClass(handle), operation, Connection.class);
    }

    private static DBIHandleResource<?> connectionResource(RuntimeHash handle, String operation) {
        RuntimeScalar slot = handle.get("connection");
        if (slot == null || !(slot.value instanceof DBIHandleResource<?> owned)) {
            throw new IllegalStateException("DBI " + operation + " has no active JDBC resource");
        }
        return owned;
    }

    private static void finishTransaction(
            RuntimeHash dbh,
            Connection conn,
            DBIHandleResource<?> connectionResource,
            boolean rollback) throws SQLException {
        if (rollback) conn.rollback();
        else conn.commit();

        if (connectionResource.shouldRestoreAutoCommitAfterTransaction()) {
            conn.setAutoCommit(true);
            dbh.put("AutoCommit", new RuntimeScalar(true));
        }
        connectionResource.clearTransactionAutoCommitRestore();
    }

    private static <T> T resource(
            RuntimeHash handle, RuntimeScalar slot, String operation, Class<T> expectedType) {
        if (slot == null || !(slot.value instanceof DBIHandleResource<?> owned)) {
            throw new IllegalStateException("DBI " + operation + " has no active JDBC resource");
        }
        return expectedType.cast(owned.requireCurrentOwner(
                handleClass(handle), operation, expectedType));
    }

    private static String handleClass(RuntimeHash handle) {
        if (handle != null && handle.blessId != 0) {
            String className = NameNormalizer.getBlessStr(handle.blessId);
            if (className != null && !className.isEmpty()) return className;
        }
        String type = handle == null ? "" : handle.get("Type").toString();
        return "st".equals(type) ? "DBI::st" : "DBI::db";
    }

    /** Used by Perl-level DESTROY to avoid touching inherited native handles. */
    public static RuntimeList _handle_owned_by_current_runtime(RuntimeArray args, int ctx) {
        if (args.isEmpty() || !RuntimeScalarType.isReference(args.get(0))) {
            return scalarFalse.getList();
        }
        RuntimeHash handle = args.get(0).hashDeref();
        RuntimeScalar slot = handle.get("connection");
        if (slot == null || !(slot.value instanceof DBIHandleResource<?>)) {
            slot = handle.get("statement");
        }
        if ((slot == null || !(slot.value instanceof DBIHandleResource<?>))) {
            RuntimeScalar resultRef = handle.get("execute_result");
            if (resultRef != null && RuntimeScalarType.isReference(resultRef)) {
                slot = resultRef.hashDeref().get("resultset");
            }
        }
        boolean owned = slot != null
                && slot.value instanceof DBIHandleResource<?> resource
                && resource.isOwnedByCurrentRuntime();
        return new RuntimeScalar(owned).getList();
    }

    public static RuntimeList begin_work(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            // Perl 5 DBI: begin_work throws if AutoCommit is already off
            // (i.e., a transaction is already in progress)
            RuntimeScalar ac = dbh.get("AutoCommit");
            if (ac != null && !ac.getBoolean()) {
                throw new RuntimeException("begin_work invalidates a transaction already in progress");
            }
            DBIHandleResource<?> connectionResource = connectionResource(dbh, "begin_work");
            Connection conn = connectionResource.requireCurrentOwner(
                    handleClass(dbh), "begin_work", Connection.class);
            conn.setAutoCommit(false);
            dbh.put("AutoCommit", new RuntimeScalar(false));
            connectionResource.restoreAutoCommitAfterTransaction(true);
            return scalarTrue.getList();
        }, dbh, "begin_work");
    }

    public static RuntimeList commit(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            DBIHandleResource<?> connectionResource = connectionResource(dbh, "commit");
            Connection conn = connectionResource.requireCurrentOwner(
                    handleClass(dbh), "commit", Connection.class);
            finishTransaction(dbh, conn, connectionResource, false);
            return scalarTrue.getList();
        }, dbh, "commit");
    }

    public static RuntimeList rollback(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            DBIHandleResource<?> connectionResource = connectionResource(dbh, "rollback");
            Connection conn = connectionResource.requireCurrentOwner(
                    handleClass(dbh), "rollback", Connection.class);
            finishTransaction(dbh, conn, connectionResource, true);
            return scalarTrue.getList();
        }, dbh, "rollback");
    }

    public static RuntimeList bind_param(RuntimeArray args, int ctx) {
        RuntimeHash sth = args.get(0).hashDeref();
        RuntimeHash dbh = sth.get("Database").hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.size() < 3) {
                throw new IllegalStateException("Bad number of arguments for DBI->bind_param");
            }

            int paramIndex = args.get(1).getInt();
            RuntimeScalar paramValue = args.get(2);

            // Store bound parameters for later use (applied during execute())
            // Use set() to copy both type and value, preserving BYTE_STRING type
            // which is needed for correct UTF-8 round-tripping in toJdbcValue().
            RuntimeHash boundParams = sth.get("bound_params") != null ?
                    sth.get("bound_params").hashDeref() : new RuntimeHash();
            RuntimeScalar copy = new RuntimeScalar();
            copy.set(paramValue);
            boundParams.put(String.valueOf(paramIndex), copy);
            sth.put("bound_params", boundParams.createReference());

            // Store bind attributes if provided (4th arg is attrs hashref or type int)
            if (args.size() >= 4) {
                RuntimeHash boundAttrs = sth.get("bound_attrs") != null ?
                        sth.get("bound_attrs").hashDeref() : new RuntimeHash();
                boundAttrs.put(String.valueOf(paramIndex), args.get(3));
                sth.put("bound_attrs", boundAttrs.createReference());
            }

            // Don't call stmt.setObject() here - params are applied in execute()
            return scalarTrue.getList();
        }, dbh, "bind_param");
    }

    public static RuntimeList bind_param_inout(RuntimeArray args, int ctx) {
        RuntimeHash sth = args.get(0).hashDeref();
        RuntimeHash dbh = sth.get("Database").hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.size() < 3) {
                throw new IllegalStateException("Bad number of arguments for DBI->bind_param_inout");
            }

            int paramIndex = args.get(1).getInt();
            RuntimeScalar valueRef = args.get(2);

            // Store bound parameters for later use (applied during execute())
            RuntimeHash boundParams = sth.get("bound_params") != null ?
                    sth.get("bound_params").hashDeref() : new RuntimeHash();
            boundParams.put(String.valueOf(paramIndex), valueRef);
            sth.put("bound_params", boundParams.createReference());

            // Don't call stmt.setObject() here - params are applied in execute()
            return scalarTrue.getList();
        }, dbh, "bind_param_inout");
    }

    public static RuntimeList bind_col(RuntimeArray args, int ctx) {
        RuntimeHash sth = args.get(0).hashDeref();
        RuntimeHash dbh = sth.get("Database").hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.size() < 2) {
                throw new IllegalStateException("Bad number of arguments for DBI->bind_col");
            }

            int colIndex = args.get(1).getInt();
            RuntimeScalar valueRef = args.size() > 2 ? args.get(2) : null;

            // Store bound columns for later use
            RuntimeHash boundColumns = sth.get("bound_columns") != null ?
                    sth.get("bound_columns").hashDeref() : new RuntimeHash();
            boundColumns.put(String.valueOf(colIndex), valueRef);
            sth.put("bound_columns", boundColumns.createReference());

            return scalarTrue.getList();
        }, dbh, "bind_col");
    }

    public static RuntimeList table_info(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            Connection conn = connection(dbh, "table_info");
            DatabaseMetaData metaData = conn.getMetaData();

            // Treat undef/empty as null so JDBC drivers apply their default
            // matching ("any") instead of looking for a literal empty string.
            String catalog = (args.size() > 1 && args.get(1).getDefinedBoolean()) ? args.get(1).toString() : null;
            String schema  = (args.size() > 2 && args.get(2).getDefinedBoolean()) ? args.get(2).toString() : null;
            String table   = (args.size() > 3 && args.get(3).getDefinedBoolean()) ? args.get(3).toString() : "%";
            String type    = (args.size() > 4 && args.get(4).getDefinedBoolean()) ? args.get(4).toString() : null;

            // Real DBI accepts a comma-separated list of types like "TABLE,VIEW".
            // JDBC's getTables() takes a String[] of types instead.
            String[] types = null;
            if (type != null && !type.isEmpty()) {
                types = type.split("\\s*,\\s*");
            }
            ResultSet rs = metaData.getTables(catalog, schema, table, types);

            // Create statement handle for results
            RuntimeHash sth = createMetadataResultSet(dbh, rs);
            RuntimeScalar sthRef = metadataStatementReference(sth);
            return sthRef.getList();
        }, dbh, "table_info");
    }

    public static RuntimeList column_info(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.size() < 4) {
                throw new IllegalStateException("Bad number of arguments for DBI->column_info");
            }

            Connection conn = connection(dbh, "column_info");
            String table = args.get(3).toString();

            // For SQLite, use PRAGMA table_info() to preserve original type case
            // (JDBC getColumns() uppercases type names like varchar -> VARCHAR)
            String jdbcUrl = conn.getMetaData().getURL();
            if (jdbcUrl.contains("sqlite")) {
                return columnInfoViaPragma(dbh, conn, table);
            }

            DatabaseMetaData metaData = conn.getMetaData();

            // Handle undef args: pass null to JDBC (means "any") instead of ""
            String catalog = args.get(1).type == RuntimeScalarType.UNDEF ? null : args.get(1).toString();
            String schema = args.get(2).type == RuntimeScalarType.UNDEF ? null : args.get(2).toString();
            String column = args.size() > 4 ? args.get(4).toString() : "%";

            ResultSet rs = metaData.getColumns(catalog, schema, table, column);

            RuntimeHash sth = createMetadataResultSet(dbh, rs);
            RuntimeScalar sthRef = metadataStatementReference(sth);
            return sthRef.getList();
        }, dbh, "column_info");
    }

    /**
     * SQLite-specific column_info using PRAGMA table_info().
     * Preserves original type case from CREATE TABLE (e.g., "varchar" not "VARCHAR").
     * Returns a pre-populated sth with DBI-standard column names.
     */
    private static RuntimeList columnInfoViaPragma(RuntimeHash dbh, Connection conn, String table) throws SQLException {
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + quoteSqliteIdentifier(table) + ")");

        // Build arrays of rows matching DBI column_info format
        RuntimeArray rows = new RuntimeArray();
        while (rs.next()) {
            RuntimeHash row = new RuntimeHash();
            String colName = rs.getString("name");
            String declType = rs.getString("type");
            int notNull = rs.getInt("notnull");
            String dfltValue = rs.getString("dflt_value");
            int pk = rs.getInt("pk");

            // Parse declared type: "varchar(100)" -> type="varchar", size=100
            String typeName = declType;
            String columnSize = null;
            if (declType != null) {
                int parenIdx = declType.indexOf('(');
                if (parenIdx >= 0) {
                    typeName = declType.substring(0, parenIdx);
                    int closeIdx = declType.indexOf(')', parenIdx);
                    if (closeIdx > parenIdx) {
                        columnSize = declType.substring(parenIdx + 1, closeIdx);
                    }
                }
            }

            row.put("COLUMN_NAME", new RuntimeScalar(colName));
            row.put("TYPE_NAME", new RuntimeScalar(typeName != null ? typeName : ""));
            row.put("COLUMN_SIZE", columnSize != null ? new RuntimeScalar(columnSize) : scalarUndef);
            // DBI NULLABLE: 0=not nullable, 1=nullable, 2=unknown
            row.put("NULLABLE", new RuntimeScalar(notNull != 0 ? 0 : 1));
            row.put("COLUMN_DEF", dfltValue != null ? new RuntimeScalar(dfltValue) : scalarUndef);
            row.put("ORDINAL_POSITION", new RuntimeScalar(rs.getInt("cid") + 1));

            RuntimeArray.push(rows, row.createReference());
        }
        rs.close();
        stmt.close();

        // Create a synthetic sth that yields these rows via fetchrow_hashref
        RuntimeHash sth = new RuntimeHash();
        sth.put("Database", dbh.createReference());
        sth.put("Type", new RuntimeScalar("st"));
        sth.put("Active", new RuntimeScalar(true));
        sth.put("Executed", scalarTrue);

        // Inherit error handling and fetch settings from dbh
        RuntimeScalar raiseError = dbh.get("RaiseError");
        if (raiseError != null) sth.put("RaiseError", raiseError);
        RuntimeScalar printError = dbh.get("PrintError");
        if (printError != null) sth.put("PrintError", printError);

        // Store pre-fetched rows for iteration
        sth.put("_pragma_rows", rows.createReference());
        sth.put("_pragma_idx", new RuntimeScalar(0));

        // Set up column names for the result set
        String[] colNames = {"COLUMN_NAME", "TYPE_NAME", "COLUMN_SIZE", "NULLABLE", "COLUMN_DEF", "ORDINAL_POSITION"};
        RuntimeArray names = new RuntimeArray();
        RuntimeArray namesLc = new RuntimeArray();
        RuntimeArray namesUc = new RuntimeArray();
        for (String n : colNames) {
            RuntimeArray.push(names, new RuntimeScalar(n));
            RuntimeArray.push(namesLc, new RuntimeScalar(n.toLowerCase()));
            RuntimeArray.push(namesUc, new RuntimeScalar(n.toUpperCase()));
        }
        sth.put("NAME", names.createReference());
        sth.put("NAME_lc", namesLc.createReference());
        sth.put("NAME_uc", namesUc.createReference());
        sth.put("NUM_OF_FIELDS", new RuntimeScalar(colNames.length));

        // Create a dummy execute_result with no JDBC resultset
        RuntimeHash result = new RuntimeHash();
        result.put("success", scalarTrue);
        result.put("has_resultset", scalarTrue);
        sth.put("execute_result", result.createReference());

        RuntimeScalar sthRef = metadataStatementReference(sth);
        return sthRef.getList();
    }

    private static String quoteSqliteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /** Register SQLite's REGEXP operator using PerlOnJava's Perl regex engine. */
    private static void registerSqliteRegexp(Connection conn) throws SQLException {
        Function.create(conn, "regexp", new Function() {
            @Override
            protected void xFunc() throws SQLException {
                // SQLite rewrites "value REGEXP pattern" to regexp(pattern, value).
                String pattern = value_text(0);
                String value = value_text(1);
                if (pattern == null || value == null) {
                    result();
                    return;
                }
                try {
                    RuntimeScalar regex = RuntimeRegex.compile(pattern, "").createReference();
                    RuntimeBase matched = RuntimeRegex.matchRegex(
                            regex, new RuntimeScalar(value), RuntimeContextType.SCALAR);
                    result(matched.scalar().getBoolean() ? 1 : 0);
                } catch (RuntimeException e) {
                    error(e.getMessage() == null ? "Invalid regular expression" : e.getMessage());
                }
            }
        }, 2);
    }

    /** Register a Perl callback as a connection-local SQLite scalar function. */
    public static RuntimeList sqlite_create_function(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();
        return executeWithErrorHandling(() -> {
            if (args.size() < 4) {
                throw new IllegalArgumentException("sqlite_create_function requires name, arity, and callback");
            }
            String functionName = args.get(1).toString();
            int numArgs = args.get(2).getInt();
            RuntimeScalar callback = args.get(3);
            if (functionName.isEmpty()) {
                throw new IllegalArgumentException("sqlite_create_function requires a non-empty name");
            }
            if (numArgs < -1 || numArgs > 127) {
                throw new IllegalArgumentException("sqlite_create_function arity must be between -1 and 127");
            }
            if (callback.type != RuntimeScalarType.CODE || !(callback.value instanceof RuntimeCode)) {
                throw new IllegalArgumentException("sqlite_create_function callback must be a code reference");
            }

            RuntimeScalar boundCallback = NetSSLeay.bindNativeCallback(callback);
            Function.create(connection(dbh, "sqlite_create_function"), functionName,
                    new Function() {
                        @Override
                        protected void xFunc() throws SQLException {
                            RuntimeArray callbackArgs = new RuntimeArray();
                            for (int i = 0; i < args(); i++) {
                                RuntimeScalar value;
                                switch (value_type(i)) {
                                    case 1 -> value = new RuntimeScalar(value_long(i));
                                    case 2 -> value = new RuntimeScalar(value_double(i));
                                    case 4 -> value = new RuntimeScalar(value_blob(i));
                                    case 5 -> value = new RuntimeScalar();
                                    default -> value = new RuntimeScalar(value_text(i));
                                }
                                RuntimeArray.push(callbackArgs, value);
                            }

                            try {
                                RuntimeList result = RuntimeCode.apply(
                                        boundCallback, callbackArgs, RuntimeContextType.SCALAR);
                                RuntimeScalar value = result.scalar();
                                switch (value.type) {
                                    case RuntimeScalarType.UNDEF -> result();
                                    case RuntimeScalarType.INTEGER -> result(value.getLong());
                                    case RuntimeScalarType.DOUBLE -> result(value.getDouble());
                                    case RuntimeScalarType.BOOLEAN -> result(value.getBoolean() ? 1 : 0);
                                    case RuntimeScalarType.BYTE_STRING -> result(value.value instanceof byte[] bytes
                                            ? bytes : value.toString().getBytes(StandardCharsets.UTF_8));
                                    default -> result(value.toString());
                                }
                            } catch (RuntimeException e) {
                                String message = e.getMessage();
                                error(message == null ? "Perl SQLite callback failed" : message);
                            }
                        }
                    }, numArgs);
            return new RuntimeScalar(1).getList();
        }, dbh, "sqlite_create_function");
    }

    public static RuntimeList primary_key_info(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.size() < 4) {
                throw new IllegalStateException("Bad number of arguments for DBI->primary_key_info");
            }

            Connection conn = connection(dbh, "primary_key_info");
            DatabaseMetaData metaData = conn.getMetaData();

            String catalog = metadataPattern(args.get(1));
            String schema = metadataPattern(args.get(2));
            String table = args.get(3).toString();

            ResultSet rs = metaData.getPrimaryKeys(catalog, schema, table);

            RuntimeHash sth = createMetadataResultSet(dbh, rs);
            RuntimeScalar sthRef = metadataStatementReference(sth);
            return sthRef.getList();
        }, dbh, "primary_key_info");
    }

    /**
     * DBI convenience method returning only the primary-key column names.
     * Unlike JDBC, DBI callers conventionally pass undef for catalog and
     * schema; those values must reach DatabaseMetaData as null rather than
     * the empty string.
     */
    public static RuntimeList primary_key(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.size() < 4) {
                throw new IllegalStateException("Bad number of arguments for DBI->primary_key");
            }

            Connection conn = connection(dbh, "primary_key");
            DatabaseMetaData metaData = conn.getMetaData();
            try (ResultSet rs = metaData.getPrimaryKeys(
                    metadataPattern(args.get(1)),
                    metadataPattern(args.get(2)),
                    args.get(3).toString())) {
                RuntimeList columns = new RuntimeList();
                while (rs.next()) {
                    columns.add(new RuntimeScalar(rs.getString("COLUMN_NAME")));
                }
                return columns;
            }
        }, dbh, "primary_key");
    }

    private static String metadataPattern(RuntimeScalar value) {
        return value == null || value.value == null ? null : value.toString();
    }

    public static RuntimeList foreign_key_info(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            if (args.size() < 7) {
                throw new IllegalStateException("Bad number of arguments for DBI->foreign_key_info");
            }

            Connection conn = connection(dbh, "foreign_key_info");
            DatabaseMetaData metaData = conn.getMetaData();

            String pkCatalog = args.get(1).toString();
            String pkSchema = args.get(2).toString();
            String pkTable = args.get(3).toString();
            String fkCatalog = args.get(4).toString();
            String fkSchema = args.get(5).toString();
            String fkTable = args.get(6).toString();

            ResultSet rs = metaData.getCrossReference(pkCatalog, pkSchema, pkTable,
                    fkCatalog, fkSchema, fkTable);

            RuntimeHash sth = createMetadataResultSet(dbh, rs);
            RuntimeScalar sthRef = metadataStatementReference(sth);
            return sthRef.getList();
        }, dbh, "foreign_key_info");
    }

    public static RuntimeList type_info(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            Connection conn = connection(dbh, "type_info");
            DatabaseMetaData metaData = conn.getMetaData();
            ResultSet rs = metaData.getTypeInfo();

            RuntimeHash sth = createMetadataResultSet(dbh, rs);
            RuntimeScalar sthRef = metadataStatementReference(sth);
            return sthRef.getList();
        }, dbh, "type_info");
    }

    private static RuntimeHash createMetadataResultSet(RuntimeHash dbh, ResultSet rs) throws SQLException {
        RuntimeHash sth = new RuntimeHash();
        sth.put("Database", dbh.createReference());

        // Inherit error handling and fetch settings from dbh
        RuntimeScalar raiseError = dbh.get("RaiseError");
        if (raiseError != null) sth.put("RaiseError", raiseError);
        RuntimeScalar printError = dbh.get("PrintError");
        if (printError != null) sth.put("PrintError", printError);
        RuntimeScalar fetchKeyName = dbh.get("FetchHashKeyName");
        if (fetchKeyName != null) sth.put("FetchHashKeyName", fetchKeyName);

        // Create statement handle with result set
        RuntimeHash result = new RuntimeHash();
        result.put("success", scalarTrue);
        result.put("has_resultset", scalarTrue);
        result.put("resultset", resourceScalar(rs));

        // Get column metadata
        ResultSetMetaData metaData = rs.getMetaData();
        int columnCount = metaData.getColumnCount();

        // Create arrays for column names
        RuntimeArray columnNames = new RuntimeArray();
        RuntimeArray columnNamesLower = new RuntimeArray();
        RuntimeArray columnNamesUpper = new RuntimeArray();

        for (int i = 1; i <= columnCount; i++) {
            String name = metaData.getColumnLabel(i);
            RuntimeArray.push(columnNames, new RuntimeScalar(name));
            RuntimeArray.push(columnNamesLower, new RuntimeScalar(name.toLowerCase()));
            RuntimeArray.push(columnNamesUpper, new RuntimeScalar(name.toUpperCase()));
        }

        sth.put("NAME", columnNames.createReference());
        sth.put("NAME_lc", columnNamesLower.createReference());
        sth.put("NAME_uc", columnNamesUpper.createReference());
        sth.put("NUM_OF_FIELDS", new RuntimeScalar(columnCount));
        sth.put("Type", new RuntimeScalar("st"));
        // Metadata methods return an already-active result set.  DBI's Perl
        // fetchall_arrayref/fetchall_hashref implementations gate iteration
        // on this flag, just like ordinary SELECT statement handles do after
        // execute().
        sth.put("Active", new RuntimeScalar(true));
        sth.put("Executed", scalarTrue);
        sth.put("execute_result", result.createReference());

        // Bless into DBI so method calls like $sth->fetchrow_hashref() work
        return sth;
    }

    /**
     * Build a metadata statement handle with a weak parent reference.
     * DBI metadata statements outlive the Perl DBH wrapper while their JDBC
     * result set remains usable. The ordinary DBI::prepare wrapper applies
     * this weakening in Perl; metadata methods return Java-created handles
     * directly and must do it here after tracked slots have been registered.
     */
    private static RuntimeScalar metadataStatementReference(RuntimeHash sth) {
        RuntimeScalar statementRef = sth.createReferenceWithTrackedElements();
        RuntimeScalar databaseRef = sth.get("Database");
        if (databaseRef != null && RuntimeScalarType.isReference(databaseRef)) {
            WeakRefRegistry.weaken(databaseRef);
        }
        return ReferenceOperators.bless(statementRef, new RuntimeScalar("DBI::st"));
    }

    public static RuntimeList ping(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();

        return executeWithErrorHandling(() -> {
            Connection conn = connection(dbh, "ping");
            return new RuntimeScalar(conn.isValid(5)).getList(); // 5 second timeout
        }, dbh, "ping");
    }

    public static RuntimeList available_drivers(RuntimeArray args, int ctx) {
        RuntimeArray drivers = new RuntimeArray();
        try {
            Enumeration<Driver> driverList = DriverManager.getDrivers();
            while (driverList.hasMoreElements()) {
                String driverClass = driverList.nextElement().getClass().getName();
                String driverName = perlDriverName(driverClass);
                if (driverName != null) {
                    RuntimeArray.push(drivers, new RuntimeScalar(driverName));
                }
            }
        } catch (Exception e) {
            // Return empty list if error occurs
        }
        return drivers.getList();
    }

    private static String perlDriverName(String driverClass) {
        String normalized = driverClass.toLowerCase();
        if (normalized.contains("sqlite")) return "SQLite";
        if (normalized.contains("postgresql")) return "Pg";
        if (normalized.contains("mysql")) return "mysql";
        if (normalized.contains("h2")) return "H2";
        return null;
    }

    public static RuntimeList data_sources(RuntimeArray args, int ctx) {
        RuntimeArray sources = new RuntimeArray();
        String driverClass = null;
        if (!args.isEmpty()) {
            int driverIndex = args.get(0).toString().equals("DBI") && args.size() > 1 ? 1 : 0;
            driverClass = args.get(driverIndex).toString();
        }

        try {
            if (driverClass != null) {
                // Load specific driver
                Class.forName(driverClass);
            }

            // Get registered drivers
            Enumeration<Driver> drivers = DriverManager.getDrivers();
            while (drivers.hasMoreElements()) {
                Driver driver = drivers.nextElement();
                if (driverClass == null || driver.getClass().getName().equals(driverClass)) {
                    // Add standard URLs for common databases
                    if (driver.getClass().getName().contains("h2")) {
                        RuntimeArray.push(sources, new RuntimeScalar("jdbc:h2:mem:"));
                        RuntimeArray.push(sources, new RuntimeScalar("jdbc:h2:file:"));
                    } else if (driver.getClass().getName().contains("mysql")) {
                        RuntimeArray.push(sources, new RuntimeScalar("jdbc:mysql://localhost:3306/"));
                    } else if (driver.getClass().getName().contains("postgresql")) {
                        RuntimeArray.push(sources, new RuntimeScalar("jdbc:postgresql://localhost:5432/"));
                    }
                }
            }
        } catch (Exception e) {
            // Return current list if error occurs
        }
        return sources.getList();
    }

    public static RuntimeList get_info(RuntimeArray args, int ctx) {
        RuntimeHash dbh = args.get(0).hashDeref();
        int infoType = args.size() > 1 ? args.get(1).getInt() : -1;

        return executeWithErrorHandling(() -> {
            Connection conn = connection(dbh, "get_info");
            DatabaseMetaData meta = conn.getMetaData();

            // DBI get_info() takes a numeric SQL info type constant and returns a scalar.
            // Standard DBI::Const::GetInfoType constants:
            //   6  = SQL_DRIVER_NAME
            //   7  = SQL_DRIVER_VER
            //  17  = SQL_DBMS_NAME
            //  18  = SQL_DBMS_VER
            //  29  = SQL_IDENTIFIER_QUOTE_CHAR
            //  41  = SQL_CATALOG_NAME_SEPARATOR
            //  47  = SQL_USER_NAME
            //  89  = SQL_KEYWORDS
            // 112  = SQL_NUMERIC_FUNCTIONS
            // 116  = SQL_MAX_CONNECTIONS (0 = no limit)
            // 119  = SQL_STRING_FUNCTIONS
            String result;
            switch (infoType) {
                case 6:
                    result = meta.getDriverName();
                    break;
                case 7:
                    result = meta.getDriverVersion();
                    break;
                case 17:
                    result = meta.getDatabaseProductName();
                    break;
                case 18:
                    result = meta.getDatabaseProductVersion();
                    break;
                case 29:
                    result = meta.getIdentifierQuoteString();
                    break;
                case 41:
                    result = meta.getCatalogSeparator();
                    break;
                case 47:
                    result = meta.getUserName();
                    break;
                case 89:
                    result = meta.getSQLKeywords();
                    break;
                case 112:
                    result = meta.getNumericFunctions();
                    break;
                case 116:
                    return new RuntimeScalar(meta.getMaxConnections()).getList();
                case 119:
                    result = meta.getStringFunctions();
                    break;
                default:
                    return new RuntimeScalar().getList();
            }
            return RuntimeScalar.newScalarOrString(result != null ? result : "").getList();
        }, dbh, "get_info");
    }

    /**
     * Functional interface for DBI operations that can throw exceptions.
     */
    @FunctionalInterface
    private interface DBIOperation {
        RuntimeList execute() throws Exception;
    }
}
