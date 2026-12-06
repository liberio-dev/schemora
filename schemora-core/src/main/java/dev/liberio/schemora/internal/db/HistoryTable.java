package dev.liberio.schemora.internal.db;

import dev.liberio.schemora.HistoryEntry;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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
        DatabaseMetaData meta = connection.getMetaData();
        String[] tableNames = {table, table.toLowerCase(Locale.ROOT), table.toUpperCase(Locale.ROOT)};
        String[] schemas = schema == null
                ? new String[]{connection.getSchema()}
                : new String[]{schema, schema.toLowerCase(Locale.ROOT), schema.toUpperCase(Locale.ROOT)};
        for (String s : schemas) {
            for (String t : tableNames) {
                try (ResultSet rs = meta.getTables(null, s, t, null)) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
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

    /** Inserts a row. {@code installed_on} is filled by the database clock, not the pod's clock. */
    public void insert(String serviceName, String version, String description, String type, String script,
                       Integer checksum, String status, String installedBy, int executionMs, String host,
                       String schemoraVersion) throws SQLException {
        String sql = "INSERT INTO " + qualified + " (service_name, version, description, type, script, checksum, "
                + "status, installed_by, execution_ms, host, schemora_version) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, serviceName);
            ps.setString(2, version);
            ps.setString(3, truncate(description, 200));
            ps.setString(4, type);
            ps.setString(5, truncate(script, 1000));
            if (checksum == null) {
                ps.setNull(6, Types.INTEGER);
            } else {
                ps.setInt(6, checksum);
            }
            ps.setString(7, status);
            ps.setString(8, truncate(installedBy, 100));
            ps.setInt(9, executionMs);
            ps.setString(10, truncate(host, 255));
            ps.setString(11, truncate(schemoraVersion, 20));
            ps.executeUpdate();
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
                        (Integer) nullableInt(rs, 7),
                        rs.getString(8),
                        rs.getString(9),
                        installedOn == null ? null : installedOn.toInstant(),
                        (Integer) nullableInt(rs, 11),
                        rs.getString(12),
                        rs.getString(13)));
            }
        }
        return out;
    }

    private static Integer nullableInt(ResultSet rs, int column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
