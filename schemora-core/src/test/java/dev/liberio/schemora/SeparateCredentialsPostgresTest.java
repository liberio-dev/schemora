package dev.liberio.schemora;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static dev.liberio.schemora.TestMigrations.folder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The recommended production setup on a real PostgreSQL: a {@code migrator} role owns the schema and runs
 * Schemora, and the application connects as {@code app}, which can only read and write data. Even with the
 * application fully compromised (e.g. SQL injection), {@code app} cannot drop, alter or create tables, and cannot
 * rewrite the migration history.
 */
@Testcontainers(disabledWithoutDocker = true)
class SeparateCredentialsPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @TempDir
    Path files;

    private static String url;

    @BeforeAll
    static void createRolesAndDatabase() throws SQLException {
        try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
             Statement st = admin.createStatement()) {
            st.execute("CREATE ROLE migrator LOGIN PASSWORD 'migrator-secret'");
            st.execute("CREATE ROLE app LOGIN PASSWORD 'app-secret'");
            // migrator owns the database, so on PostgreSQL 15+ it also owns the public schema
            st.execute("CREATE DATABASE shop OWNER migrator");
        }
        url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/shop");
    }

    private Schemora migrator() {
        String location = folder(files, "orders",
                // grants for every table migrator creates from now on, so later migrations need no GRANT
                "V1__grant_app.sql", "ALTER DEFAULT PRIVILEGES FOR ROLE migrator IN SCHEMA public "
                        + "GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO app;\n"
                        + "ALTER DEFAULT PRIVILEGES FOR ROLE migrator IN SCHEMA public "
                        + "GRANT USAGE, SELECT ON SEQUENCES TO app;",
                "V2__create_orders.sql", "CREATE TABLE orders (id BIGSERIAL PRIMARY KEY, item VARCHAR(50));");
        return Schemora.builder().dataSource(url, "migrator", "migrator-secret")
                .serviceName("orders").locations(location).build();
    }

    @Test
    void appUserCanUseTheDataButCannotChangeTheSchemaOrTheHistory() throws SQLException {
        Schemora schemora = migrator();
        assertThat(schemora.migrate().getCurrentVersion()).isEqualTo("2");
        assertThat(schemora.history()).extracting(HistoryEntry::getInstalledBy).containsOnly("migrator");

        try (Connection app = DriverManager.getConnection(url, "app", "app-secret");
             Statement st = app.createStatement()) {
            // normal application work
            st.execute("INSERT INTO orders (item) VALUES ('book')");
            st.execute("UPDATE orders SET item = 'pen'");
            st.execute("DELETE FROM orders");

            // what an attacker would try
            assertThatThrownBy(() -> st.execute("DROP TABLE orders")).hasMessageContaining("must be owner");
            assertThatThrownBy(() -> st.execute("ALTER TABLE orders ADD COLUMN x INT"))
                    .hasMessageContaining("must be owner");
            assertThatThrownBy(() -> st.execute("TRUNCATE orders")).hasMessageContaining("permission denied");
            assertThatThrownBy(() -> st.execute("CREATE TABLE evil (id INT)")).hasMessageContaining("permission denied");
            assertThatThrownBy(() -> st.execute("DELETE FROM schemora_history"))
                    .hasMessageContaining("permission denied");
        }
    }
}
