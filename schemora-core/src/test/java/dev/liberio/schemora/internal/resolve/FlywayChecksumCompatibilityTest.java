package dev.liberio.schemora.internal.resolve;

import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves our checksum equals the one real Flyway writes into flyway_schema_history. This is what makes importing an
 * existing Flyway history (decision V8) possible.
 */
class FlywayChecksumCompatibilityTest {

    @Test
    void checksumsMatchRealFlyway(@TempDir Path dir) throws Exception {
        Map<String, String> files = new HashMap<String, String>();
        files.put("V1__plain.sql", "CREATE TABLE plain_t (id INT);\n");
        files.put("V2__crlf_and_unicode.sql", "CREATE TABLE crlf_t (id INT);\r\n-- naïve café ✓\r\nSELECT 1;\r\n");
        files.put("V3__with_bom.sql", "﻿CREATE TABLE bom_t (id INT);\n");
        files.put("V4__no_trailing_newline.sql", "CREATE TABLE nl_t (id INT)");
        files.put("R__repeatable.sql", "CREATE OR REPLACE VIEW v AS SELECT 1 AS x;\n\n\n");
        for (Map.Entry<String, String> f : files.entrySet()) {
            Files.write(dir.resolve(f.getKey()), f.getValue().getBytes(StandardCharsets.UTF_8));
        }

        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        Flyway.configure().dataSource(ds).locations("filesystem:" + dir).load().migrate();

        Map<String, Integer> flywayChecksums = new HashMap<String, Integer>();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             // Flyway also writes a bookkeeping row (e.g. "<< Flyway Schema Creation >>") without a checksum
             ResultSet rs = st.executeQuery("SELECT \"script\", \"checksum\" FROM \"flyway_schema_history\" "
                     + "WHERE \"checksum\" IS NOT NULL")) {
            while (rs.next()) {
                flywayChecksums.put(rs.getString(1), rs.getInt(2));
            }
        }

        assertThat(flywayChecksums).hasSize(files.size());
        for (Map.Entry<String, String> f : files.entrySet()) {
            String content = new String(Files.readAllBytes(dir.resolve(f.getKey())), StandardCharsets.UTF_8);
            assertThat(ChecksumCalculator.calculate(content))
                    .as("checksum of %s", f.getKey())
                    .isEqualTo(flywayChecksums.get(f.getKey()));
        }
    }
}
