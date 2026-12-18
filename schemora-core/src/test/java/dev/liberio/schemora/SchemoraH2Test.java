package dev.liberio.schemora;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static dev.liberio.schemora.TestMigrations.folder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Behaviour of the engine, on an in-memory H2 database (fast, no Docker). The same scenarios on a real
 * PostgreSQL run in {@link SchemoraPostgresTest}.
 */
class SchemoraH2Test {

    @TempDir
    Path files;

    private static DataSource newDatabase() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }

    private static Schemora schemora(DataSource db, String service, String location) {
        return Schemora.builder().dataSource(db).serviceName(service).locations(location).build();
    }

    private String ordersV1V5() {
        return folder(files, "orders",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "V5__add_status.sql", "ALTER TABLE orders ADD COLUMN status VARCHAR(20);");
    }

    private String billingV1V5() {
        return folder(files, "billing",
                "V1__create_invoices.sql", "CREATE TABLE invoices (id BIGINT PRIMARY KEY);",
                "V5__add_tax.sql", "ALTER TABLE invoices ADD COLUMN tax DECIMAL(10,2);");
    }

    // ---- T1: one service, its own database ----------------------------------------------------------------

    @Test
    void singleServiceMigratesAndSecondRunDoesNothing() {
        DataSource db = newDatabase();
        Schemora orders = schemora(db, "orders", ordersV1V5());

        MigrateResult first = orders.migrate();
        MigrateResult second = orders.migrate();

        assertThat(first.getAppliedMigrations()).containsExactly("V1__create_orders.sql", "V5__add_status.sql");
        assertThat(first.getCurrentVersion()).isEqualTo("5");
        assertThat(second.getAppliedMigrations()).isEmpty();
        assertThat(second.getCurrentVersion()).isEqualTo("5");
    }

    // ---- T2: many services, one database ------------------------------------------------------------------

    @Test
    void a1_twoServicesCanBothHaveV1AndV5InOneDatabase() {
        DataSource shared = newDatabase();

        schemora(shared, "orders", ordersV1V5()).migrate();
        schemora(shared, "billing", billingV1V5()).migrate();

        List<HistoryEntry> history = schemora(shared, "orders", ordersV1V5()).history();
        assertThat(history).extracting(e -> e.getServiceName() + ":" + e.getVersion())
                .containsExactly("orders:1", "orders:5", "billing:1", "billing:5");
    }

    @Test
    void a2_serviceStartsNormallyWhenHistoryContainsOtherServicesMigrations() {
        DataSource shared = newDatabase();
        String billing = folder(files, "billing-ahead",
                "V1__create_invoices.sql", "CREATE TABLE invoices (id BIGINT PRIMARY KEY);",
                "V99__far_ahead.sql", "ALTER TABLE invoices ADD COLUMN note VARCHAR(20);");
        schemora(shared, "billing", billing).migrate();

        MigrateResult orders = schemora(shared, "orders", ordersV1V5()).migrate();

        assertThat(orders.getAppliedMigrations()).hasSize(2);
        assertThat(orders.getCurrentVersion()).isEqualTo("5"); // not 99: billing's versions are not ours
    }

    @Test
    void a4_sameServiceAndConfigWorkOnOwnDatabaseAndOnSharedDatabase() {
        DataSource own = newDatabase();
        DataSource shared = newDatabase();
        schemora(shared, "billing", billingV1V5()).migrate();

        MigrateResult onOwn = schemora(own, "orders", ordersV1V5()).migrate();
        MigrateResult onShared = schemora(shared, "orders", ordersV1V5()).migrate();

        assertThat(onShared.getAppliedMigrations()).isEqualTo(onOwn.getAppliedMigrations());
        assertThat(onShared.getCurrentVersion()).isEqualTo(onOwn.getCurrentVersion());
    }

    @Test
    void a6_historyListsEveryServiceWithTimeHostAndOutcome() {
        DataSource shared = newDatabase();
        schemora(shared, "orders", ordersV1V5()).migrate();
        schemora(shared, "billing", billingV1V5()).migrate();

        List<HistoryEntry> history = schemora(shared, "anyone", ordersV1V5()).history();

        assertThat(history).hasSize(4);
        for (HistoryEntry e : history) {
            assertThat(e.isSuccess()).isTrue();
            assertThat(e.getInstalledOn()).isNotNull();
            assertThat(e.getHost()).isNotBlank();
            assertThat(e.getChecksum()).isNotNull();
            assertThat(e.getSchemoraVersion()).isEqualTo("0.1.0-SNAPSHOT");
        }
        assertThat(history).extracting(HistoryEntry::getId).isSorted();
    }

    @Test
    void historyIsEmptyBeforeAnythingRan() {
        assertThat(schemora(newDatabase(), "orders", ordersV1V5()).history()).isEmpty();
    }

    // ---- rolling deployments ------------------------------------------------------------------------------

    @Test
    void olderPodOfSameServiceAcceptsMigrationsAppliedByNewerPod() {
        DataSource db = newDatabase();
        String newBuild = folder(files, "orders-new",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "V2__add_status.sql", "ALTER TABLE orders ADD COLUMN status VARCHAR(20);");
        String oldBuild = folder(files, "orders-old",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);");
        schemora(db, "orders", newBuild).migrate();

        MigrateResult oldPod = schemora(db, "orders", oldBuild).migrate();

        assertThat(oldPod.getAppliedMigrations()).isEmpty();
        assertThat(oldPod.getCurrentVersion()).isEqualTo("2");
    }

    // ---- validation affects only the service concerned ----------------------------------------------------

    @Test
    void editingAnAppliedMigrationBlocksOnlyThatService() throws Exception {
        DataSource shared = newDatabase();
        String orders = ordersV1V5();
        schemora(shared, "orders", orders).migrate();
        Files.write(files.resolve("orders/V1__create_orders.sql"),
                "CREATE TABLE orders (id BIGINT PRIMARY KEY, sneaky INT);".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> schemora(shared, "orders", orders).migrate())
                .isInstanceOf(SchemoraException.class)
                .hasMessageContaining("Service 'orders' cannot migrate (other services are not affected)")
                .hasMessageContaining("V1__create_orders.sql was changed after it was applied");
        assertThat(schemora(shared, "billing", billingV1V5()).migrate().getAppliedMigrations()).hasSize(2);
    }

    @Test
    void failedMigrationOnNonTransactionalDatabaseBlocksOnlyThatService() {
        DataSource shared = newDatabase();
        String orders = folder(files, "orders-broken",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "V2__half_broken.sql", "CREATE TABLE ok_part (id INT);\nALTER TABLE no_such_table ADD COLUMN x INT;");

        assertThatThrownBy(() -> schemora(shared, "orders", orders).migrate())
                .isInstanceOf(SchemoraException.class)
                .hasMessageContaining("failed at statement #2 of 2")
                .hasMessageContaining("A FAILED row was recorded");
        assertThatThrownBy(() -> schemora(shared, "orders", orders).migrate())
                .isInstanceOf(SchemoraException.class)
                .hasMessageContaining("V2__half_broken.sql FAILED");
        assertThat(schemora(shared, "billing", billingV1V5()).migrate().getAppliedMigrations()).hasSize(2);

        List<HistoryEntry> history = schemora(shared, "orders", orders).history();
        assertThat(history).filteredOn(e -> e.getServiceName().equals("orders"))
                .extracting(e -> e.getVersion() + ":" + e.getStatus())
                .containsExactly("1:SUCCESS", "2:FAILED");
    }

    @Test
    void outOfOrderIsRejectedByDefaultAndAllowedWhenEnabled() {
        DataSource db = newDatabase();
        String location = folder(files, "orders-ooo",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "V3__add_status.sql", "ALTER TABLE orders ADD COLUMN status VARCHAR(20);");
        schemora(db, "orders", location).migrate();
        folder(files, "orders-ooo", "V2__hotfix.sql", "ALTER TABLE orders ADD COLUMN hotfix INT;");

        assertThatThrownBy(() -> schemora(db, "orders", location).migrate())
                .hasMessageContaining("lower than already-applied V3");

        MigrateResult result = Schemora.builder().dataSource(db).serviceName("orders").locations(location)
                .outOfOrder(true).build().migrate();
        assertThat(result.getAppliedMigrations()).containsExactly("V2__hotfix.sql");
        assertThat(result.getCurrentVersion()).isEqualTo("3");
    }

    @Test
    void duplicateVersionWithinOneServiceIsRejected() {
        String location = folder(files, "orders-dup",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "V1__also_one.sql", "SELECT 1;");

        assertThatThrownBy(() -> schemora(newDatabase(), "orders", location).migrate())
                .hasMessageContaining("version 1 is used twice");
    }

    // ---- repeatable migrations -----------------------------------------------------------------------------

    @Test
    void repeatableMigrationRerunsOnlyWhenItChanges() throws Exception {
        DataSource db = newDatabase();
        String location = folder(files, "orders-r",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "R__orders_view.sql", "CREATE OR REPLACE VIEW orders_view AS SELECT id FROM orders;");

        assertThat(schemora(db, "orders", location).migrate().getAppliedMigrations())
                .containsExactly("V1__create_orders.sql", "R__orders_view.sql");
        assertThat(schemora(db, "orders", location).migrate().getAppliedMigrations()).isEmpty();

        Files.write(files.resolve("orders-r/R__orders_view.sql"),
                "CREATE OR REPLACE VIEW orders_view AS SELECT id, id * 2 AS twice FROM orders;"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(schemora(db, "orders", location).migrate().getAppliedMigrations())
                .containsExactly("R__orders_view.sql");
    }

    // ---- modes and configuration --------------------------------------------------------------------------

    @Test
    void validateModeFailsOnPendingAndChangesNothing() {
        DataSource db = newDatabase();
        Schemora validating = Schemora.builder().dataSource(db).serviceName("orders").locations(ordersV1V5())
                .mode(Mode.VALIDATE).build();

        assertThatThrownBy(validating::migrate).hasMessageContaining("2 migration(s) not applied yet");
        assertThat(validating.history()).isEmpty(); // not even the history table was created

        schemora(db, "orders", ordersV1V5()).migrate();
        assertThat(validating.migrate().getCurrentVersion()).isEqualTo("5");
    }

    @Test
    void serviceNameIsRequiredAndNormalised() {
        assertThatThrownBy(() -> Schemora.builder().dataSource(newDatabase()).build())
                .hasMessageContaining("serviceName is required");
        assertThatThrownBy(() -> Schemora.builder().dataSource(newDatabase()).serviceName("orders service").build())
                .hasMessageContaining("is invalid");
        assertThat(Schemora.builder().dataSource(newDatabase()).serviceName("  Orders ").build().getServiceName())
                .isEqualTo("orders");
    }

    @Test
    void customHistoryTableName() {
        DataSource db = newDatabase();
        Schemora.builder().dataSource(db).serviceName("orders").locations(ordersV1V5())
                .historyTable("platform_migrations").build().migrate();

        assertThat(Schemora.builder().dataSource(db).serviceName("x").historyTable("platform_migrations").build()
                .history()).hasSize(2);
        assertThat(schemora(db, "x", ordersV1V5()).history()).isEmpty(); // default table untouched
    }
}
