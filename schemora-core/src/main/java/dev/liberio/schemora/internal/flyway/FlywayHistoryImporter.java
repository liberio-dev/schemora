package dev.liberio.schemora.internal.flyway;

import dev.liberio.schemora.HistoryEntry;
import dev.liberio.schemora.SchemoraException;
import dev.liberio.schemora.internal.db.Dialect;
import dev.liberio.schemora.internal.db.HistoryTable;
import dev.liberio.schemora.internal.db.Tables;
import dev.liberio.schemora.internal.resolve.MigrationVersion;
import dev.liberio.schemora.internal.resolve.ResolvedMigration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Takes over a service's history from an existing {@code flyway_schema_history} (decision V8), so a service that
 * switches from Flyway never re-runs a migration (criterion A3). The Flyway table is only read, never changed.
 *
 * <p>In a shared database one Flyway table may hold rows of several services, with nothing saying whose they are.
 * A row is this service's if <b>version, script name and checksum</b> match one of its local files.
 *
 * <ul>
 *   <li><b>Dedicated table</b> (every Flyway SQL row matches this service by version and script name): everything
 *       is imported, including Flyway baselines and rows whose file was edited later (normal validation then reports
 *       the edit, exactly as Flyway would).</li>
 *   <li><b>Shared table</b> (some rows belong to other services): only exact matches are imported. A row with this
 *       service's version and script name but a different checksum is ambiguous: Schemora stops and explains,
 *       instead of guessing.</li>
 * </ul>
 */
public final class FlywayHistoryImporter {

    /** Written into the {@code host} column of imported rows: Flyway did not record which pod ran them. */
    public static final String IMPORT_HOST = "(flyway)";

    private FlywayHistoryImporter() {
    }

    /** What the import found. {@link #getRows()} is empty when nothing belongs to this service. */
    public static final class Result {
        private final List<HistoryTable.Row> rows;
        private final List<String> messages;
        private final String table;

        Result(List<HistoryTable.Row> rows, List<String> messages, String table) {
            this.rows = rows;
            this.messages = messages;
            this.table = table;
        }

        /** Rows to insert into the Schemora history, in Flyway's original order. */
        public List<HistoryTable.Row> getRows() {
            return rows;
        }

        /** Things worth logging (ignored rows, unsupported types, ...). */
        public List<String> getMessages() {
            return messages;
        }

        public String getTable() {
            return table;
        }
    }

    /** One row of {@code flyway_schema_history}. */
    private static final class FlywayRow {
        int rank;
        String version;
        String description;
        String type;
        String script;
        Integer checksum;
        String installedBy;
        Timestamp installedOn;
        Integer executionTime;
        boolean success;

        boolean isBookkeeping() {
            return "SCHEMA".equals(type) || (script != null && script.startsWith("<<") && !isBaseline());
        }

        boolean isBaseline() {
            return "BASELINE".equals(type) || "SQL_BASELINE".equals(type);
        }

        boolean isSql() {
            return "SQL".equals(type);
        }
    }

