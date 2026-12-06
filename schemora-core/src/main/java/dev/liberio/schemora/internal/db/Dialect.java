package dev.liberio.schemora.internal.db;

import dev.liberio.schemora.internal.sql.SqlSyntax;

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

    /** Rules for splitting migration files into statements. */
    SqlSyntax syntax();

    /** Can schema changes (DDL) be rolled back inside a transaction? PostgreSQL: yes. MySQL, H2: no. */
    boolean supportsTransactionalDdl();

    /** Statements that refuse to run inside a transaction, e.g. PostgreSQL {@code CREATE INDEX CONCURRENTLY}. */
    boolean requiresNoTransaction(String statement);

    /** SQL creating the shared history table if it does not exist yet. */
    String createHistoryTableSql(String qualifiedTable, String constraintPrefix);

    /** Quotes an identifier exactly as given (case preserved), e.g. for Flyway's table. */
    String quote(String identifier);

    /**
     * MySQL calls a "schema" a database and JDBC reports it as the <i>catalog</i>. True for such databases, so
     * metadata lookups use the catalog instead of the schema.
     */
    boolean schemaIsCatalog();

    /**
     * Takes the database-wide migration lock, waiting up to {@code timeout} for another pod to finish.
     * The connection must be in auto-commit mode.
     */
    DatabaseLock acquireLock(Connection connection, String lockName, Duration timeout) throws SQLException;
}
