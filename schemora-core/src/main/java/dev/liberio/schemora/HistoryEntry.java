package dev.liberio.schemora;

import java.time.Instant;

/**
 * One row of the shared history table.
 *
 * <p>{@link #getType()} and {@link #getStatus()} are plain strings on purpose: services in one database may run
 * different Schemora versions, and an older version must be able to read rows written by a newer one.
 */
public final class HistoryEntry {

    /** Values of {@link #getType()} written by this version: a SQL migration run by Schemora. */
    public static final String TYPE_SQL = "SQL";
    /** A SQL migration originally applied by Flyway and taken over from {@code flyway_schema_history}. */
    public static final String TYPE_IMPORTED = "IMPORTED";
    /** "Everything up to this version already exists" (configured baseline or imported Flyway baseline). */
    public static final String TYPE_BASELINE = "BASELINE";
    /** Values of {@link #getStatus()} written by this version. */
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";

    private final long id;
    private final String serviceName;
    private final String version;
    private final String description;
    private final String type;
    private final String script;
    private final Integer checksum;
    private final String status;
    private final String installedBy;
    private final Instant installedOn;
    private final Integer executionMs;
    private final String host;
    private final String schemoraVersion;

    public HistoryEntry(long id, String serviceName, String version, String description, String type, String script,
                        Integer checksum, String status, String installedBy, Instant installedOn,
                        Integer executionMs, String host, String schemoraVersion) {
        this.id = id;
        this.serviceName = serviceName;
        this.version = version;
        this.description = description;
        this.type = type;
        this.script = script;
        this.checksum = checksum;
        this.status = status;
        this.installedBy = installedBy;
        this.installedOn = installedOn;
        this.executionMs = executionMs;
        this.host = host;
        this.schemoraVersion = schemoraVersion;
    }

    /** Increases with every row: the database-wide order in which things happened. */
    public long getId() {
        return id;
    }

    public String getServiceName() {
        return serviceName;
    }

    /** Local version of the service, or {@code null} for a repeatable migration. */
    public String getVersion() {
        return version;
    }

    public String getDescription() {
        return description;
    }

    public String getType() {
        return type;
    }

    public String getScript() {
        return script;
    }

    public Integer getChecksum() {
        return checksum;
    }

    public String getStatus() {
        return status;
    }

    public boolean isSuccess() {
        return STATUS_SUCCESS.equals(status);
    }

    public boolean isFailed() {
        return STATUS_FAILED.equals(status);
    }

    public boolean isRepeatable() {
        return version == null;
    }

    public boolean isBaseline() {
        return TYPE_BASELINE.equals(type);
    }

    public String getInstalledBy() {
        return installedBy;
    }

    /** When it was recorded, according to the database clock. */
    public Instant getInstalledOn() {
        return installedOn;
    }

    public Integer getExecutionMs() {
        return executionMs;
    }

    /** Host (pod) that ran the migration. */
    public String getHost() {
        return host;
    }

    public String getSchemoraVersion() {
        return schemoraVersion;
    }

    @Override
    public String toString() {
        return "HistoryEntry{" + serviceName + " " + (version == null ? "R" : "V" + version) + " " + script
                + " " + status + " at " + installedOn + " on " + host + "}";
    }
}
