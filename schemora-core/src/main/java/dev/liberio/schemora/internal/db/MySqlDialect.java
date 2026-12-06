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
import java.util.zip.CRC32;

/**
 * MySQL 8+ and MariaDB 10.5+.
 *
 * <p>Locking uses {@code GET_LOCK}, a named lock tied to the connection: MySQL frees it when the session ends, so
 * a killed pod cannot leave a stuck lock. Lock names are global to the whole MySQL server, so the name includes the
 * database name.
 *
 * <p>MySQL commits every DDL statement immediately; a migration that fails half way leaves its earlier statements
 * applied. Schemora then records a FAILED row that blocks only the service concerned.
 */
public final class MySqlDialect implements Dialect {

    private static final Logger LOG = Logger.getLogger("dev.liberio.schemora");
    private static final long POLL_MILLIS = 500;
    private static final long LOG_EVERY_MILLIS = 30000;

    private final String name;

    public MySqlDialect(String name) {
        this.name = name;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public SqlSyntax syntax() {
        return SqlSyntax.MYSQL;
    }

    @Override
    public boolean supportsTransactionalDdl() {
        return false;
    }

    @Override
    public boolean requiresNoTransaction(String statement) {
        return false;
    }

    @Override
    public String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    @Override
    public boolean schemaIsCatalog() {
        return true;
    }

    /* Same columns as HistoryDdl.standard; TIMESTAMP(3) is stored in UTC and converted per session. */
    @Override
    public String createHistoryTableSql(String qualifiedTable, String constraintPrefix) {
        return "CREATE TABLE IF NOT EXISTS " + qualifiedTable + " (\n"
                + "  id               BIGINT        NOT NULL AUTO_INCREMENT,\n"
                + "  service_name     VARCHAR(100)  NOT NULL,\n"
                + "  version          VARCHAR(50),\n"
                + "  description      VARCHAR(200)  NOT NULL,\n"
                + "  type             VARCHAR(20)   NOT NULL,\n"
                + "  script           VARCHAR(1000) NOT NULL,\n"
                + "  checksum         INT,\n"
                + "  status           VARCHAR(20)   NOT NULL,\n"
                + "  installed_by     VARCHAR(100),\n"
                + "  installed_on     TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),\n"
                + "  execution_ms     INT,\n"
                + "  host             VARCHAR(255),\n"
                + "  schemora_version VARCHAR(20),\n"
                + "  PRIMARY KEY (id),\n"
                + "  CONSTRAINT " + constraintPrefix + "_service_version_uk UNIQUE (service_name, version)\n"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
    }

    @Override
    public DatabaseLock acquireLock(final Connection connection, String lockName, Duration timeout)
            throws SQLException {
        final String serverWideName = serverWideName(connection, lockName);
        long start = System.nanoTime();
        long deadline = start + timeout.toNanos();
        long nextLog = start + LOG_EVERY_MILLIS * 1_000_000L;

        while (true) {
            if (tryLock(connection, serverWideName)) {
                return new DatabaseLock() {
                    @Override
                    public void release() {
                        try (PreparedStatement ps = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                            ps.setString(1, serverWideName);
                            ps.execute();
                        } catch (SQLException e) {
                            LOG.log(Level.FINE, "Schemora: unlock failed; " + name + " frees it with the session", e);
                        }
                    }
                };
            }
            long now = System.nanoTime();
            if (now >= deadline) {
                throw new SchemoraException("Timed out after " + timeout.getSeconds() + "s waiting for the migration "
                        + "lock, held by " + describeHolder(connection, serverWideName) + ". Another pod is still "
                        + "migrating; raise the lock timeout if its migrations are slow.");
            }
            if (now >= nextLog) {
                LOG.info("Schemora: waiting for the migration lock held by "
                        + describeHolder(connection, serverWideName) + " ...");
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

    private static boolean tryLock(Connection connection, String lockName) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            ps.setString(1, lockName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    private static String describeHolder(Connection connection, String lockName) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT p.ID, p.USER, p.HOST FROM information_schema.PROCESSLIST p WHERE p.ID = IS_USED_LOCK(?)")) {
            ps.setString(1, lockName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return "connection id " + rs.getLong(1) + " (user '" + rs.getString(2) + "' from "
                            + rs.getString(3) + ")";
                }
            }
        } catch (SQLException e) {
            LOG.log(Level.FINE, "Schemora: could not look up the lock holder", e);
        }
        return "another session";
    }

    /** MySQL lock names are global to the server and limited to 64 characters. */
    static String serverWideName(Connection connection, String lockName) throws SQLException {
        String database = connection.getCatalog();
        CRC32 crc = new CRC32();
        crc.update(((database == null ? "" : database) + "|" + lockName).getBytes(StandardCharsets.UTF_8));
        return "schemora_" + Long.toHexString(crc.getValue());
    }
}
