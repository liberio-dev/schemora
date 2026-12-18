package dev.liberio.schemora;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Outcome of {@link Schemora#repair()} for one service. */
public final class RepairResult {

    private final String serviceName;
    private final List<String> removedFailedMigrations;
    private final List<String> realignedChecksums;

    public RepairResult(String serviceName, List<String> removedFailedMigrations, List<String> realignedChecksums) {
        this.serviceName = serviceName;
        this.removedFailedMigrations = Collections.unmodifiableList(new ArrayList<String>(removedFailedMigrations));
        this.realignedChecksums = Collections.unmodifiableList(new ArrayList<String>(realignedChecksums));
    }

    public String getServiceName() {
        return serviceName;
    }

    /** Scripts whose FAILED rows were removed, so they will be attempted again on the next migrate. */
    public List<String> getRemovedFailedMigrations() {
        return removedFailedMigrations;
    }

    /** Scripts whose stored checksum was updated to match the current file. */
    public List<String> getRealignedChecksums() {
        return realignedChecksums;
    }

    @Override
    public String toString() {
        return "RepairResult{service=" + serviceName + ", removedFailed=" + removedFailedMigrations
                + ", realignedChecksums=" + realignedChecksums + "}";
    }
}
