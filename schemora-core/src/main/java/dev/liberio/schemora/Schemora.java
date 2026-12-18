package dev.liberio.schemora;

import dev.liberio.schemora.internal.db.DatabaseLock;
import dev.liberio.schemora.internal.db.Dialect;
import dev.liberio.schemora.internal.db.Dialects;
import dev.liberio.schemora.internal.db.DriverManagerDataSource;
import dev.liberio.schemora.internal.db.HistoryTable;
import dev.liberio.schemora.internal.engine.MigrationExecutor;
import dev.liberio.schemora.internal.engine.MigrationPlan;
import dev.liberio.schemora.internal.engine.MigrationPlanner;
import dev.liberio.schemora.internal.flyway.FlywayHistoryImporter;
import dev.liberio.schemora.internal.resolve.MigrationVersion;
import dev.liberio.schemora.internal.resolve.MigrationResolver;
import dev.liberio.schemora.internal.resolve.ResolvedMigration;
import dev.liberio.schemora.internal.util.Hosts;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Entry point of Schemora: service-aware schema migrations for one or many services sharing a database.
 *
 * <pre>{@code
 * Schemora schemora = Schemora.builder()
 *         .dataSource(dataSource)
 *         .serviceName("orders")
 *         .build();
 * schemora.migrate();
 * }</pre>
 *
 * <p>Every migration is identified by (service name, version). A service only reads and validates its own rows
 * of the shared history table, so services never have to coordinate version numbers and are never blocked by
 * each other's migrations. The same configuration works for a database shared by many services and for a
 * database owned by a single service.
 *
 * <p>Instances are immutable and thread-safe. A service with several databases creates one instance per
 * {@link DataSource}.
 */
public final class Schemora {

    /** Default migration location, identical to Flyway's so existing projects need no file moves. */
    public static final String DEFAULT_LOCATION = "classpath:db/migration";
    /** Default name of the shared history table. */
    public static final String DEFAULT_HISTORY_TABLE = "schemora_history";
    /** Default name of Flyway's history table, imported on a service's first run. */
    public static final String DEFAULT_FLYWAY_TABLE = "flyway_schema_history";
    /** Default time to wait for another pod's migration lock. */
    public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofMinutes(10);

