package dev.liberio.schemora.boot3;

import dev.liberio.schemora.Mode;
import dev.liberio.schemora.Schemora;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Settings under {@code schemora.*} in {@code application.yml}.
 *
 * <pre>
 * schemora:
 *   service-name: catalog-service      # required
 * </pre>
 */
@ConfigurationProperties(prefix = "schemora")
public class SchemoraProperties {

    /**
     * Required: true runs migrations on startup, false turns Schemora off. There is no default, so adding the
     * dependency never runs migrations by accident.
     */
    private Boolean enabled;

    /**
     * Permanent name of this service, e.g. "catalog-service". Required. It is part of every history row's key: renaming
     * it makes Schemora treat the service as new.
     */
    private String serviceName;

    /**
     * JDBC URL of a separate connection for migrations. Default: spring.datasource.url when schemora.user is set.
     * Setting schemora.url or schemora.user makes Schemora migrate with credentials of its own, so the
     * application can run with a database user that cannot change the schema.
     */
    private String url;

    /**
     * Database user that runs migrations, e.g. one allowed to CREATE/ALTER/DROP while the application's user may
     * only read and write data. Default: the application's user (spring.datasource.username).
     */
    private String user;

    /**
     * Password of schemora.user. Never logged. Falls back to spring.datasource.password only when schemora.user is
     * not set.
     */
    private String password;

    /** Where migration files are found. Same default as Flyway. */
    private List<String> locations = new ArrayList<>(Collections.singletonList(Schemora.DEFAULT_LOCATION));

    /** MIGRATE applies pending migrations; VALIDATE only checks and fails startup if anything is pending. */
    private Mode mode = Mode.MIGRATE;

    /** Allow a migration with a lower version than this service's highest applied one (e.g. hotfix V5.1 after V6). */
    private boolean outOfOrder;

    /** How long to wait for another pod that is migrating. */
    private Duration lockTimeout = Schemora.DEFAULT_LOCK_TIMEOUT;

    /** Turn off Spring Boot's own Flyway auto-configuration, so two tools never migrate the same database. */
    private boolean disableSpringFlyway = true;

    private final History history = new History();

    private final FlywayImport flywayImport = new FlywayImport();

    private final Baseline baseline = new Baseline();

    /** Extra databases this service migrates besides the main DataSource, by name. */
    private Map<String, Target> targets = new LinkedHashMap<>();

    /** The shared history table. Must be identical in every service using the same database. */
    public static class History {
        /** Schema (MySQL: database) of the history table. Default: the connection's current one. */
        private String schema;
        /** Name of the history table. */
        private String table = Schemora.DEFAULT_HISTORY_TABLE;

        public String getSchema() {
            return schema;
        }

        public void setSchema(String schema) {
            this.schema = schema;
        }

        public String getTable() {
            return table;
        }

        public void setTable(String table) {
            this.table = table;
        }
    }

    /** Taking over this service's history from Flyway on its first run. */
    public static class FlywayImport {
        /** Whether to import from Flyway's history table on the service's first run. */
        private boolean enabled = true;
        /** Schema (MySQL: database) of Flyway's history table. Default: the connection's current one. */
        private String schema;
        /** Name of Flyway's history table. */
        private String table = Schemora.DEFAULT_FLYWAY_TABLE;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getSchema() {
            return schema;
        }

        public void setSchema(String schema) {
            this.schema = schema;
        }

        public String getTable() {
            return table;
        }

        public void setTable(String table) {
            this.table = table;
        }
    }

    /** For an existing database that has this service's tables but no history for it. */
    public static class Baseline {
        /** On the service's first run, record "everything up to this version already exists". */
        private String version;
        /** Description stored with the baseline row. */
        private String description = "Baseline";

        public String getVersion() {
            return version;
        }

        public void setVersion(String version) {
            this.version = version;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }
    }

    /** An additional database of this service. */
    public static class Target {
        /** Bean name of the DataSource to migrate. */
        private String dataSource;
        /** Where this database's migration files are found. Required: must differ from the main locations. */
        private List<String> locations = new ArrayList<>();

        public String getDataSource() {
            return dataSource;
        }

        public void setDataSource(String dataSource) {
            this.dataSource = dataSource;
        }

        public List<String> getLocations() {
            return locations;
        }

        public void setLocations(List<String> locations) {
            this.locations = locations;
        }
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public String getServiceName() {
        return serviceName;
    }

    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public List<String> getLocations() {
        return locations;
    }

    public void setLocations(List<String> locations) {
        this.locations = locations;
    }

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public boolean isOutOfOrder() {
        return outOfOrder;
    }

    public void setOutOfOrder(boolean outOfOrder) {
        this.outOfOrder = outOfOrder;
    }

    public Duration getLockTimeout() {
        return lockTimeout;
    }

    public void setLockTimeout(Duration lockTimeout) {
        this.lockTimeout = lockTimeout;
    }

    public boolean isDisableSpringFlyway() {
        return disableSpringFlyway;
    }

    public void setDisableSpringFlyway(boolean disableSpringFlyway) {
        this.disableSpringFlyway = disableSpringFlyway;
    }

    public History getHistory() {
        return history;
    }

    public FlywayImport getFlywayImport() {
        return flywayImport;
    }

    public Baseline getBaseline() {
        return baseline;
    }

    public Map<String, Target> getTargets() {
        return targets;
    }

    public void setTargets(Map<String, Target> targets) {
        this.targets = targets;
    }
}
