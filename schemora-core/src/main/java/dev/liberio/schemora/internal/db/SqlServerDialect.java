package dev.liberio.schemora.internal.db;

import dev.liberio.schemora.SchemoraException;
import dev.liberio.schemora.internal.sql.SqlSyntax;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Microsoft SQL Server 2016+ and Azure SQL Database.
 *
 * <p>Locking uses {@code sp_getapplock} with {@code @LockOwner = 'Session'}: an application lock owned by the
 * connection, which SQL Server frees when the session ends. A killed pod therefore cannot leave a stuck lock, as
 * with PostgreSQL's advisory lock. Application locks are scoped to the current database.
 *
 * <p>SQL Server can roll back DDL, so a migration and its history row form one transaction: a failed migration
 * leaves nothing behind (same behaviour as PostgreSQL).
 */
public final class SqlServerDialect implements Dialect {

    private static final Logger LOG = Logger.getLogger("dev.liberio.schemora");
    private static final long POLL_MILLIS = 500;
    private static final long LOG_EVERY_MILLIS = 30000;

    /** Statements SQL Server refuses inside a user transaction. */
    private static final Pattern NON_TRANSACTIONAL = Pattern.compile(
            "^\\s*(CREATE\\s+DATABASE|ALTER\\s+DATABASE|DROP\\s+DATABASE"
                    + "|BACKUP|RESTORE|RECONFIGURE"
                    + "|CREATE\\s+FULLTEXT\\s+(CATALOG|INDEX)|ALTER\\s+FULLTEXT\\s+(CATALOG|INDEX)"
                    + "|DROP\\s+FULLTEXT\\s+(CATALOG|INDEX))\\b",
            Pattern.CASE_INSENSITIVE);

    @Override
    public String name() {
        return "SQL Server";
    }

    @Override
    public SqlSyntax syntax() {
        return SqlSyntax.SQLSERVER;
    }

    @Override
    public boolean supportsTransactionalDdl() {
        return true;
    }

    @Override
    public boolean requiresNoTransaction(String statement) {
        return NON_TRANSACTIONAL.matcher(stripLeadingComments(statement)).find();
    }

    @Override
    public String quote(String identifier) {
        return "[" + identifier.replace("]", "]]") + "]";
    }

    @Override
    public boolean schemaIsCatalog() {
        return false;
    }

    /*
     * Same columns as HistoryDdl.standard. Two SQL Server specifics:
     * - SQL Server has no CREATE TABLE IF NOT EXISTS, so the DDL is guarded by OBJECT_ID.
     * - A UNIQUE constraint treats NULLs as equal, which would allow only one repeatable migration (version NULL)
     *   per service. A filtered unique index enforces (service_name, version) only for versioned rows, which is
     *   exactly how PostgreSQL, MySQL and H2 treat the constraint.
     */
    @Override
    public String createHistoryTableSql(String qualifiedTable, String constraintPrefix) {
        return "IF OBJECT_ID(N'" + qualifiedTable + "', N'U') IS NULL\n"
                + "BEGIN\n"
                + "  CREATE TABLE " + qualifiedTable + " (\n"
                + "    id               BIGINT IDENTITY(1,1) NOT NULL,\n"
                + "    service_name     NVARCHAR(100)  NOT NULL,\n"
                + "    version          NVARCHAR(50),\n"
                + "    description      NVARCHAR(200)  NOT NULL,\n"
                + "    type             NVARCHAR(20)   NOT NULL,\n"
                + "    script           NVARCHAR(1000) NOT NULL,\n"
                + "    checksum         INT,\n"
                + "    status           NVARCHAR(20)   NOT NULL,\n"
                + "    installed_by     NVARCHAR(100),\n"
                + "    installed_on     DATETIMEOFFSET(3) NOT NULL DEFAULT SYSDATETIMEOFFSET(),\n"
                + "    execution_ms     INT,\n"
                + "    host             NVARCHAR(255),\n"
                + "    schemora_version NVARCHAR(20),\n"
                + "    CONSTRAINT " + constraintPrefix + "_pk PRIMARY KEY (id)\n"
                + "  );\n"
                + "  CREATE UNIQUE INDEX " + constraintPrefix + "_service_version_uk ON " + qualifiedTable
                + " (service_name, version) WHERE version IS NOT NULL;\n"
                + "END";
    }

