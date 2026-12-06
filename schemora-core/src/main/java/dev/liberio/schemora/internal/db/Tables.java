package dev.liberio.schemora.internal.db;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Table lookups that work whatever case the database stores names in. */
public final class Tables {

    private Tables() {
    }

    /** @param schema {@code null} for the connection's current schema (or database, on MySQL) */
    public static boolean exists(Connection connection, Dialect dialect, String schema, String table)
            throws SQLException {
        return findName(connection, dialect, schema, table) != null;
    }

    /** The table name exactly as stored by the database (its case may differ from {@code table}), or null. */
    public static String findName(Connection connection, Dialect dialect, String schema, String table)
            throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        Set<String> tables = variants(table);
        if (dialect.schemaIsCatalog()) {
            Set<String> catalogs = schema == null ? single(connection.getCatalog()) : variants(schema);
            for (String catalog : catalogs) {
                for (String t : tables) {
                    String name = found(meta, catalog, null, t);
                    if (name != null) {
                        return name;
                    }
                }
            }
            return null;
        }
        Set<String> schemas = schema == null ? single(connection.getSchema()) : variants(schema);
        for (String s : schemas) {
            for (String t : tables) {
                String name = found(meta, null, s, t);
                if (name != null) {
                    return name;
                }
            }
        }
        return null;
    }

    private static String found(DatabaseMetaData meta, String catalog, String schema, String table)
            throws SQLException {
        try (ResultSet rs = meta.getTables(catalog, schema, table, null)) {
            return rs.next() ? rs.getString("TABLE_NAME") : null;
        }
    }

    private static Set<String> variants(String name) {
        Set<String> out = new LinkedHashSet<String>();
        out.add(name);
        out.add(name.toLowerCase(Locale.ROOT));
        out.add(name.toUpperCase(Locale.ROOT));
        return out;
    }

    private static Set<String> single(String name) {
        Set<String> out = new LinkedHashSet<String>();
        out.add(name);
        return out;
    }
}
