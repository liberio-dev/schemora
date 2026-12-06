package dev.liberio.schemora;

import dev.liberio.schemora.internal.db.DatabaseLock;
import dev.liberio.schemora.internal.db.Dialect;
import dev.liberio.schemora.internal.db.Dialects;
import dev.liberio.schemora.internal.db.HistoryTable;
import dev.liberio.schemora.internal.engine.MigrationExecutor;
import dev.liberio.schemora.internal.engine.MigrationPlan;
import dev.liberio.schemora.internal.engine.MigrationPlanner;
import dev.liberio.schemora.internal.resolve.MigrationResolver;
import dev.liberio.schemora.internal.resolve.MigrationVersion;
import dev.liberio.schemora.internal.resolve.ResolvedMigration;
import dev.liberio.schemora.internal.util.Hosts;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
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
    /** Default time to wait for another pod's migration lock. */
    public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofMinutes(10);

    private static final Logger LOG = Logger.getLogger("dev.liberio.schemora");
    private static final Pattern SERVICE_NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,99}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private final DataSource dataSource;
    private final String serviceName;
    private final List<String> locations;
    private final String historySchema;
    private final String historyTable;
    private final Mode mode;
    private final boolean outOfOrder;
    private final Duration lockTimeout;
    private final ClassLoader classLoader;

    private Schemora(Builder b) {
        this.dataSource = b.dataSource;
        this.serviceName = b.serviceName;
        this.locations = Collections.unmodifiableList(new ArrayList<String>(b.locations));
        this.historySchema = b.historySchema;
        this.historyTable = b.historyTable;
        this.mode = b.mode;
        this.outOfOrder = b.outOfOrder;
        this.lockTimeout = b.lockTimeout;
        this.classLoader = b.classLoader;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Brings this service's part of the schema up to date (or, in {@link Mode#VALIDATE}, only checks that it is).
     *
     * @throws SchemoraException if validation fails, a migration fails, or the lock cannot be obtained in time
     */
    public MigrateResult migrate() {
        List<ResolvedMigration> resolved = MigrationResolver.resolve(locations, classLoader);

        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(true);
            try {
                Dialect dialect = Dialects.detect(connection);
                HistoryTable history = new HistoryTable(connection, dialect, historySchema, historyTable);
                return mode == Mode.VALIDATE
                        ? validateOnly(history, resolved)
                        : migrateLocked(connection, dialect, history, resolved);
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        } catch (SQLException e) {
            throw new SchemoraException("Database error while migrating service '" + serviceName + "': "
                    + e.getMessage(), e);
        }
    }

    /**
     * All rows of the shared history table, for <b>every</b> service, in the order they were recorded.
     * Answers "who changed what, and when" for the whole database. Empty if Schemora has never run.
     */
    public List<HistoryEntry> history() {
        try (Connection connection = dataSource.getConnection()) {
            HistoryTable history = new HistoryTable(connection, Dialects.detect(connection), historySchema, historyTable);
            return history.exists() ? history.findAll() : Collections.<HistoryEntry>emptyList();
        } catch (SQLException e) {
            throw new SchemoraException("Could not read the history table: " + e.getMessage(), e);
        }
    }

    public String getServiceName() {
        return serviceName;
    }

    private MigrateResult migrateLocked(Connection connection, Dialect dialect, HistoryTable history,
                                        List<ResolvedMigration> resolved) throws SQLException {
        DatabaseLock lock = dialect.acquireLock(connection, lockName(), lockTimeout);
        try {
            history.ensureExists();
            List<HistoryEntry> own = history.findByService(serviceName);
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
        } finally {
            lock.release();
        }
    }

    private MigrateResult validateOnly(HistoryTable history, List<ResolvedMigration> resolved) throws SQLException {
        List<HistoryEntry> own = history.exists()
                ? history.findByService(serviceName)
                : Collections.<HistoryEntry>emptyList();
        MigrationPlan plan = MigrationPlanner.plan(serviceName, resolved, own, outOfOrder);
        for (String warning : plan.getWarnings()) {
            LOG.warning("Schemora: " + warning);
        }
        if (!plan.getPending().isEmpty()) {
            StringBuilder sb = new StringBuilder("Validation failed for service '").append(serviceName)
                    .append("': ").append(plan.getPending().size()).append(" migration(s) not applied yet (mode=VALIDATE):");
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
        return ("schemora:" + qualifiedTableName()).toLowerCase(Locale.ROOT);
    }

    private String qualifiedTableName() {
        return historySchema == null ? historyTable : historySchema + "." + historyTable;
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
        private String serviceName;
        private List<String> locations = Collections.singletonList(DEFAULT_LOCATION);
        private String historySchema;
        private String historyTable = DEFAULT_HISTORY_TABLE;
        private Mode mode = Mode.MIGRATE;
        private boolean outOfOrder;
        private Duration lockTimeout = DEFAULT_LOCK_TIMEOUT;
        private ClassLoader classLoader;

        private Builder() {
        }

        /** The database to migrate. Required. */
        public Builder dataSource(DataSource dataSource) {
            this.dataSource = dataSource;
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

        /**
         * Schema of the history table. Default: the connection's current schema. In a shared database every
         * service must use the same value.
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

        public Schemora build() {
            List<String> problems = new ArrayList<String>();
            if (dataSource == null) {
                problems.add("dataSource is required");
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
            if (historySchema != null && historySchema.trim().isEmpty()) {
                historySchema = null;
            }
            if (historySchema != null && !IDENTIFIER.matcher(historySchema).matches()) {
                problems.add("historySchema '" + historySchema + "' is not a plain SQL identifier");
            }
            if (historyTable == null || !IDENTIFIER.matcher(historyTable).matches()) {
                problems.add("historyTable '" + historyTable + "' is not a plain SQL identifier");
            }
            if (mode == null) {
                problems.add("mode must not be null");
            }
            if (lockTimeout == null || lockTimeout.isNegative()) {
                problems.add("lockTimeout must be zero or positive");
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
    }
}
