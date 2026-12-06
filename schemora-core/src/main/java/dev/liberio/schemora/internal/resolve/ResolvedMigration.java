package dev.liberio.schemora.internal.resolve;

/** A migration file found in this service's locations, ready to run. */
public final class ResolvedMigration {

    private final MigrationVersion version;
    private final String description;
    private final String script;
    private final String location;
    private final int checksum;
    private final String sql;

    public ResolvedMigration(MigrationVersion version, String description, String script, String location,
                             String sql) {
        this.version = version;
        this.description = description;
        this.script = script;
        this.location = location;
        this.sql = sql;
        this.checksum = ChecksumCalculator.calculate(sql);
    }

    /** {@code null} for repeatable migrations. */
    public MigrationVersion getVersion() {
        return version;
    }

    public boolean isRepeatable() {
        return version == null;
    }

    public String getDescription() {
        return description;
    }

    /** File name, e.g. {@code V5__add_status.sql}. Stored in the history table. */
    public String getScript() {
        return script;
    }

    /** Where it was found, for error messages, e.g. {@code classpath:db/migration/sub/V5__add_status.sql}. */
    public String getLocation() {
        return location;
    }

    public int getChecksum() {
        return checksum;
    }

    public String getSql() {
        return sql;
    }

    @Override
    public String toString() {
        return script;
    }
}