    /**
     * @return {@code null} if the Flyway table does not exist, otherwise what belongs to this service
     */
    public static Result read(Connection connection, Dialect dialect, String serviceName, String flywaySchema,
                              String flywayTable, List<ResolvedMigration> resolved) throws SQLException {
        String storedName = Tables.findName(connection, dialect, flywaySchema, flywayTable);
        if (storedName == null) {
            return null;
        }
        String displayName = (flywaySchema == null ? "" : flywaySchema + ".") + storedName;
        List<FlywayRow> flywayRows = load(connection, dialect, flywaySchema, storedName);

        Map<MigrationVersion, ResolvedMigration> localByVersion = new HashMap<MigrationVersion, ResolvedMigration>();
        Map<String, ResolvedMigration> localRepeatable = new HashMap<String, ResolvedMigration>();
        for (ResolvedMigration m : resolved) {
            if (m.isRepeatable()) {
                localRepeatable.put(m.getScript(), m);
            } else {
                localByVersion.put(m.getVersion(), m);
            }
        }

        // Classify every versioned SQL row: exact match, same name but edited, or someone else's.
        List<FlywayRow> exact = new ArrayList<FlywayRow>();
        List<FlywayRow> edited = new ArrayList<FlywayRow>();
        int othersRows = 0;
        int unsupported = 0;
        for (FlywayRow row : flywayRows) {
            if (row.isBookkeeping() || row.isBaseline() || row.version == null) {
                continue;
            }
            if (!row.isSql()) {
                unsupported++;
                continue;
            }
            ResolvedMigration local = localByVersion.get(parse(row.version));
            if (local == null || !local.getScript().equals(row.script)) {
                othersRows++;
            } else if (row.checksum != null && row.checksum == local.getChecksum()) {
                exact.add(row);
            } else {
                edited.add(row);
            }
        }
        boolean dedicated = othersRows == 0 && (exact.size() + edited.size()) > 0;

        List<String> messages = new ArrayList<String>();
        if (!dedicated && !edited.isEmpty()) {
            StringBuilder sb = new StringBuilder("Cannot safely import the Flyway history of service '")
                    .append(serviceName).append("' from ").append(displayName)
                    .append(": the table also holds other services' migrations, and these rows match this service's "
                            + "files by version and name but not by content:");
            for (FlywayRow row : edited) {
                sb.append("\n  - V").append(row.version).append(" ").append(row.script).append(" (Flyway checksum ")
                        .append(row.checksum).append(", local ").append(localByVersion.get(parse(row.version))
                                .getChecksum()).append(")");
            }
            sb.append("\nEither another service uses the same version and file name, or the file was edited after "
                    + "Flyway applied it. Restore the original file content, or turn off the Flyway import and set a "
                    + "baseline version for this service.");
            throw new SchemoraException(sb.toString());
        }

        Map<Integer, FlywayRow> chosen = new LinkedHashMap<Integer, FlywayRow>();
        Map<String, FlywayRow> latestRepeatable = new HashMap<String, FlywayRow>();
        for (FlywayRow row : flywayRows) {
            if (row.isBookkeeping()) {
                continue;
            }
            if (row.isBaseline()) {
                if (dedicated) {
                    chosen.put(row.rank, row);
                } else {
                    messages.add("ignored Flyway baseline V" + row.version + " in " + displayName
                            + ": the table is shared, so it is unclear which service it belongs to.");
                }
            } else if (row.version == null) {
                ResolvedMigration local = localRepeatable.get(row.script);
                boolean ours = local != null && row.isSql()
                        && (dedicated || (row.checksum != null && row.checksum == local.getChecksum()));
                if (ours) {
                    latestRepeatable.put(row.script, row);
                }
            } else if (exact.contains(row) || (dedicated && edited.contains(row))) {
                chosen.put(row.rank, row);
            } else if (dedicated && !row.isSql()) {
                chosen.put(row.rank, row);
                messages.add("V" + row.version + " " + row.script + " is a Flyway " + row.type
                        + " migration; Schemora keeps it as applied history but does not run Java migrations.");
            }
        }
        for (FlywayRow row : latestRepeatable.values()) {
            chosen.put(row.rank, row);
        }

        List<FlywayRow> ordered = new ArrayList<FlywayRow>(chosen.values());
        ordered.sort((a, b) -> Integer.compare(a.rank, b.rank));
        List<HistoryTable.Row> rows = new ArrayList<HistoryTable.Row>();
        for (FlywayRow row : ordered) {
            rows.add(HistoryTable.Row.of(serviceName,
                            row.version,
                            row.description == null || row.description.isEmpty() ? row.script : row.description,
                            row.isBaseline() ? HistoryEntry.TYPE_BASELINE : HistoryEntry.TYPE_IMPORTED,
                            row.script,
                            row.checksum,
                            row.success ? HistoryEntry.STATUS_SUCCESS : HistoryEntry.STATUS_FAILED)
                    .installedBy(row.installedBy)
                    .installedOn(row.installedOn == null ? null : row.installedOn.toInstant())
                    .executionMs(row.executionTime)
                    .host(IMPORT_HOST));
        }
        if (othersRows > 0) {
            messages.add(othersRows + " row(s) of " + displayName + " belong to other services and were left alone.");
        }
        if (unsupported > 0 && !dedicated) {
            messages.add(unsupported + " non-SQL row(s) of " + displayName + " (e.g. Java migrations) were not "
                    + "imported because their owner cannot be determined.");
        }
        return new Result(rows, messages, displayName);
    }

    private static List<FlywayRow> load(Connection connection, Dialect dialect, String schema, String table)
            throws SQLException {
        String[] columns = {"installed_rank", "version", "description", "type", "script", "checksum",
                "installed_by", "installed_on", "execution_time", "success"};
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.length; i++) {
            sql.append(i == 0 ? "" : ", ").append(dialect.quote(columns[i]));
        }
        sql.append(" FROM ").append(schema == null ? "" : dialect.quote(schema) + ".").append(dialect.quote(table))
                .append(" ORDER BY ").append(dialect.quote("installed_rank"));

        List<FlywayRow> rows = new ArrayList<FlywayRow>();
        try (PreparedStatement ps = connection.prepareStatement(sql.toString());
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                FlywayRow r = new FlywayRow();
                r.rank = rs.getInt(1);
                r.version = rs.getString(2);
                r.description = rs.getString(3);
                r.type = rs.getString(4);
                r.script = rs.getString(5);
                int checksum = rs.getInt(6);
                r.checksum = rs.wasNull() ? null : checksum;
                r.installedBy = rs.getString(7);
                r.installedOn = rs.getTimestamp(8);
                int time = rs.getInt(9);
                r.executionTime = rs.wasNull() ? null : time;
                r.success = rs.getBoolean(10);
                rows.add(r);
            }
        }
        return rows;
    }

    private static MigrationVersion parse(String version) {
        try {
            return MigrationVersion.parse(version);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
