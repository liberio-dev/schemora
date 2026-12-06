package dev.liberio.schemora;

import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static dev.liberio.schemora.TestMigrations.folder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Switching from Flyway (criterion A3), baselines for existing databases, and repair. Flyway histories are created by
 * real Flyway 9, exactly as a team's existing database would contain them.
 */
class FlywayImportBaselineRepairTest {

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

    private static void flyway(DataSource db, String location) {
        Flyway.configure().dataSource(db).locations(location)
                .outOfOrder(true).ignoreMigrationPatterns("*:missing")   // how teams make Flyway "work" when shared
                .load().migrate();
    }

    private static int flywayRowCount(DataSource db) throws Exception {
        try (Connection c = db.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM \"flyway_schema_history\"")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private String sipService() {
        return folder(files, "sip-service",
                "V1__create_sip_mandates.sql", "CREATE TABLE sip_mandates (id BIGINT PRIMARY KEY, amount DECIMAL(12,2));",
                "V2__add_step_up.sql", "ALTER TABLE sip_mandates ADD COLUMN step_up_percent DECIMAL(5,2);",
                "R__active_sips.sql", "CREATE OR REPLACE VIEW active_sips AS SELECT id FROM sip_mandates;");
    }

    // ---- A3: a service previously on plain Flyway switches over without re-running anything ------------------

    @Test
    void a3_serviceWithItsOwnFlywayHistorySwitchesWithoutRerunningAnything() throws Exception {
        DataSource db = newDatabase();
        String location = sipService();
        flyway(db, location);
        int flywayRowsBefore = flywayRowCount(db);

        MigrateResult result = schemora(db, "sip-service", location).migrate();

        assertThat(result.getAppliedMigrations()).isEmpty();            // CREATE TABLE would have failed otherwise
        assertThat(result.getCurrentVersion()).isEqualTo("2");
        List<HistoryEntry> history = schemora(db, "sip-service", location).history();
        assertThat(history).extracting(e -> e.getVersion() + ":" + e.getType() + ":" + e.getScript())
                .containsExactly("1:IMPORTED:V1__create_sip_mandates.sql", "2:IMPORTED:V2__add_step_up.sql",
                        "null:IMPORTED:R__active_sips.sql");
        assertThat(history).allMatch(e -> "(flyway)".equals(e.getHost()) && e.isSuccess());
        assertThat(flywayRowCount(db)).isEqualTo(flywayRowsBefore);     // Flyway table untouched

        folder(files, "sip-service", "V3__add_pause.sql", "ALTER TABLE sip_mandates ADD COLUMN paused BOOLEAN;");
        assertThat(schemora(db, "sip-service", location).migrate().getAppliedMigrations())
                .containsExactly("V3__add_pause.sql");
    }

    @Test
    void sharedFlywayHistoryIsSplitBetweenServicesByChecksum() throws Exception {
        DataSource db = newDatabase();
        String sip = folder(files, "sip",
                "V1__create_sip_mandates.sql", "CREATE TABLE sip_mandates (id BIGINT PRIMARY KEY);",
                "V2__add_amount.sql", "ALTER TABLE sip_mandates ADD COLUMN amount DECIMAL(12,2);");
        // teams sharing one Flyway table had to reserve version numbers: orders got 3 and 4
        String orders = folder(files, "orders",
                "V3__create_mf_orders.sql", "CREATE TABLE mf_orders (id BIGINT PRIMARY KEY);",
                "V4__add_folio.sql", "ALTER TABLE mf_orders ADD COLUMN folio VARCHAR(30);");
        flyway(db, sip);
        flyway(db, orders);

        assertThat(schemora(db, "sip-service", sip).migrate().getAppliedMigrations()).isEmpty();
        assertThat(schemora(db, "order-service", orders).migrate().getAppliedMigrations()).isEmpty();

        assertThat(schemora(db, "x", sip).history())
                .extracting(e -> e.getServiceName() + ":" + e.getVersion())
                .containsExactly("sip-service:1", "sip-service:2", "order-service:3", "order-service:4");
    }

    @Test
    void ambiguousRowInSharedFlywayHistoryStopsInsteadOfGuessing() throws Exception {
        DataSource db = newDatabase();
        String kyc = folder(files, "kyc",
                "V1__init.sql", "CREATE TABLE investors (id BIGINT PRIMARY KEY);",
                "V2__add_pan.sql", "ALTER TABLE investors ADD COLUMN pan VARCHAR(10);");
        flyway(db, kyc);
        // a different service that also has a file called V1__init.sql, with other content
        String payments = folder(files, "payments",
                "V1__init.sql", "CREATE TABLE payments (id BIGINT PRIMARY KEY);");
        // ...and the table also has rows that are clearly not payments' (kyc V2), so it is a shared table

        assertThatThrownBy(() -> schemora(db, "payment-service", payments).migrate())
                .isInstanceOf(SchemoraException.class)
                .hasMessageContaining("Cannot safely import the Flyway history of service 'payment-service'")
                .hasMessageContaining("V1 V1__init.sql");
        assertThat(schemora(db, "kyc-service", kyc).migrate().getAppliedMigrations()).isEmpty(); // kyc unaffected
    }

    @Test
    void editedFileInDedicatedFlywayHistoryIsReportedLikeFlywayWould() throws Exception {
        DataSource db = newDatabase();
        String location = sipService();
        flyway(db, location);
        Files.write(files.resolve("sip-service/V1__create_sip_mandates.sql"),
                "CREATE TABLE sip_mandates (id BIGINT PRIMARY KEY, amount DECIMAL(12,2), x INT);"
                        .getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> schemora(db, "sip-service", location).migrate())
                .hasMessageContaining("V1__create_sip_mandates.sql was changed after it was applied");
    }

    @Test
    void flywayBaselineIsTakenOver() throws Exception {
        DataSource db = newDatabase();
        String location = folder(files, "nav",
                "V1__create_schemes.sql", "CREATE TABLE schemes (code VARCHAR(20) PRIMARY KEY);",
                "V2__create_nav.sql", "CREATE TABLE nav_history (code VARCHAR(20), nav DECIMAL(12,4));",
                "V3__index_nav.sql", "CREATE INDEX nav_code_idx ON nav_history (code);");
        // the database was created by hand up to V2, then Flyway was introduced with a baseline at 2
        try (Connection c = db.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE schemes (code VARCHAR(20) PRIMARY KEY)");
            st.execute("CREATE TABLE nav_history (code VARCHAR(20), nav DECIMAL(12,4))");
        }
        Flyway.configure().dataSource(db).locations(location).baselineVersion("2").baselineOnMigrate(true)
                .load().migrate();

        MigrateResult result = schemora(db, "nav-service", location).migrate();

        assertThat(result.getAppliedMigrations()).isEmpty();
        assertThat(result.getCurrentVersion()).isEqualTo("3");
        assertThat(schemora(db, "nav-service", location).history())
                .extracting(e -> e.getVersion() + ":" + e.getType())
                .containsExactly("2:BASELINE", "3:IMPORTED");
    }

    @Test
    void validateModeAcceptsAFlywayManagedDatabaseWithoutWritingAnything() {
        DataSource db = newDatabase();
        String location = sipService();
        flyway(db, location);

        Schemora validating = Schemora.builder().dataSource(db).serviceName("sip-service").locations(location)
                .mode(Mode.VALIDATE).build();

        assertThat(validating.migrate().getCurrentVersion()).isEqualTo("2");
        assertThat(validating.history()).isEmpty(); // nothing written in validate mode
    }

    @Test
    void importCanBeSwitchedOff() {
        DataSource db = newDatabase();
        String location = sipService();
        flyway(db, location);

        assertThatThrownBy(() -> Schemora.builder().dataSource(db).serviceName("sip-service").locations(location)
                .flywayImport(false).build().migrate())
                .hasMessageContaining("failed at statement #1"); // tries to CREATE an existing table
    }

    // ---- baseline ------------------------------------------------------------------------------------------

    @Test
    void baselineSkipsMigrationsTheDatabaseAlreadyContains() throws Exception {
        DataSource db = newDatabase();
        try (Connection c = db.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE payments (id BIGINT PRIMARY KEY, amount DECIMAL(12,2))"); // made by hand years ago
        }
        String location = folder(files, "payments",
                "V1__create_payments.sql", "CREATE TABLE payments (id BIGINT PRIMARY KEY);",
                "V2__add_amount.sql", "ALTER TABLE payments ADD COLUMN amount DECIMAL(12,2);",
                "V3__add_utr.sql", "ALTER TABLE payments ADD COLUMN utr VARCHAR(22);");

        MigrateResult result = Schemora.builder().dataSource(db).serviceName("payment-service").locations(location)
                .baselineVersion("2").build().migrate();

        assertThat(result.getAppliedMigrations()).containsExactly("V3__add_utr.sql");
        assertThat(schemora(db, "payment-service", location).history())
                .extracting(e -> e.getVersion() + ":" + e.getType())
                .containsExactly("2:BASELINE", "3:SQL");
    }

    @Test
    void baselineIsIgnoredOnceTheServiceHasHistory() {
        DataSource db = newDatabase();
        String location = folder(files, "payments2",
                "V1__create_payments.sql", "CREATE TABLE payments (id BIGINT PRIMARY KEY);");
        schemora(db, "payment-service", location).migrate();

        folder(files, "payments2", "V2__add_amount.sql", "ALTER TABLE payments ADD COLUMN amount DECIMAL(12,2);");
        MigrateResult result = Schemora.builder().dataSource(db).serviceName("payment-service").locations(location)
                .baselineVersion("5").build().migrate();

        assertThat(result.getAppliedMigrations()).containsExactly("V2__add_amount.sql");
    }

    // ---- repair --------------------------------------------------------------------------------------------

    @Test
    void repairRemovesOwnFailedRowSoTheFixedMigrationRuns() throws Exception {
        DataSource db = newDatabase();
        String location = folder(files, "orders-repair",
                "V1__create_mf_orders.sql", "CREATE TABLE mf_orders (id BIGINT PRIMARY KEY);",
                "V2__broken.sql", "ALTER TABLE mf_ordrs ADD COLUMN units DECIMAL(18,4);");
        assertThatThrownBy(() -> schemora(db, "order-service", location).migrate()).hasMessageContaining("FAILED");

        Files.write(files.resolve("orders-repair/V2__broken.sql"),
                "ALTER TABLE mf_orders ADD COLUMN units DECIMAL(18,4);".getBytes(StandardCharsets.UTF_8));
        RepairResult repair = schemora(db, "order-service", location).repair();

        assertThat(repair.getRemovedFailedMigrations()).containsExactly("V2__broken.sql");
        assertThat(schemora(db, "order-service", location).migrate().getAppliedMigrations())
                .containsExactly("V2__broken.sql");
    }

    @Test
    void repairRealignsChecksumAfterHarmlessEditAndTouchesOnlyOwnRows() throws Exception {
        DataSource db = newDatabase();
        String sip = folder(files, "sip-repair",
                "V1__create.sql", "CREATE TABLE sip_mandates (id BIGINT PRIMARY KEY);");
        String orders = folder(files, "orders-repair2",
                "V1__create.sql", "CREATE TABLE mf_orders (id BIGINT PRIMARY KEY);");
        schemora(db, "sip-service", sip).migrate();
        schemora(db, "order-service", orders).migrate();
        Integer ordersChecksum = schemora(db, "x", orders).history().get(1).getChecksum();

        Files.write(files.resolve("sip-repair/V1__create.sql"),
                "-- SIP mandates\nCREATE TABLE sip_mandates (id BIGINT PRIMARY KEY);".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> schemora(db, "sip-service", sip).migrate()).hasMessageContaining("was changed");

        assertThat(schemora(db, "sip-service", sip).repair().getRealignedChecksums()).containsExactly("V1__create.sql");
        assertThat(schemora(db, "sip-service", sip).migrate().getAppliedMigrations()).isEmpty();
        assertThat(schemora(db, "x", orders).history().get(1).getChecksum()).isEqualTo(ordersChecksum);
    }

    @Test
    void repairOnFreshDatabaseDoesNothing() {
        RepairResult r = schemora(newDatabase(), "sip-service", sipService()).repair();
        assertThat(r.getRemovedFailedMigrations()).isEmpty();
        assertThat(r.getRealignedChecksums()).isEmpty();
    }
}
