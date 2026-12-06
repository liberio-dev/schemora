package dev.liberio.schemora.sample;

import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/** One PostgreSQL container for all sample tests, with a fresh database per test class. */
final class SharedPostgres {

    private static PostgreSQLContainer<?> container;

    private SharedPostgres() {
    }

    static synchronized PostgreSQLContainer<?> get() {
        if (container == null) {
            container = new PostgreSQLContainer<>("postgres:16-alpine");
            container.start();
        }
        return container;
    }

    static String newDatabase(String name) {
        PostgreSQLContainer<?> pg = get();
        try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return pg.getJdbcUrl().replace("/" + pg.getDatabaseName(), "/" + name);
    }
}