    @Override
    public DatabaseLock acquireLock(final Connection connection, final String lockName, Duration timeout)
            throws SQLException {
        long start = System.nanoTime();
        long deadline = start + timeout.toNanos();
        long nextLog = start + LOG_EVERY_MILLIS * 1_000_000L;

        while (true) {
            if (tryLock(connection, lockName)) {
                return new DatabaseLock() {
                    @Override
                    public void release() {
                        try (CallableStatement cs = connection.prepareCall(
                                "{? = call sp_releaseapplock(@Resource = ?, @LockOwner = 'Session')}")) {
                            cs.registerOutParameter(1, Types.INTEGER);
                            cs.setString(2, lockName);
                            cs.execute();
                        } catch (SQLException e) {
                            LOG.log(Level.FINE, "Schemora: unlock failed; SQL Server frees it with the session", e);
                        }
                    }
                };
            }
            long now = System.nanoTime();
            if (now >= deadline) {
                throw new SchemoraException("Timed out after " + timeout.getSeconds() + "s waiting for the migration "
                        + "lock, held by " + describeHolder(connection, lockName) + ". Another pod is still "
                        + "migrating; raise the lock timeout if its migrations are slow.");
            }
            if (now >= nextLog) {
                LOG.info("Schemora: waiting for the migration lock held by " + describeHolder(connection, lockName)
                        + " ...");
                nextLog = now + LOG_EVERY_MILLIS * 1_000_000L;
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SchemoraException("Interrupted while waiting for the migration lock", e);
            }
        }
    }

    /* Return codes: 0 / 1 granted, -1 timeout (held by another session), -2 / -3 / -999 errors. */
    private static boolean tryLock(Connection connection, String lockName) throws SQLException {
        try (CallableStatement cs = connection.prepareCall("{? = call sp_getapplock(@Resource = ?, "
                + "@LockMode = 'Exclusive', @LockOwner = 'Session', @LockTimeout = 0)}")) {
            cs.registerOutParameter(1, Types.INTEGER);
            cs.setString(2, lockName);
            cs.execute();
            int result = cs.getInt(1);
            if (result >= 0) {
                return true;
            }
            if (result == -1) {
                return false;
            }
            throw new SchemoraException("sp_getapplock failed with code " + result + " for lock '" + lockName + "'");
        }
    }

    /** Best effort (needs VIEW SERVER STATE): which session holds the lock. */
    private static String describeHolder(Connection connection, String lockName) {
        String sql = "SELECT TOP 1 s.session_id, s.host_name, s.program_name, s.login_time "
                + "FROM sys.dm_tran_locks l JOIN sys.dm_exec_sessions s ON s.session_id = l.request_session_id "
                + "WHERE l.resource_type = 'APPLICATION' AND l.request_owner_type = 'SESSION' "
                + "AND l.request_status = 'GRANT' AND l.resource_database_id = DB_ID() "
                + "AND l.resource_description LIKE ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            // resource_description holds the first 32 characters of the name: "0:[schemora:...]:(hash)"
            String prefix = lockName.length() > 32 ? lockName.substring(0, 32) : lockName;
            ps.setString(1, "%[" + prefix.replace("[", "[[]").replace("%", "[%]").replace("_", "[_]") + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String program = rs.getString(3);
                    return "session id " + rs.getInt(1)
                            + (rs.getString(2) == null ? "" : " from host '" + rs.getString(2).trim() + "'")
                            + (program == null || program.trim().isEmpty() ? "" : " (" + program.trim() + ")")
                            + ", connected since " + rs.getTimestamp(4);
                }
            }
        } catch (SQLException e) {
            LOG.log(Level.FINE, "Schemora: could not look up the lock holder", e);
        }
        return "another session";
    }

    private static String stripLeadingComments(String sql) {
        String s = sql;
        while (true) {
            String t = s.replaceFirst("^\\s+", "");
            if (t.startsWith("--")) {
                int nl = t.indexOf('\n');
                s = nl < 0 ? "" : t.substring(nl + 1);
            } else if (t.startsWith("/*")) {
                int end = t.indexOf("*/");
                s = end < 0 ? "" : t.substring(end + 2);
            } else {
                return t;
            }
        }
    }
}
