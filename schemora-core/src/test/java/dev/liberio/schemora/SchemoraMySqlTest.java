package dev.liberio.schemora;

import com.mysql.cj.jdbc.MysqlDataSource;
import dev.liberio.schemora.internal.db.DatabaseLock;
import dev.liberio.schemora.internal.db.MySqlDialect;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mariadb.jdbc.MariaDbDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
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

/** The engine against real MySQL 8.4 and MariaDB 11 (Docker via Testcontainers). Skipped without Docker. */
@Testcontainers(disabledWithoutDocker = true)
class SchemoraMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4").withUsername("root");

    @Container
    static final MariaDBContainer<?> MARIADB = new MariaDBContainer<>("mariadb:11.4").withUsername("root");

    private static final AtomicInteger DATABASES = new AtomicInteger();

    @TempDir
    Path files;

    private DataSource shared;

    @BeforeEach
    void freshDatabase() throws SQLException {
        shared = newMySqlDatabase();
    }

    private static DataSource newMySqlDatabase() throws SQLException {
        String name = "db_" + DATABASES.incrementAndGet();
        try (Connection c = mysql(MYSQL.getDatabaseName()).getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        return mysql(name);
    }

    private static MysqlDataSource mysql(String database) {
        MysqlDataSource ds = new MysqlDataSource();
        ds.setUrl("jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306) + "/" + database);
        ds.setUser(MYSQL.getUsername());
        ds.setPassword(MYSQL.getPassword());
        return ds;
    }

    private static Schemora schemora(DataSource db, String service, String location) {
        return Schemora.builder().dataSource(db).serviceName(service).locations(location).build();
    }

    private String catalog() {
        return folder(files, "catalog",
                "V1__create_products.sql", "CREATE TABLE products (id BIGINT PRIMARY KEY);",
                "V5__add_discount.sql", "ALTER TABLE products ADD COLUMN discount_percent DECIMAL(5,2);");
    }

    private String orders() {
        return folder(files, "orders",
                "V1__create_purchase_orders.sql", "CREATE TABLE purchase_orders (id BIGINT PRIMARY KEY);",
                "V5__add_invoice.sql", "ALTER TABLE purchase_orders ADD COLUMN invoice_number VARCHAR(30);");
    }

    @Test
    void a1_a2_a6_twoServicesSameVersionsOneDatabase() {
        schemora(shared, "catalog-service", catalog()).migrate();
        schemora(shared, "order-service", orders()).migrate();
        schemora(shared, "catalog-service", catalog()).migrate();

        assertThat(schemora(shared, "x", catalog()).history())
                .extracting(e -> e.getServiceName() + ":" + e.getVersion() + ":" + e.getStatus())
                .containsExactly("catalog-service:1:SUCCESS", "catalog-service:5:SUCCESS",
                        "order-service:1:SUCCESS", "order-service:5:SUCCESS");
    }

    @Test
    void a5_manyPodsAtOnceApplyEachMigrationExactlyOnce() throws Exception {
        final String[] services = {"customer-service", "catalog-service", "order-service"};
        final List<String> locations = new ArrayList<String>();
        for (String s : services) {
            String t = s.replace("-service", "") + "_t";
            locations.add(folder(files, "a5-" + s,
                    "V1__create.sql", "CREATE TABLE " + t + " (id BIGINT PRIMARY KEY);",
                    "V2__slow.sql", "DO SLEEP(0.2); ALTER TABLE " + t + " ADD COLUMN a INT;",
                    "V3__more.sql", "ALTER TABLE " + t + " ADD COLUMN b INT;"));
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
                applied += r.get(2, TimeUnit.MINUTES).getAppliedMigrations().size();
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
        DatabaseLock held = new MySqlDialect("MySQL").acquireLock(crashingPod, "schemora:schemora_history",
                Duration.ofSeconds(5));
        long connectionId;
        try (Statement st = crashingPod.createStatement(); ResultSet rs = st.executeQuery("SELECT CONNECTION_ID()")) {
            rs.next();
            connectionId = rs.getLong(1);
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
                st.execute("KILL " + connectionId);
            }
            assertThat(waiting.get(30, TimeUnit.SECONDS).getAppliedMigrations()).hasSize(2);
        } finally {
            pool.shutdownNow();
            held.release();
            crashingPod.close();
        }
    }

    @Test
    void failedMigrationRecordsFailedRowBecauseMysqlCannotRollBackDdl() {
        String location = folder(files, "orders-fail",
                "V1__create_purchase_orders.sql", "CREATE TABLE purchase_orders (id BIGINT PRIMARY KEY);",
                "V2__half.sql", "CREATE TABLE redemption_audit (id BIGINT);\nALTER TABLE purchase_ordrs ADD COLUMN x INT;");

        assertThatThrownBy(() -> schemora(shared, "order-service", location).migrate())
                .hasMessageContaining("failed at statement #2 of 2")
                .hasMessageContaining("MySQL cannot roll back schema changes");
        assertThat(schemora(shared, "x", location).history())
                .extracting(e -> e.getVersion() + ":" + e.getStatus()).containsExactly("1:SUCCESS", "2:FAILED");
        assertThat(schemora(shared, "catalog-service", catalog()).migrate().getAppliedMigrations()).hasSize(2);
    }

    @Test
    void storedProcedureWithDelimiter() {
        String location = folder(files, "price-proc",
                "V1__create_price_history.sql", "CREATE TABLE price_history (code VARCHAR(20), price DECIMAL(12,4));",
                "V2__proc.sql", "DELIMITER //\n"
                        + "CREATE PROCEDURE add_price(IN c VARCHAR(20), IN n DECIMAL(12,4))\n"
                        + "BEGIN\n  INSERT INTO price_history VALUES (c, n);\n  SELECT COUNT(*) FROM price_history;\nEND //\n"
                        + "DELIMITER ;\n"
                        + "CALL add_price('SKU-1001', 52.1834);");

        assertThat(schemora(shared, "pricing-service", location).migrate().getAppliedMigrations()).hasSize(2);
    }

    @Test
    void a3_flywayHistoryOnMysqlIsTakenOver() {
        String location = catalog();
        Flyway.configure().dataSource(shared).locations(location).load().migrate();

        MigrateResult result = schemora(shared, "catalog-service", location).migrate();

        assertThat(result.getAppliedMigrations()).isEmpty();
        assertThat(schemora(shared, "x", location).history()).extracting(HistoryEntry::getType)
                .containsExactly("IMPORTED", "IMPORTED");
    }

    @Test
    void historyInSeparateDatabase() throws SQLException {
        try (Connection c = shared.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE IF NOT EXISTS platform_meta");
        }
        Schemora.builder().dataSource(shared).serviceName("catalog-service").locations(catalog())
                .historySchema("platform_meta").build().migrate();

        assertThat(Schemora.builder().dataSource(shared).serviceName("x").historySchema("platform_meta").build()
                .history()).hasSize(2);
        assertThat(schemora(shared, "x", catalog()).history()).isEmpty();
    }

    @Test
    void mariaDbWorksToo() throws Exception {
        try (Connection c = mariadb(MARIADB.getDatabaseName()).getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE maria_shared");
        }
        DataSource maria = mariadb("maria_shared");

        schemora(maria, "catalog-service", catalog()).migrate();
        schemora(maria, "order-service", orders()).migrate();

        assertThat(schemora(maria, "x", catalog()).history()).hasSize(4).allMatch(HistoryEntry::isSuccess);
        try (Connection c = maria.getConnection()) {
            assertThat(c.getMetaData().getDatabaseProductName()).isEqualTo("MariaDB");
        }
    }

    private static DataSource mariadb(String database) throws SQLException {
        return new MariaDbDataSource("jdbc:mariadb://" + MARIADB.getHost() + ":" + MARIADB.getMappedPort(3306) + "/"
                + database + "?user=" + MARIADB.getUsername() + "&password=" + MARIADB.getPassword());
    }
}
