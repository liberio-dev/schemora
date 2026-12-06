package dev.liberio.schemora.internal.db;

import dev.liberio.schemora.SchemoraException;
import dev.liberio.schemora.internal.sql.SqlSyntax;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * PostgreSQL 10+.
 *
 * <p>Locking uses a <b>session-level advisory lock</b>. PostgreSQL ties it to the connection: if the pod holding
 * it is killed, its connection drops and PostgreSQL frees the lock immediately. There is no lock row that can get
 * stuck. Limit: a pooler in transaction mode (e.g. PgBouncer {@code pool_mode=transaction}) breaks session
 * locks; point Schemora at a direct connection in that case.
 */
public final class PostgresDialect implements Dialect {

    private static final Logger LOG = Logger.getLogger("dev.liberio.schemora");
    private static final long POLL_MILLIS = 500;
    private static final long LOG_EVERY_MILLIS = 30000;
    /** "SCHM": high 32 bits of every Schemora lock key, to stay clear of application advisory locks. */
    private static final long KEY_NAMESPACE = 0x5343484DL << 32;

    private static final Pattern NON_TRANSACTIONAL = Pattern.compile(
            "\\b(CREATE\\s+(UNIQUE\\s+)?INDEX\\s+CONCURRENTLY"
                    + "|DROP\\s+INDEX\\s+CONCURRENTLY"
                    + "|REINDEX\\b.*\\bCONCURRENTLY"
                    + "|VACUUM"
                    + "|ALTER\\s+SYSTEM"
                    + "|CREATE\\s+DATABASE|DROP\\s+DATABASE"
                    + "|CREATE\\s+TABLESPACE|DROP\\s+TABLESPACE)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Override
    public String name() {
        return "PostgreSQL";
    }

    @Override
    public SqlSyntax syntax() {
        return SqlSyntax.POSTGRES;
    }

    @Override
    public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    @Override
    public boolean schemaIsCatalog() {
        return false;
    }

    @Override
    public boolean supportsTransactionalDdl() {
        return true;
    }

    @Override
    public boolean requiresNoTransaction(String statement) {
        return NON_TRANSACTIONAL.matcher(statement).find();
    }

    @Override
    public String createHistoryTableSql(String qualifiedTable, String constraintPrefix) {
        return HistoryDdl.standard(qualifiedTable, constraintPrefix);
    }

    @Override
    public DatabaseLock acquireLock(final Connection connection, String lockName, Duration timeout)
            throws SQLException {
        final long key = lockKey(lockName);
        long start = System.nanoTime();
        long deadline = start + timeout.toNanos();
        long nextLog = start + LOG_EVERY_MILLIS * 1_000_000L;

        while (true) {
            if (tryLock(connection, key)) {
                return new DatabaseLock() {
                    @Override
                    public void release() {
                        try (PreparedStatement ps = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                            ps.setLong(1, key);
                            ps.execute();
                        } catch (SQLException e) {
                            LOG.log(Level.FINE, "Schemora: unlock failed; PostgreSQL frees it with the session", e);
                        }
                    }
                };
            }
            long now = System.nanoTime();
            if (now >= deadline) {
                throw new SchemoraException("Timed out after " + timeout.getSeconds() + "s waiting for the migration "
                        + "lock, held by " + describeHolder(connection, key) + ". Another pod is still migrating; "
                        + "raise the lock timeout if its migrations are slow.");
            }
            if (now >= nextLog) {
                LOG.info("Schemora: waiting for the migration lock held by " + describeHolder(connection, key) + " ...");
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

    private static boolean tryLock(Connection connection, long key) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            ps.setLong(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /** Best effort: who holds the lock, so a waiting pod's log says why it waits. */
    private static String describeHolder(Connection connection, long key) {
        String sql = "SELECT a.pid, a.application_name, a.client_addr, a.backend_start "
                + "FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid "
                + "WHERE l.locktype = 'advisory' AND l.granted "
                + "AND l.classid::bigint = ? AND l.objid::bigint = ? AND l.objsubid = 1";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, key >>> 32);
            ps.setLong(2, key & 0xFFFFFFFFL);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String app = rs.getString(2);
                    return "database session pid " + rs.getInt(1)
                            + (app == null || app.isEmpty() ? "" : " (application '" + app + "')")
                            + (rs.getString(3) == null ? "" : " from " + rs.getString(3))
                            + ", connected since " + rs.getTimestamp(4);
                }
            }
        } catch (SQLException e) {
            LOG.log(Level.FINE, "Schemora: could not look up the lock holder", e);
        }
        return "another session";
    }

    static long lockKey(String lockName) {
        CRC32 crc = new CRC32();
        crc.update(lockName.getBytes(StandardCharsets.UTF_8));
        return KEY_NAMESPACE | crc.getValue();
    }
}
