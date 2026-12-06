package dev.liberio.schemora.internal.db;

import dev.liberio.schemora.SchemoraException;

import java.sql.Connection;
import java.sql.SQLException;

/** Picks the dialect for a connection. */
public final class Dialects {

    private Dialects() {
    }

    public static Dialect detect(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if (product != null) {
            if (product.contains("PostgreSQL")) {
                return new PostgresDialect();
            }
            if (product.equals("H2")) {
                return new H2Dialect();
            }
        }
        throw new SchemoraException("Database '" + product + "' is not supported yet. "
                + "Supported in this version: PostgreSQL 10+, and H2 for tests.");
    }
}
