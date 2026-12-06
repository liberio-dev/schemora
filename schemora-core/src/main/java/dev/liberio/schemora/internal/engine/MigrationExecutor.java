package dev.liberio.schemora.internal.engine;

import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.SchemoraException;
import dev.liberio.schemora.internal.db.Dialect;
import dev.liberio.schemora.internal.db.HistoryTable;
import dev.liberio.schemora.internal.resolve.ResolvedMigration;
import dev.liberio.schemora.internal.sql.SqlStatementSplitter;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs one migration and records it.
 *
 * <p>Where the database can roll back DDL (PostgreSQL), the statements <b>and</b> the history row are committed
 * together: either both happen or neither does, and a failure leaves nothing behind, so a restart simply retries.
 * Where it cannot (H2, MySQL), each statement commits on its own; on failure a FAILED row is written that blocks
 * only this service until someone has checked the database (decision V20).
 */
public final class MigrationExecutor {

    private static final Logger LOG = Logger.getLogger("dev.liberio.schemora");

    private final Connection connection;
    private final Dialect dialect;
    private final HistoryTable history;
    private final String serviceName;
    private final String host;
    private final String schemoraVersion;
    private final String installedBy;

    public MigrationExecutor(Connection connection, Dialect dialect, HistoryTable history, String serviceName,
                             String host, String schemoraVersion) throws SQLException {
        this.connection = connection;
        this.dialect = dialect;
        this.history = history;
        this.serviceName = serviceName;
        this.host = host;
        this.schemoraVersion = schemoraVersion;
        this.installedBy = connection.getMetaData().getUserName();
    }

    public void apply(ResolvedMigration migration) throws SQLException {
        List<String> statements = SqlStatementSplitter.split(migration.getSql(), dialect.syntax());
        boolean transactional = dialect.supportsTransactionalDdl() && !anyNonTransactional(statements);
        if (dialect.supportsTransactionalDdl() && !transactional) {
            LOG.info("Schemora: " + migration.getScript() + " contains a statement that cannot run in a transaction"
                    + " (e.g. CREATE INDEX CONCURRENTLY); running it without one.");
        }
        long start = System.currentTimeMillis();
        if (transactional) {
            applyInTransaction(migration, statements, start);
        } else {
            applyWithoutTransaction(migration, statements, start);
        }
    }

    private void applyInTransaction(ResolvedMigration migration, List<String> statements, long start)
            throws SQLException {
        connection.setAutoCommit(false);
        int index = 0;
        try {
            try (Statement st = connection.createStatement()) {
                for (String sql : statements) {
                    index++;
                    st.execute(sql);
                }
            }
            index = -1;
            record(migration, HistoryEntry.STATUS_SUCCESS, start);
            connection.commit();
            LOG.info("Schemora: applied " + migration.getScript() + " (" + elapsed(start) + " ms)");
        } catch (SQLException e) {
            rollbackQuietly();
            if (index < 0) {
                throw new SchemoraException("Could not record " + migration.getScript() + " for service '"
                        + serviceName + "' in the history table; its changes were rolled back. Cause: "
                        + e.getMessage(), e);
            }
            throw new SchemoraException(failure(migration, statements, index, e)
                    + "\nAll changes of this migration were rolled back. Fix the file and restart.", e);
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private void applyWithoutTransaction(ResolvedMigration migration, List<String> statements, long start)
            throws SQLException {
        connection.setAutoCommit(true);
        int index = 0;
        try (Statement st = connection.createStatement()) {
            for (String sql : statements) {
                index++;
                st.execute(sql);
            }
        } catch (SQLException e) {
            try {
                record(migration, HistoryEntry.STATUS_FAILED, start);
            } catch (SQLException recordError) {
                e.addSuppressed(recordError);
            }
            throw new SchemoraException(failure(migration, statements, index, e)
                    + "\n" + dialect.name() + " cannot roll back schema changes, so statements before #" + index
                    + " stay applied. A FAILED row was recorded; only service '" + serviceName + "' is blocked "
                    + "until the database is fixed and that row is removed.", e);
        }
        record(migration, HistoryEntry.STATUS_SUCCESS, start);
        LOG.info("Schemora: applied " + migration.getScript() + " (" + elapsed(start) + " ms)");
    }

    private void record(ResolvedMigration migration, String status, long start) throws SQLException {
        history.insert(HistoryTable.Row.of(serviceName,
                        migration.isRepeatable() ? null : migration.getVersion().toString(),
                        migration.getDescription(), HistoryEntry.TYPE_SQL, migration.getScript(),
                        migration.getChecksum(), status)
                .installedBy(installedBy)
                .executionMs((int) Math.min(Integer.MAX_VALUE, elapsed(start)))
                .host(host)
                .schemoraVersion(schemoraVersion));
    }

    private boolean anyNonTransactional(List<String> statements) {
        for (String sql : statements) {
            if (dialect.requiresNoTransaction(sql)) {
                return true;
            }
        }
        return false;
    }

    private String failure(ResolvedMigration migration, List<String> statements, int index, SQLException e) {
        String sql = statements.get(index - 1);
        if (sql.length() > 500) {
            sql = sql.substring(0, 500) + " ...";
        }
        return "Migration " + migration.getLocation() + " of service '" + serviceName + "' failed at statement #"
                + index + " of " + statements.size() + ":\n    " + sql + "\n  Error: " + e.getMessage()
                + (e.getSQLState() == null ? "" : " (SQL state " + e.getSQLState() + ")");
    }

    private void rollbackQuietly() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            LOG.log(Level.FINE, "Schemora: rollback failed", e);
        }
    }

    private static long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }
}
