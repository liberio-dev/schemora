package dev.liberio.schemora.internal.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

/**
 * Everything database-specific lives behind this interface, so adding a database means adding one dialect and
 * never touching the engine.
 */
public interface Dialect {

    /** Display name, e.g. {@code PostgreSQL}. */
    String name();

    /** Can schema changes (DDL) be rolled back inside a transaction? PostgreSQL: yes. MySQL, H2: no. */
    boolean supportsTransactionalDdl();

    /** Statements that refuse to run inside a transaction, e.g. PostgreSQL {@code CREATE INDEX CONCURRENTLY}. */
    boolean requiresNoTransaction(String statement);

    /** SQL creating the shared history table if it does not exist yet. */
    String createHistoryTableSql(String qualifiedTable, String constraintPrefix);

    /**
     * Takes the database-wide migration lock, waiting up to {@code timeout} for another pod to finish.
     * The connection must be in auto-commit mode.
     */
    DatabaseLock acquireLock(Connection connection, String lockName, Duration timeout) throws SQLException;
}
