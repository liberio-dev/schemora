package dev.liberio.schemora;

import dev.liberio.schemora.internal.db.DatabaseLock;
import dev.liberio.schemora.internal.db.PostgresDialect;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.liberio.schemora.TestMigrations.folder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The same engine against a real PostgreSQL (Docker via Testcontainers). Skipped when Docker is unavailable. */
@Testcontainers(disabledWithoutDocker = true)
class SchemoraPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final AtomicInteger DATABASES = new AtomicInteger();

    @TempDir
    Path files;

    private DataSource shared;

    @BeforeEach
    void freshDatabase() throws SQLException {
        shared = newDatabase();
    }

    /** A brand-new, empty database inside the container. */
    private static DataSource newDatabase() throws SQLException {
        String name = "db_" + DATABASES.incrementAndGet();
        try (Connection c = dataSource(POSTGRES.getDatabaseName()).getConnection();
             Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        return dataSource(name);
    }

    private static PGSimpleDataSource dataSource(String database) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setServerNames(new String[]{POSTGRES.getHost()});
        ds.setPortNumbers(new int[]{POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)});
        ds.setDatabaseName(database);
        ds.setUser(POSTGRES.getUsername());
        ds.setPassword(POSTGRES.getPassword());
        return ds;
    }

    private static Schemora schemora(DataSource db, String service, String location) {
        return Schemora.builder().dataSource(db).serviceName(service).locations(location).build();
    }

    private String orders() {
        return folder(files, "orders",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "V5__add_status.sql", "ALTER TABLE orders ADD COLUMN status VARCHAR(20);");
    }

    private String billing() {
        return folder(files, "billing",
                "V1__create_invoices.sql", "CREATE TABLE invoices (id BIGINT PRIMARY KEY);",
                "V5__add_tax.sql", "ALTER TABLE invoices ADD COLUMN tax NUMERIC(10,2);");
    }

    @Test
    void a1_a2_a6_twoServicesSameVersionsOneDatabase() {
        schemora(shared, "orders", orders()).migrate();
        schemora(shared, "billing", billing()).migrate();
        schemora(shared, "orders", orders()).migrate(); // restart: sees billing's rows, does not care

        List<HistoryEntry> history = schemora(shared, "orders", orders()).history();
        assertThat(history).extracting(e -> e.getServiceName() + ":" + e.getVersion() + ":" + e.getStatus())
                .containsExactly("orders:1:SUCCESS", "orders:5:SUCCESS", "billing:1:SUCCESS", "billing:5:SUCCESS");
        assertThat(history.get(0).getInstalledBy()).isEqualTo(POSTGRES.getUsername());
    }

    @Test
    void a4_sameConfigOnOwnDatabaseAndSharedDatabase() throws SQLException {
        DataSource own = newDatabase();
        schemora(shared, "billing", billing()).migrate();

        MigrateResult onOwn = schemora(own, "orders", orders()).migrate();
        MigrateResult onShared = schemora(shared, "orders", orders()).migrate();

        assertThat(onShared.getAppliedMigrations()).isEqualTo(onOwn.getAppliedMigrations());
        assertThat(onShared.getCurrentVersion()).isEqualTo("5");
    }

    @Test
    void a5_manyPodsOfSeveralServicesStartingAtOnceApplyEachMigrationExactlyOnce() throws Exception {
        final String[] services = {"orders", "billing", "users"};
        final List<String> locations = new ArrayList<String>();
        for (String s : services) {
            locations.add(folder(files, "a5-" + s,
                    "V1__create.sql", "CREATE TABLE " + s + "_t (id BIGINT PRIMARY KEY);",
                    "V2__slow.sql", "SELECT pg_sleep(0.2); ALTER TABLE " + s + "_t ADD COLUMN a INT;",
                    "V3__more.sql", "ALTER TABLE " + s + "_t ADD COLUMN b INT;"));
        }
        int podsPerService = 5;
        ExecutorService pool = Executors.newFixedThreadPool(services.length * podsPerService);
        final CountDownLatch start = new CountDownLatch(1);
        List<Future<MigrateResult>> results = new ArrayList<Future<MigrateResult>>();
        try {
            for (int pod = 0; pod < podsPerService; pod++) {
                for (int i = 0; i < services.length; i++) {
                    final Schemora s = schemora(shared, services[i], locations.get(i));
                    results.add(pool.submit(new Callable<MigrateResult>() {
                        @Override
                        public MigrateResult call() throws Exception {
                            start.await();
                            return s.migrate();
                        }
                    }));
                }
            }
            start.countDown();
            int totalApplied = 0;
            for (Future<MigrateResult> r : results) {
                totalApplied += r.get(2, TimeUnit.MINUTES).getAppliedMigrations().size(); // throws if any pod failed
            }
            assertThat(totalApplied).isEqualTo(services.length * 3);
        } finally {
            pool.shutdownNow();
        }

        List<HistoryEntry> history = schemora(shared, "orders", locations.get(0)).history();
        assertThat(history).hasSize(services.length * 3).allMatch(HistoryEntry::isSuccess);
        Set<String> keys = new HashSet<String>();
        for (HistoryEntry e : history) {
            keys.add(e.getServiceName() + ":" + e.getVersion());
        }
        assertThat(keys).hasSize(services.length * 3);
    }

    @Test
    void killedPodNeverLeavesAStuckLock() throws Exception {
        schemora(shared, "orders", orders()).migrate(); // creates the history table
        Connection crashingPod = shared.getConnection();
        DatabaseLock held = new PostgresDialect().acquireLock(crashingPod, "schemora:schemora_history",
                Duration.ofSeconds(5));
        int crashingPid = pid(crashingPod);

        final Schemora billing = Schemora.builder().dataSource(shared).serviceName("billing").locations(billing())
                .lockTimeout(Duration.ofMinutes(1)).build();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<MigrateResult> waiting = pool.submit(new Callable<MigrateResult>() {
                @Override
                public MigrateResult call() {
                    return billing.migrate();
                }
            });
            assertThatThrownBy(() -> waiting.get(1500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

            // simulate "pod killed": the server drops its session, no unlock is ever sent
            try (Connection admin = shared.getConnection(); Statement st = admin.createStatement()) {
                st.execute("SELECT pg_terminate_backend(" + crashingPid + ")");
            }

            assertThat(waiting.get(30, TimeUnit.SECONDS).getAppliedMigrations()).hasSize(2);
        } finally {
            pool.shutdownNow();
            held.release();
            crashingPod.close();
        }
    }

    @Test
    void failedMigrationIsRolledBackCompletelyAndRetriedAfterFix() throws Exception {
        String location = folder(files, "orders-tx",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY);",
                "V2__broken.sql", "CREATE TABLE half_done (id INT);\nALTER TABLE no_such_table ADD COLUMN x INT;");

        assertThatThrownBy(() -> schemora(shared, "orders", location).migrate())
                .hasMessageContaining("failed at statement #2 of 2")
                .hasMessageContaining("rolled back");
        assertThat(tableExists("half_done")).isFalse();
        assertThat(schemora(shared, "orders", location).history())
                .extracting(HistoryEntry::getVersion).containsExactly("1"); // no FAILED row: nothing to repair

        Files.write(files.resolve("orders-tx/V2__broken.sql"),
                "CREATE TABLE half_done (id INT);".getBytes(StandardCharsets.UTF_8));
        assertThat(schemora(shared, "orders", location).migrate().getAppliedMigrations())
                .containsExactly("V2__broken.sql");
    }

    @Test
    void postgresSpecificsFunctionsAndConcurrentIndexes() {
        String location = folder(files, "orders-pg",
                "V1__create_orders.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY, status TEXT, updated TIMESTAMPTZ);",
                "V2__trigger_fn.sql",
                "CREATE FUNCTION touch() RETURNS trigger AS $$\nBEGIN\n  NEW.updated := now();\n  RETURN NEW;\nEND;\n"
                        + "$$ LANGUAGE plpgsql;\n"
                        + "CREATE TRIGGER orders_touch BEFORE UPDATE ON orders FOR EACH ROW EXECUTE FUNCTION touch();",
                "V3__index.sql", "CREATE INDEX CONCURRENTLY orders_status_idx ON orders (status);");

        assertThat(schemora(shared, "orders", location).migrate().getAppliedMigrations()).hasSize(3);
    }

    @Test
    void t3_schemaPerServiceWithHistoryInItsOwnSchema() throws Exception {
        try (Connection c = shared.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA orders; CREATE SCHEMA billing; CREATE SCHEMA schemora");
        }
        String orders = folder(files, "t3-orders", "V1__create.sql", "CREATE TABLE orders.orders (id BIGINT);");
        String billing = folder(files, "t3-billing", "V1__create.sql", "CREATE TABLE billing.invoices (id BIGINT);");

        Schemora.builder().dataSource(shared).serviceName("orders").locations(orders).historySchema("schemora")
                .build().migrate();
        Schemora.builder().dataSource(shared).serviceName("billing").locations(billing).historySchema("schemora")
                .build().migrate();

        assertThat(Schemora.builder().dataSource(shared).serviceName("x").historySchema("schemora").build().history())
                .extracting(HistoryEntry::getServiceName).containsExactly("orders", "billing");
        assertThat(tableExists("schemora_history")).isFalse(); // nothing in public
    }

    @Test
    void a3_flywayHistoryOnPostgresIsTakenOver() {
        String location = orders();
        Flyway.configure().dataSource(shared).locations(location).load().migrate();

        MigrateResult result = schemora(shared, "orders", location).migrate();

        assertThat(result.getAppliedMigrations()).isEmpty();
        assertThat(result.getCurrentVersion()).isEqualTo("5");
        assertThat(schemora(shared, "x", location).history()).extracting(HistoryEntry::getType)
                .containsExactly("IMPORTED", "IMPORTED");
    }

    private static int pid(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private boolean tableExists(String table) throws SQLException {
        try (Connection c = shared.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT to_regclass('public." + table + "') IS NOT NULL")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }
}
