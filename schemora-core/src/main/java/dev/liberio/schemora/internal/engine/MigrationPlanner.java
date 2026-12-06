package dev.liberio.schemora.internal.engine;

import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.SchemoraException;
import dev.liberio.schemora.internal.resolve.MigrationVersion;
import dev.liberio.schemora.internal.resolve.ResolvedMigration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compares a service's <b>local files</b> with <b>its own history rows</b> and decides what to apply
 * (design §6). Rows of other services are never passed in, so they can never cause a failure (problem P2).
 */
public final class MigrationPlanner {

    private MigrationPlanner() {
    }

    /**
     * @param ownRows this service's rows, ordered by id
     * @throws SchemoraException listing every problem found, so a developer can fix them all in one go
     */
    public static MigrationPlan plan(String serviceName, List<ResolvedMigration> resolved,
                                     List<HistoryEntry> ownRows, boolean outOfOrder) {
        List<String> errors = new ArrayList<String>();
        List<String> warnings = new ArrayList<String>();
        List<String> infos = new ArrayList<String>();

        Map<MigrationVersion, ResolvedMigration> localVersioned = new LinkedHashMap<MigrationVersion, ResolvedMigration>();
        List<ResolvedMigration> localRepeatable = new ArrayList<ResolvedMigration>();
        MigrationVersion maxLocal = null;
        for (ResolvedMigration m : resolved) {
            if (m.isRepeatable()) {
                localRepeatable.add(m);
            } else {
                localVersioned.put(m.getVersion(), m);
                maxLocal = max(maxLocal, m.getVersion());
            }
        }

        Map<MigrationVersion, HistoryEntry> appliedVersioned = new HashMap<MigrationVersion, HistoryEntry>();
        Map<String, HistoryEntry> latestRepeatable = new HashMap<String, HistoryEntry>();
        MigrationVersion maxApplied = null;
        MigrationVersion baseline = null;
        for (HistoryEntry row : ownRows) {
            if (row.isFailed()) {
                errors.add(row.getScript() + " FAILED on " + row.getInstalledOn() + " (host " + row.getHost()
                        + ") and may have left partial changes. Fix the database by hand, then delete this "
                        + "service's FAILED row (id " + row.getId() + ") from the history table and restart.");
                continue;
            }
            if (!row.isSuccess()) {
                continue; // a status written by a newer Schemora version; not ours to judge
            }
            if (row.isRepeatable()) {
                latestRepeatable.put(row.getScript(), row);
            } else if (row.isBaseline()) {
                MigrationVersion v = parseStored(row, errors);
                if (v != null) {
                    baseline = max(baseline, v);
                    maxApplied = max(maxApplied, v);
                }
            } else {
                MigrationVersion v = parseStored(row, errors);
                if (v != null) {
                    appliedVersioned.put(v, row);
                    maxApplied = max(maxApplied, v);
                }
            }
        }

        int future = 0;
        for (Map.Entry<MigrationVersion, HistoryEntry> e : appliedVersioned.entrySet()) {
            MigrationVersion version = e.getKey();
            HistoryEntry row = e.getValue();
            ResolvedMigration local = localVersioned.get(version);
            if (local == null) {
                if (maxLocal == null || version.isNewerThan(maxLocal)) {
                    future++; // rolling deploy: a newer pod of this service already applied it
                } else {
                    warnings.add("V" + version + " (" + row.getScript() + ") of service '" + serviceName
                            + "' was applied on " + row.getInstalledOn() + " but its file is no longer present.");
                }
            } else if (hasComparableChecksum(row) && row.getChecksum() != null
                    && row.getChecksum() != local.getChecksum()) {
                errors.add(local.getLocation() + " was changed after it was applied on " + row.getInstalledOn()
                        + " (checksum " + row.getChecksum() + " in history, " + local.getChecksum() + " now). "
                        + "Applied migrations must not be edited: revert the change and put it in a new migration.");
            }
        }
        if (future > 0) {
            infos.add("service '" + serviceName + "' history contains " + future + " newer migration(s) than this "
                    + "build knows (applied by a newer deployment). Continuing.");
        }

        List<ResolvedMigration> pending = new ArrayList<ResolvedMigration>();
        int belowBaseline = 0;
        for (ResolvedMigration m : localVersioned.values()) {
            if (appliedVersioned.containsKey(m.getVersion())) {
                continue;
            }
            if (baseline != null && !m.getVersion().isNewerThan(baseline)) {
                belowBaseline++; // already part of the database when the baseline was set
                continue;
            }
            if (maxApplied != null && maxApplied.isNewerThan(m.getVersion()) && !outOfOrder) {
                errors.add(m.getLocation() + " has version " + m.getVersion() + ", lower than already-applied V"
                        + maxApplied + " of service '" + serviceName + "'. Give it a higher version, or enable "
                        + "out-of-order migrations for this service.");
                continue;
            }
            pending.add(m);
        }
        if (belowBaseline > 0) {
            infos.add("service '" + serviceName + "': " + belowBaseline + " migration(s) at or below baseline V"
                    + baseline + " are treated as already applied.");
        }
        for (ResolvedMigration m : localRepeatable) {
            HistoryEntry last = latestRepeatable.get(m.getScript());
            if (last == null || last.getChecksum() == null || last.getChecksum() != m.getChecksum()) {
                pending.add(m);
            }
        }

        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("Service '").append(serviceName)
                    .append("' cannot migrate (other services are not affected):");
            for (String error : errors) {
                sb.append("\n  - ").append(error);
            }
            throw new SchemoraException(sb.toString());
        }
        return new MigrationPlan(pending, warnings, infos);
    }

    /** Highest successfully applied version after applying {@code newlyApplied}, or null. */
    public static MigrationVersion currentVersion(List<HistoryEntry> ownRows, List<ResolvedMigration> newlyApplied) {
        MigrationVersion current = null;
        for (HistoryEntry row : ownRows) {
            if (row.isSuccess() && !row.isRepeatable()) {
                try {
                    current = max(current, MigrationVersion.parse(row.getVersion()));
                } catch (IllegalArgumentException ignored) {
                    // reported by plan()
                }
            }
        }
        for (ResolvedMigration m : newlyApplied) {
            if (!m.isRepeatable()) {
                current = max(current, m.getVersion());
            }
        }
        return current;
    }

    /** Rows whose checksum describes a file that must not change: run by Schemora or imported from Flyway. */
    private static boolean hasComparableChecksum(HistoryEntry row) {
        return HistoryEntry.TYPE_SQL.equals(row.getType()) || HistoryEntry.TYPE_IMPORTED.equals(row.getType());
    }

    private static MigrationVersion parseStored(HistoryEntry row, List<String> errors) {
        try {
            return MigrationVersion.parse(row.getVersion());
        } catch (IllegalArgumentException e) {
            errors.add("history row id " + row.getId() + " has an unreadable version '" + row.getVersion() + "'");
            return null;
        }
    }

    private static MigrationVersion max(MigrationVersion a, MigrationVersion b) {
        return a == null || b.isNewerThan(a) ? b : a;
    }
}
