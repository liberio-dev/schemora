package dev.liberio.schemora;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Outcome of {@link Schemora#migrate()} for one service. */
public final class MigrateResult {

    private final String serviceName;
    private final List<String> appliedMigrations;
    private final String currentVersion;

    public MigrateResult(String serviceName, List<String> appliedMigrations, String currentVersion) {
        this.serviceName = serviceName;
        this.appliedMigrations = Collections.unmodifiableList(new ArrayList<String>(appliedMigrations));
        this.currentVersion = currentVersion;
    }

    public String getServiceName() {
        return serviceName;
    }

    /** Script names applied by this call, in order. Empty if the service was already up to date. */
    public List<String> getAppliedMigrations() {
        return appliedMigrations;
    }

    /** Highest successfully applied version of this service, or {@code null} if none. */
    public String getCurrentVersion() {
        return currentVersion;
    }

    @Override
    public String toString() {
        return "MigrateResult{service=" + serviceName + ", applied=" + appliedMigrations
                + ", currentVersion=" + currentVersion + "}";
    }
}
