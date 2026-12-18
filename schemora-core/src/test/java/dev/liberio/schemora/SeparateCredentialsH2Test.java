package dev.liberio.schemora;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static dev.liberio.schemora.TestMigrations.folder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Migrating with credentials of their own ({@code dataSource(url, user, password)}), so the application can run
 * with a user that cannot change the schema.
 */
class SeparateCredentialsH2Test {

    @TempDir
    Path files;

    /** A database with an admin, a MIGRATOR user that may change the schema and an APP user that may not. */
    private static String newDatabaseWithUsers() throws SQLException {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection admin = DriverManager.getConnection(url, "SA", "");
             Statement st = admin.createStatement()) {
            st.execute("CREATE USER MIGRATOR PASSWORD 'migrator-secret' ADMIN");
            st.execute("CREATE USER APP PASSWORD 'app-secret'");
        }
        return url;
    }

    private String ordersWithGrant() {
        return folder(files, "orders",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);\n"
                        + "GRANT SELECT, INSERT, UPDATE, DELETE ON orders TO APP;");
    }

    @Test
    void migratesAsTheMigrationUserAndRecordsItInTheHistory() throws SQLException {
        String url = newDatabaseWithUsers();

        Schemora schemora = Schemora.builder().dataSource(url, "MIGRATOR", "migrator-secret")
                .serviceName("orders").locations(ordersWithGrant()).build();
        MigrateResult result = schemora.migrate();

        assertThat(result.getAppliedMigrations()).containsExactly("V1__create_orders.sql");
        assertThat(schemora.history()).extracting(HistoryEntry::getInstalledBy).containsOnly("MIGRATOR");
    }

    @Test
    void applicationUserCanUseTheDataButCannotDropTheTable() throws SQLException {
        String url = newDatabaseWithUsers();
        Schemora.builder().dataSource(url, "MIGRATOR", "migrator-secret")
                .serviceName("orders").locations(ordersWithGrant()).build().migrate();

        // without ";DB_CLOSE_DELAY=-1": changing that setting needs admin rights, which APP does not have
        String appUrl = url.substring(0, url.indexOf(';'));
        try (Connection app = DriverManager.getConnection(appUrl, "APP", "app-secret");
             Statement st = app.createStatement()) {
            st.execute("INSERT INTO orders (id) VALUES (1)");
            assertThatThrownBy(() -> st.execute("DROP TABLE orders")).isInstanceOf(SQLException.class);
        }
    }

    @Test
    void wrongPasswordFailsWithoutRevealingIt() throws SQLException {
        String url = newDatabaseWithUsers();
        Schemora schemora = Schemora.builder().dataSource(url, "MIGRATOR", "not-the-password")
                .serviceName("orders").locations(ordersWithGrant()).build();

        assertThatThrownBy(schemora::migrate).isInstanceOf(SchemoraException.class)
                .hasMessageContaining("service 'orders'")
                .satisfies(e -> assertThat(e.toString()).doesNotContain("not-the-password"));
    }

    @Test
    void urlIsRequired() {
        assertThatThrownBy(() -> Schemora.builder().dataSource(" ", "MIGRATOR", "x").serviceName("orders").build())
                .isInstanceOf(SchemoraException.class)
                .hasMessageContaining("dataSource is required");
    }
}
