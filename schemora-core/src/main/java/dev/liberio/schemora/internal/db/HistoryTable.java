package dev.liberio.schemora.internal.db;

import dev.liberio.schemora.HistoryEntry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Reads and writes the one shared history table (decision D2). */
public final class HistoryTable {

    private static final String COLUMNS = "id, service_name, version, description, type, script, checksum, status, "
            + "installed_by, installed_on, execution_ms, host, schemora_version";

    private final Connection connection;
    private final Dialect dialect;
    private final String schema;
    private final String table;
    private final String qualified;

    /**
     * @param schema may be {@code null} for the connection's current schema. Schema and table were validated as
     *               plain identifiers by the builder, so they are safe to put into SQL.
     */
    public HistoryTable(Connection connection, Dialect dialect, String schema, String table) {
        this.connection = connection;
        this.dialect = dialect;
        this.schema = schema;
        this.table = table;
        this.qualified = schema == null ? table : schema + "." + table;
    }

    public String getQualifiedName() {
        return qualified;
    }

    /** Creates the table if missing. Must be called while holding the migration lock. */
    public void ensureExists() throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute(dialect.createHistoryTableSql(qualified, table));
        }
    }

    public boolean exists() throws SQLException {
        return Tables.exists(connection, dialect, schema, table);
    }

    /** This service's rows only. Rows of other services are never read during a migration (problem P2). */
    public List<HistoryEntry> findByService(String serviceName) throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM " + qualified + " WHERE service_name = ? ORDER BY id";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, serviceName);
            return read(ps);
        }
    }

    /** Every service's rows: the database-wide view (problem P7, criterion A6). */
    public List<HistoryEntry> findAll() throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM " + qualified + " ORDER BY id")) {
            return read(ps);
        }
    }

    /** Inserts a row stamped with the database clock. */
    public void insert(Row row) throws SQLException {
        boolean explicitTime = row.installedOn != null;
        String sql = "INSERT INTO " + qualified + " (service_name, version, description, type, script, checksum, "
                + "status, installed_by, execution_ms, host, schemora_version" + (explicitTime ? ", installed_on" : "")
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?" + (explicitTime ? ", ?" : "") + ")";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, row.serviceName);
            ps.setString(2, row.version);
            ps.setString(3, truncate(row.description, 200));
            ps.setString(4, row.type);
            ps.setString(5, truncate(row.script, 1000));
            setInteger(ps, 6, row.checksum);
            ps.setString(7, row.status);
            ps.setString(8, truncate(row.installedBy, 100));
            setInteger(ps, 9, row.executionMs);
            ps.setString(10, truncate(row.host, 255));
            ps.setString(11, truncate(row.schemoraVersion, 20));
            if (explicitTime) {
                ps.setTimestamp(12, Timestamp.from(row.installedOn));
            }
            ps.executeUpdate();
        }
    }

    /** Deletes one row of the given service (the service filter is a safety net). */
    public int delete(String serviceName, long id) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM " + qualified + " WHERE id = ? AND service_name = ?")) {
            ps.setLong(1, id);
            ps.setString(2, serviceName);
            return ps.executeUpdate();
        }
    }

    /** Updates the stored checksum of one row of the given service. */
    public int updateChecksum(String serviceName, long id, int checksum) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE " + qualified + " SET checksum = ? WHERE id = ? AND service_name = ?")) {
            ps.setInt(1, checksum);
            ps.setLong(2, id);
            ps.setString(3, serviceName);
            return ps.executeUpdate();
        }
    }

    private static List<HistoryEntry> read(PreparedStatement ps) throws SQLException {
        List<HistoryEntry> out = new ArrayList<HistoryEntry>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Timestamp installedOn = rs.getTimestamp(10);
                out.add(new HistoryEntry(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        nullableInt(rs, 7),
                        rs.getString(8),
                        rs.getString(9),
                        installedOn == null ? null : installedOn.toInstant(),
                        nullableInt(rs, 11),
                        rs.getString(12),
                        rs.getString(13)));
            }
        }
        return out;
    }

    private static void setInteger(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static Integer nullableInt(ResultSet rs, int column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    /** A row to insert. {@code installedOn == null} means "now, by the database clock". */
    public static final class Row {
        String serviceName;
        String version;
        String description;
        String type;
        String script;
        Integer checksum;
        String status;
        String installedBy;
        Instant installedOn;
        Integer executionMs;
        String host;
        String schemoraVersion;

        public static Row of(String serviceName, String version, String description, String type, String script,
                             Integer checksum, String status) {
            Row r = new Row();
            r.serviceName = serviceName;
            r.version = version;
            r.description = description;
            r.type = type;
            r.script = script;
            r.checksum = checksum;
            r.status = status;
            return r;
        }

        public Row installedBy(String installedBy) {
            this.installedBy = installedBy;
            return this;
        }

        public Row installedOn(Instant installedOn) {
            this.installedOn = installedOn;
            return this;
        }

        public Row executionMs(Integer executionMs) {
            this.executionMs = executionMs;
            return this;
        }

        public Row host(String host) {
            this.host = host;
            return this;
        }

        public Row schemoraVersion(String schemoraVersion) {
            this.schemoraVersion = schemoraVersion;
            return this;
        }

        /** As an entry, for planning without writing (validate mode). */
        public HistoryEntry toEntry(long id, Instant now) {
            return new HistoryEntry(id, serviceName, version, description, type, script, checksum, status,
                    installedBy, installedOn == null ? now : installedOn, executionMs, host, schemoraVersion);
        }
    }
}