    private static final Logger LOG = Logger.getLogger("dev.liberio.schemora");
    private static final Pattern SERVICE_NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,99}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private final DataSource dataSource;
    /** Database user of the separate migration connection, or null when migrating through the given DataSource. */
    private final String migrationUser;
    private final String serviceName;
    private final List<String> locations;
    private final String historySchema;
    private final String historyTable;
    private final Mode mode;
    private final boolean outOfOrder;
    private final Duration lockTimeout;
    private final ClassLoader classLoader;
    private final boolean flywayImport;
    private final String flywaySchema;
    private final String flywayTable;
    private final MigrationVersion baselineVersion;
    private final String baselineDescription;

    private Schemora(Builder b) {
        this.dataSource = b.dataSource;
        this.migrationUser = b.migrationUser;
        this.serviceName = b.serviceName;
        this.locations = Collections.unmodifiableList(new ArrayList<String>(b.locations));
        this.historySchema = b.historySchema;
        this.historyTable = b.historyTable;
        this.mode = b.mode;
        this.outOfOrder = b.outOfOrder;
        this.lockTimeout = b.lockTimeout;
        this.classLoader = b.classLoader;
        this.flywayImport = b.flywayImport;
        this.flywaySchema = b.flywaySchema;
        this.flywayTable = b.flywayTable;
        this.baselineVersion = b.parsedBaseline;
        this.baselineDescription = b.baselineDescription;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Brings this service's part of the schema up to date (or, in {@link Mode#VALIDATE}, only checks that it is).
     *
     * <p>On a service's very first run, its history is taken over from an existing Flyway history table (if any),
     * or a configured baseline is recorded, so nothing that already exists is run again.
     *
     * @throws SchemoraException if validation fails, a migration fails, or the lock cannot be obtained in time
     */
    public MigrateResult migrate() {
        final List<ResolvedMigration> resolved = MigrationResolver.resolve(locations, classLoader);
        if (migrationUser != null) {
            LOG.info("Schemora: service '" + serviceName + "' migrates as database user '" + migrationUser
                    + "' (separate migration credentials; the application keeps its own connection).");
        }
        return withConnection(new Work<MigrateResult>() {
            @Override
            public MigrateResult run(Connection connection, Dialect dialect, HistoryTable history) throws SQLException {
                if (mode == Mode.VALIDATE) {
                    return validateOnly(connection, dialect, history, resolved);
                }
                DatabaseLock lock = dialect.acquireLock(connection, lockName(), lockTimeout);
                try {
                    return migrateLocked(connection, dialect, history, resolved);
                } finally {
                    lock.release();
                }
            }
        });
    }

    /**
     * Fixes this service's history after a problem, touching <b>only this service's rows</b>:
     * <ul>
     *   <li>removes FAILED rows, so the migration is attempted again on the next {@link #migrate()}; first make sure
     *       the database is in the state the migration expects (on MySQL a failure can leave partial changes)</li>
     *   <li>updates stored checksums to match the current files, for deliberate edits of already-applied files
     *       (comments, formatting) that do not change the schema</li>
     * </ul>
     */
    public RepairResult repair() {
        final List<ResolvedMigration> resolved = MigrationResolver.resolve(locations, classLoader);
        return withConnection(new Work<RepairResult>() {
            @Override
            public RepairResult run(Connection connection, Dialect dialect, HistoryTable history) throws SQLException {
                List<String> removed = new ArrayList<String>();
                List<String> realigned = new ArrayList<String>();
                if (!history.exists()) {
                    return new RepairResult(serviceName, removed, realigned);
                }
                DatabaseLock lock = dialect.acquireLock(connection, lockName(), lockTimeout);
                try {
                    Map<MigrationVersion, ResolvedMigration> local = new HashMap<MigrationVersion, ResolvedMigration>();
                    for (ResolvedMigration m : resolved) {
                        if (!m.isRepeatable()) {
                            local.put(m.getVersion(), m);
                        }
                    }
                    for (HistoryEntry row : history.findByService(serviceName)) {
                        if (row.isFailed()) {
                            history.delete(serviceName, row.getId());
                            removed.add(row.getScript());
                            LOG.info("Schemora: repair removed FAILED row of " + row.getScript()
                                    + " (service '" + serviceName + "').");
                        } else if (row.isSuccess() && row.getVersion() != null && !row.isBaseline()
                                && row.getChecksum() != null) {
                            ResolvedMigration m = local.get(MigrationVersion.parse(row.getVersion()));
                            if (m != null && m.getChecksum() != row.getChecksum()) {
                                history.updateChecksum(serviceName, row.getId(), m.getChecksum());
                                realigned.add(row.getScript());
                                LOG.info("Schemora: repair realigned the checksum of " + row.getScript()
                                        + " (service '" + serviceName + "').");
                            }
                        }
                    }
                    return new RepairResult(serviceName, removed, realigned);
                } finally {
                    lock.release();
                }
            }
        });
    }

    /**
     * All rows of the shared history table, for <b>every</b> service, in the order they were recorded.
     * Answers "who changed what, and when" for the whole database. Empty if Schemora has never run.
     */
    public List<HistoryEntry> history() {
        return withConnection(new Work<List<HistoryEntry>>() {
            @Override
            public List<HistoryEntry> run(Connection connection, Dialect dialect, HistoryTable history)
                    throws SQLException {
                return history.exists() ? history.findAll() : Collections.<HistoryEntry>emptyList();
            }
        });
    }

    public String getServiceName() {
        return serviceName;
    }

    // ------------------------------------------------------------------------------------------------------------

    private MigrateResult migrateLocked(Connection connection, Dialect dialect, HistoryTable history,
                                        List<ResolvedMigration> resolved) throws SQLException {
        history.ensureExists();
        List<HistoryEntry> own = history.findByService(serviceName);
        if (own.isEmpty()) {
            List<HistoryTable.Row> start = firstRunRows(connection, dialect, resolved);
            if (!start.isEmpty()) {
                insertAll(connection, history, start);
                own = history.findByService(serviceName);
            }
        }
        MigrationPlan plan = MigrationPlanner.plan(serviceName, resolved, own, outOfOrder);
        logPlan(plan, dialect);

        MigrationExecutor executor = new MigrationExecutor(connection, dialect, history, serviceName,
                Hosts.name(), SchemoraVersion.get());
        List<String> applied = new ArrayList<String>();
        for (ResolvedMigration migration : plan.getPending()) {
            executor.apply(migration);
            applied.add(migration.getScript());
        }
        MigrationVersion current = MigrationPlanner.currentVersion(own, plan.getPending());
        if (applied.isEmpty()) {
            LOG.info("Schemora: service '" + serviceName + "' is up to date"
                    + (current == null ? "" : " at version " + current) + ".");
        } else {
            LOG.info("Schemora: service '" + serviceName + "' applied " + applied.size()
                    + " migration(s), now at version " + current + ".");
        }
        return new MigrateResult(serviceName, applied, current == null ? null : current.toString());
    }

    /**
     * Rows to record before a service's first migration: its part of an existing Flyway history, or else the
     * configured baseline. Empty if neither applies.
     */
    private List<HistoryTable.Row> firstRunRows(Connection connection, Dialect dialect,
                                                List<ResolvedMigration> resolved) throws SQLException {
        if (flywayImport) {
            FlywayHistoryImporter.Result imported = FlywayHistoryImporter.read(connection, dialect, serviceName,
                    flywaySchema, flywayTable, resolved);
            if (imported != null) {
                for (String message : imported.getMessages()) {
                    LOG.info("Schemora: " + message);
                }
                if (!imported.getRows().isEmpty()) {
                    LOG.info("Schemora: taking over " + imported.getRows().size() + " migration(s) of service '"
                            + serviceName + "' from Flyway table " + imported.getTable()
                            + " (the Flyway table is not modified).");
                    return imported.getRows();
                }
                LOG.info("Schemora: Flyway table " + imported.getTable() + " has no rows of service '"
                        + serviceName + "'.");
            }
        }
        if (baselineVersion != null) {
            LOG.warning("Schemora: recording baseline V" + baselineVersion + " for service '" + serviceName
                    + "': its migrations up to V" + baselineVersion + " will NOT be run, because the database is "
                    + "declared to contain them already.");
            return Collections.singletonList(HistoryTable.Row.of(serviceName, baselineVersion.toString(),
                    baselineDescription, HistoryEntry.TYPE_BASELINE, "<< Schemora Baseline >>", null,
                    HistoryEntry.STATUS_SUCCESS).host(Hosts.name()).schemoraVersion(SchemoraVersion.get())
                    .installedBy(connection.getMetaData().getUserName()));
        }
        return Collections.emptyList();
    }

    /** Inserts rows in one transaction: a first-run import is recorded completely or not at all. */
    private static void insertAll(Connection connection, HistoryTable history, List<HistoryTable.Row> rows)
            throws SQLException {
        connection.setAutoCommit(false);
        try {
            for (HistoryTable.Row row : rows) {
                history.insert(row);
            }
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private MigrateResult validateOnly(Connection connection, Dialect dialect, HistoryTable history,
                                       List<ResolvedMigration> resolved) throws SQLException {
        List<HistoryEntry> own = history.exists()
                ? history.findByService(serviceName)
                : Collections.<HistoryEntry>emptyList();
        if (own.isEmpty()) {
            own = asEntries(firstRunRows(connection, dialect, resolved)); // what migrate() would record first
        }
        MigrationPlan plan = MigrationPlanner.plan(serviceName, resolved, own, outOfOrder);
        for (String warning : plan.getWarnings()) {
            LOG.warning("Schemora: " + warning);
        }
        if (!plan.getPending().isEmpty()) {
            StringBuilder sb = new StringBuilder("Validation failed for service '").append(serviceName)
                    .append("': ").append(plan.getPending().size())
                    .append(" migration(s) not applied yet (mode=VALIDATE):");
            for (ResolvedMigration m : plan.getPending()) {
                sb.append("\n  - ").append(m.getScript());
            }
            throw new SchemoraException(sb.toString());
        }
        MigrationVersion current = MigrationPlanner.currentVersion(own, Collections.<ResolvedMigration>emptyList());
        LOG.info("Schemora: service '" + serviceName + "' validated, nothing pending.");
        return new MigrateResult(serviceName, Collections.<String>emptyList(),
                current == null ? null : current.toString());
    }

    private static List<HistoryEntry> asEntries(List<HistoryTable.Row> rows) {
        List<HistoryEntry> out = new ArrayList<HistoryEntry>();
        long id = 0;
        for (HistoryTable.Row r : rows) {
            out.add(r.toEntry(++id, Instant.now()));
        }
        return out;
    }

    private void logPlan(MigrationPlan plan, Dialect dialect) {
        for (String warning : plan.getWarnings()) {
            LOG.warning("Schemora: " + warning);
        }
        for (String info : plan.getInfos()) {
            LOG.info("Schemora: " + info);
        }
        if (!plan.getPending().isEmpty()) {
            LOG.info("Schemora: service '" + serviceName + "' has " + plan.getPending().size()
                    + " pending migration(s) on " + dialect.name() + ".");
        }
    }

    /** One lock per history table, i.e. per database in a normal setup (decision V7). */
    private String lockName() {
        return ("schemora:" + (historySchema == null ? historyTable : historySchema + "." + historyTable))
                .toLowerCase(Locale.ROOT);
    }

    private interface Work<T> {
        T run(Connection connection, Dialect dialect, HistoryTable history) throws SQLException;
    }

    /** Opens one connection in auto-commit mode, runs the work, and always restores and closes the connection. */
    private <T> T withConnection(Work<T> work) {
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try {
                Dialect dialect = Dialects.detect(connection);
                return work.run(connection, dialect, new HistoryTable(connection, dialect, historySchema, historyTable));
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        } catch (SQLException e) {
            throw new SchemoraException("Database error for service '" + serviceName + "': " + e.getMessage(), e);
        }
    }

    private static void restoreAutoCommit(Connection connection, boolean autoCommit) {
        try {
            if (!connection.isClosed() && connection.getAutoCommit() != autoCommit) {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException ignored) {
            // the connection is being closed anyway
        }
    }

    /** Builds a {@link Schemora}. Only {@code dataSource} and {@code serviceName} are required. */
    public static final class Builder {
        private DataSource dataSource;
        private String migrationUser;
        private String serviceName;
        private List<String> locations = Collections.singletonList(DEFAULT_LOCATION);
        private String historySchema;
        private String historyTable = DEFAULT_HISTORY_TABLE;
        private Mode mode = Mode.MIGRATE;
        private boolean outOfOrder;
        private Duration lockTimeout = DEFAULT_LOCK_TIMEOUT;
        private ClassLoader classLoader;
        private boolean flywayImport = true;
        private String flywaySchema;
        private String flywayTable = DEFAULT_FLYWAY_TABLE;
        private String baselineVersion;
        private String baselineDescription = "Baseline";
        private MigrationVersion parsedBaseline;

        private Builder() {
        }

        /** The database to migrate. Required, unless {@link #dataSource(String, String, String)} is used. */
        public Builder dataSource(DataSource dataSource) {
            this.dataSource = dataSource;
            this.migrationUser = null;
            return this;
        }

        /**
         * Migrate through a connection of its own, with credentials that differ from the application's. Use a
         * database user that may change the schema here, and give the application a user that may only read and
         * write data: then a compromised application cannot alter or drop tables. A new connection is opened per
         * run and closed afterwards; there is no pool. The JDBC driver must be on the class path.
         *
         * @param url      JDBC URL of the database, e.g. {@code jdbc:postgresql://db:5432/app}. Required.
         * @param user     database user that runs the migrations; null to let the driver decide
         * @param password its password; null for none
         */
        public Builder dataSource(String url, String user, String password) {
            String jdbcUrl = blankToNull(url);
            this.migrationUser = blankToNull(user);
            this.dataSource = jdbcUrl == null ? null : new DriverManagerDataSource(jdbcUrl, migrationUser, password);
            return this;
        }

        /**
         * The permanent name of this service, e.g. {@code orders}. Required. It is part of every history row's
         * key, so treat it like a primary key: renaming it makes Schemora treat the service as new.
         * Lowercased; allowed characters: {@code a-z 0-9 _ -}.
         */
        public Builder serviceName(String serviceName) {
            this.serviceName = serviceName;
            return this;
        }

        /**
         * Where migration files are found: {@code classpath:db/migration} (default) or
         * {@code filesystem:/path/to/dir}. Sub-folders are scanned too.
         */
        public Builder locations(String... locations) {
            this.locations = locations == null ? Collections.<String>emptyList() : Arrays.asList(locations);
            return this;
        }

        /** Same as {@link #locations(String...)}. */
        public Builder locations(List<String> locations) {
            this.locations = locations == null ? Collections.<String>emptyList() : new ArrayList<String>(locations);
            return this;
        }

        /**
         * Schema of the history table (on MySQL: the database). Default: the connection's current one. In a shared
         * database every service must use the same value.
         */
        public Builder historySchema(String historySchema) {
            this.historySchema = historySchema;
            return this;
        }

        /** Name of the history table. Default {@value #DEFAULT_HISTORY_TABLE}. Must be identical in every service. */
        public Builder historyTable(String historyTable) {
            this.historyTable = historyTable;
            return this;
        }

        /** {@link Mode#MIGRATE} (default) applies pending migrations; {@link Mode#VALIDATE} only checks. */
        public Builder mode(Mode mode) {
            this.mode = mode;
            return this;
        }

        /**
         * Allow applying a migration whose version is lower than this service's highest applied version
         * (e.g. a hotfix V5.1 after V6). Off by default.
         */
        public Builder outOfOrder(boolean outOfOrder) {
            this.outOfOrder = outOfOrder;
            return this;
        }

        /** How long to wait for another pod that is currently migrating. Default 10 minutes. */
        public Builder lockTimeout(Duration lockTimeout) {
            this.lockTimeout = lockTimeout;
            return this;
        }

        /** Class loader used to find {@code classpath:} locations. Default: the thread's context class loader. */
        public Builder classLoader(ClassLoader classLoader) {
            this.classLoader = classLoader;
            return this;
        }

        /**
         * On a service's first run, take over its rows from Flyway's history table so nothing runs twice.
         * Default: on. The Flyway table is only read.
         */
        public Builder flywayImport(boolean flywayImport) {
            this.flywayImport = flywayImport;
            return this;
        }

        /** Flyway history table to import from. Default {@value #DEFAULT_FLYWAY_TABLE}. */
        public Builder flywayTable(String flywayTable) {
            this.flywayTable = flywayTable;
            return this;
        }

        /** Schema (MySQL: database) of the Flyway history table. Default: the connection's current one. */
        public Builder flywaySchema(String flywaySchema) {
            this.flywaySchema = flywaySchema;
            return this;
        }

        /**
         * For a database that already contains this service's tables but has no history for it: on the service's
         * first run, record "everything up to this version already exists" instead of running those migrations.
         * Ignored once the service has any history. Use only for existing databases: on an empty database it
         * would skip creating tables.
         */
        public Builder baselineVersion(String baselineVersion) {
            this.baselineVersion = baselineVersion;
            return this;
        }

        /** Description stored with the baseline row. Default "Baseline". */
        public Builder baselineDescription(String baselineDescription) {
            this.baselineDescription = baselineDescription;
            return this;
        }

        public Schemora build() {
            List<String> problems = new ArrayList<String>();
            if (dataSource == null) {
                problems.add("dataSource is required (or a JDBC url, user and password for a separate migration "
                        + "connection)");
            }
            if (serviceName == null || serviceName.trim().isEmpty()) {
                problems.add("serviceName is required (for example the value of spring.application.name)");
            } else {
                serviceName = serviceName.trim().toLowerCase(Locale.ROOT);
                if (!SERVICE_NAME.matcher(serviceName).matches()) {
                    problems.add("serviceName '" + serviceName + "' is invalid: use 1-100 characters a-z, 0-9, '_' "
                            + "or '-', starting with a letter or digit");
                }
            }
            if (locations.isEmpty()) {
                problems.add("at least one location is required");
            }
            historySchema = blankToNull(historySchema);
            flywaySchema = blankToNull(flywaySchema);
            checkIdentifier("historySchema", historySchema, true, problems);
            checkIdentifier("historyTable", historyTable, false, problems);
            checkIdentifier("flywaySchema", flywaySchema, true, problems);
            checkIdentifier("flywayTable", flywayTable, false, problems);
            if (mode == null) {
                problems.add("mode must not be null");
            }
            if (lockTimeout == null || lockTimeout.isNegative()) {
                problems.add("lockTimeout must be zero or positive");
            }
            baselineVersion = blankToNull(baselineVersion);
            if (baselineVersion != null) {
                try {
                    parsedBaseline = MigrationVersion.parse(baselineVersion);
                } catch (IllegalArgumentException e) {
                    problems.add("baselineVersion: " + e.getMessage());
                }
            }
            if (baselineDescription == null || baselineDescription.trim().isEmpty()) {
                baselineDescription = "Baseline";
            }
            if (!problems.isEmpty()) {
                StringBuilder sb = new StringBuilder("Invalid Schemora configuration:");
                for (String p : problems) {
                    sb.append("\n  - ").append(p);
                }
                throw new SchemoraException(sb.toString());
            }
            if (classLoader == null) {
                ClassLoader context = Thread.currentThread().getContextClassLoader();
                classLoader = context != null ? context : Schemora.class.getClassLoader();
            }
            return new Schemora(this);
        }

        private static String blankToNull(String s) {
            return s == null || s.trim().isEmpty() ? null : s.trim();
        }

        private static void checkIdentifier(String what, String value, boolean nullable, List<String> problems) {
            if (value == null) {
                if (!nullable) {
                    problems.add(what + " is required");
                }
            } else if (!IDENTIFIER.matcher(value).matches()) {
                problems.add(what + " '" + value + "' is not a plain SQL identifier");
            }
        }
    }
}
