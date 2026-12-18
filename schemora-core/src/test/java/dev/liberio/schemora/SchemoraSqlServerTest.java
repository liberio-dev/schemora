package dev.liberio.schemora;

import com.microsoft.sqlserver.jdbc.SQLServerDataSource;
import dev.liberio.schemora.internal.db.DatabaseLock;
import dev.liberio.schemora.internal.db.SqlServerDialect;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.MSSQLServerContainer;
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
import java.util.List;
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

/**
 * The engine against real Microsoft SQL Server 2022 (Docker via Testcontainers). Skipped without Docker.
 * Running the image accepts the SQL Server Developer Edition EULA (free for development and testing).
 */
@Testcontainers(disabledWithoutDocker = true)
class SchemoraSqlServerTest {

    @Container
    static final MSSQLServerContainer<?> MSSQL =
            new MSSQLServerContainer<>("mcr.microsoft.com/mssql/server:2022-latest").acceptLicense();

    private static final AtomicInteger DATABASES = new AtomicInteger();

    @TempDir
    Path files;

    private DataSource shared;

    @BeforeEach
    void freshDatabase() throws SQLException {
        String name = "db_" + DATABASES.incrementAndGet();
        try (Connection c = mssql("master").getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        shared = mssql(name);
    }

    private static DataSource mssql(String database) {
        SQLServerDataSource ds = new SQLServerDataSource();
        ds.setURL("jdbc:sqlserver://" + MSSQL.getHost() + ":" + MSSQL.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=false");
        ds.setUser(MSSQL.getUsername());
        ds.setPassword(MSSQL.getPassword());
        return ds;
    }

    private static Schemora schemora(DataSource db, String service, String location) {
        return Schemora.builder().dataSource(db).serviceName(service).locations(location).build();
    }

    private String catalog() {
        return folder(files, "catalog",
                "V1__create_products.sql", "CREATE TABLE products (id BIGINT PRIMARY KEY);",
                "V5__add_discount.sql", "ALTER TABLE products ADD discount_percent DECIMAL(5,2);");
    }

    private String orders() {
        return folder(files, "orders",
                "V1__create_purchase_orders.sql", "CREATE TABLE purchase_orders (id BIGINT PRIMARY KEY);",
                "V5__add_invoice.sql", "ALTER TABLE purchase_orders ADD invoice_number NVARCHAR(30);");
    }

    private boolean tableExists(String table) throws SQLException {
        try (Connection c = shared.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT OBJECT_ID(N'" + table + "', N'U')")) {
            rs.next();
            return rs.getObject(1) != null;
        }
    }

    @Test
    void a1_a2_a6_twoServicesSameVersionsOneDatabase() throws SQLException {
        schemora(shared, "catalog-service", catalog()).migrate();
        schemora(shared, "order-service", orders()).migrate();
        schemora(shared, "catalog-service", catalog()).migrate();

        List<HistoryEntry> history = schemora(shared, "x", catalog()).history();
        assertThat(history).extracting(e -> e.getServiceName() + ":" + e.getVersion() + ":" + e.getStatus())
                .containsExactly("catalog-service:1:SUCCESS", "catalog-service:5:SUCCESS",
                        "order-service:1:SUCCESS", "order-service:5:SUCCESS");
        assertThat(history).allMatch(e -> e.getInstalledOn() != null);
        try (Connection c = shared.getConnection()) {
            assertThat(c.getMetaData().getDatabaseProductName()).isEqualTo("Microsoft SQL Server");
        }
    }

    @Test
    void repeatableMigrationsOfSeveralServicesCoexist() throws Exception {
        // SQL Server treats NULLs as equal in UNIQUE constraints; the filtered index must allow many NULL versions
        String catalog = folder(files, "catalog-r",
                "V1__create.sql", "CREATE TABLE products (id BIGINT PRIMARY KEY, amount DECIMAL(12,2));",
                "R__product_summary.sql", "CREATE OR ALTER VIEW product_summary AS SELECT COUNT(*) AS n FROM products;",
                "R__product_total.sql", "CREATE OR ALTER VIEW product_total AS SELECT SUM(amount) AS t FROM products;");
        String orders = folder(files, "orders-r",
                "V1__create.sql", "CREATE TABLE purchase_orders (id BIGINT PRIMARY KEY);",
                "R__orders_summary.sql", "CREATE OR ALTER VIEW orders_summary AS SELECT COUNT(*) AS n FROM purchase_orders;");

        schemora(shared, "catalog-service", catalog).migrate();
        schemora(shared, "order-service", orders).migrate();
        Files.write(files.resolve("catalog-r/R__product_summary.sql"),
                "CREATE OR ALTER VIEW product_summary AS SELECT COUNT(*) AS n, MAX(id) AS last_id FROM products;"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(schemora(shared, "catalog-service", catalog).migrate().getAppliedMigrations())
                .containsExactly("R__product_summary.sql");

        assertThat(schemora(shared, "x", catalog).history()).filteredOn(HistoryEntry::isRepeatable).hasSize(4);
        assertThatThrownBy(() -> {
            try (Connection c = shared.getConnection(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO schemora_history (service_name, version, description, type, script, status) "
                        + "VALUES ('catalog-service', '1', 'dup', 'SQL', 'V1__dup.sql', 'SUCCESS')");
            }
        }).hasMessageContaining("duplicate key");
    }

    @Test
    void a5_manyPodsAtOnceApplyEachMigrationExactlyOnce() throws Exception {
        final String[] services = {"customer-service", "catalog-service", "order-service"};
        final List<String> locations = new ArrayList<String>();
        for (String s : services) {
            String t = s.replace("-service", "") + "_t";
            locations.add(folder(files, "a5-" + s,
                    "V1__create.sql", "CREATE TABLE " + t + " (id BIGINT PRIMARY KEY);",
                    "V2__slow.sql", "WAITFOR DELAY '00:00:00.200'; ALTER TABLE " + t + " ADD a INT;",
                    "V3__more.sql", "ALTER TABLE " + t + " ADD b INT;"));
        }
        ExecutorService pool = Executors.newFixedThreadPool(12);
        final CountDownLatch start = new CountDownLatch(1);
        List<Future<MigrateResult>> results = new ArrayList<Future<MigrateResult>>();
        try {
            for (int pod = 0; pod < 4; pod++) {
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
            int applied = 0;
            for (Future<MigrateResult> r : results) {
                applied += r.get(3, TimeUnit.MINUTES).getAppliedMigrations().size();
            }
            assertThat(applied).isEqualTo(9);
        } finally {
            pool.shutdownNow();
        }
        assertThat(schemora(shared, "x", locations.get(0)).history()).hasSize(9).allMatch(HistoryEntry::isSuccess);
    }

    @Test
    void killedPodNeverLeavesAStuckLock() throws Exception {
        schemora(shared, "catalog-service", catalog()).migrate();
        Connection crashingPod = shared.getConnection();
        DatabaseLock held = new SqlServerDialect().acquireLock(crashingPod, "schemora:schemora_history",
                Duration.ofSeconds(5));
        int spid;
        try (Statement st = crashingPod.createStatement(); ResultSet rs = st.executeQuery("SELECT @@SPID")) {
            rs.next();
            spid = rs.getInt(1);
        }
        final Schemora orders = Schemora.builder().dataSource(shared).serviceName("order-service")
                .locations(orders()).lockTimeout(Duration.ofMinutes(1)).build();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<MigrateResult> waiting = pool.submit(new Callable<MigrateResult>() {
                @Override
                public MigrateResult call() {
                    return orders.migrate();
                }
            });
            assertThatThrownBy(() -> waiting.get(1500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            try (Connection admin = shared.getConnection(); Statement st = admin.createStatement()) {
                st.execute("KILL " + spid);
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
                "V1__create_purchase_orders.sql", "CREATE TABLE purchase_orders (id BIGINT PRIMARY KEY);",
                "V2__broken.sql", "CREATE TABLE redemption_audit (id INT);\nALTER TABLE purchase_ordrs ADD x INT;");

        assertThatThrownBy(() -> schemora(shared, "order-service", location).migrate())
                .hasMessageContaining("failed at statement #2 of 2")
                .hasMessageContaining("rolled back");
        assertThat(tableExists("redemption_audit")).isFalse();
        assertThat(schemora(shared, "order-service", location).history())
                .extracting(HistoryEntry::getVersion).containsExactly("1");

        Files.write(files.resolve("orders-tx/V2__broken.sql"),
                "CREATE TABLE redemption_audit (id INT);".getBytes(StandardCharsets.UTF_8));
        assertThat(schemora(shared, "order-service", location).migrate().getAppliedMigrations())
                .containsExactly("V2__broken.sql");
    }

    @Test
    void storedProcedureTriggerAndGoBatches() throws SQLException {
        String location = folder(files, "price-proc",
                "V1__create_price_history.sql", "CREATE TABLE price_history (\n"
                        + "  code NVARCHAR(20) NOT NULL,\n  price DECIMAL(12,4) NOT NULL,\n"
                        + "  updated_on DATETIME2 NULL\n);\nGO\n",
                "V2__proc.sql", "CREATE OR ALTER PROCEDURE dbo.add_price @c NVARCHAR(20), @n DECIMAL(12,4)\nAS\n"
                        + "BEGIN\n  SET NOCOUNT ON;\n  INSERT INTO price_history (code, price) VALUES (@c, @n);\nEND;\n"
                        + "GO\n"
                        + "CREATE TRIGGER price_touch ON price_history AFTER INSERT AS\n"
                        + "BEGIN\n  SET NOCOUNT ON;\n"
                        + "  UPDATE h SET updated_on = SYSUTCDATETIME() FROM price_history h\n"
                        + "  JOIN inserted i ON i.code = h.code;\nEND\n"
                        + "GO\n"
                        + "EXEC dbo.add_price N'SKU-1001', 52.1834;\n"
                        + "EXEC dbo.add_price @c = N'SKU-2002', @n = 31.07;\n");

        assertThat(schemora(shared, "pricing-service", location).migrate().getAppliedMigrations()).hasSize(2);
        try (Connection c = shared.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM price_history WHERE updated_on IS NOT NULL")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(2);
        }
    }

    @Test
    void a3_flywayHistoryOnSqlServerIsTakenOver() {
        String location = catalog();
        Flyway.configure().dataSource(shared).locations(location).load().migrate();

        MigrateResult result = schemora(shared, "catalog-service", location).migrate();

        assertThat(result.getAppliedMigrations()).isEmpty();
        assertThat(schemora(shared, "x", location).history()).extracting(HistoryEntry::getType)
                .containsExactly("IMPORTED", "IMPORTED");
    }

    @Test
    void historyInSeparateSchema() throws SQLException {
        try (Connection c = shared.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA platform_meta");
        }
        Schemora.builder().dataSource(shared).serviceName("catalog-service").locations(catalog())
                .historySchema("platform_meta").build().migrate();

        assertThat(Schemora.builder().dataSource(shared).serviceName("x").historySchema("platform_meta").build()
                .history()).hasSize(2);
        assertThat(tableExists("dbo.schemora_history")).isFalse();
    }
}
