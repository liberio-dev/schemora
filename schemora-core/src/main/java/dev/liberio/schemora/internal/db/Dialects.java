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
            if (product.equals("MySQL")) {
                return new MySqlDialect("MySQL");
            }
            if (product.equals("MariaDB")) {
                return new MySqlDialect("MariaDB");
            }
            if (product.equals("Microsoft SQL Server")) {
                return new SqlServerDialect();
            }
        }
        throw new SchemoraException("Database '" + product + "' is not supported yet. "
                + "Supported in this version: PostgreSQL 10+, MySQL 8+, MariaDB 10.5+, SQL Server 2016+ "
                + "(and Azure SQL), and H2 for tests.");
    }
}
