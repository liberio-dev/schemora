package dev.liberio.schemora.internal.sql;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SqlStatementSplitterTest {

    @Test
    void splitsSimpleStatements() {
        assertThat(SqlStatementSplitter.split("CREATE TABLE a (id INT);\nCREATE TABLE b (id INT);\n"))
                .containsExactly("CREATE TABLE a (id INT)", "CREATE TABLE b (id INT)");
    }

    @Test
    void lastStatementNeedsNoSemicolon() {
        assertThat(SqlStatementSplitter.split("SELECT 1; SELECT 2")).containsExactly("SELECT 1", "SELECT 2");
    }

    @Test
    void ignoresSemicolonsInStringsAndQuotedIdentifiers() {
        List<String> s = SqlStatementSplitter.split(
                "INSERT INTO t VALUES ('a;b', 'it''s; fine'); CREATE TABLE \"we;ird\" (id INT);");
        assertThat(s).containsExactly("INSERT INTO t VALUES ('a;b', 'it''s; fine')",
                "CREATE TABLE \"we;ird\" (id INT)");
    }

    @Test
    void handlesPostgresEscapeStrings() {
        assertThat(SqlStatementSplitter.split("SELECT E'a\\';b'; SELECT 2"))
                .containsExactly("SELECT E'a\\';b'", "SELECT 2");
    }

    @Test
    void ignoresSemicolonsInComments() {
        List<String> s = SqlStatementSplitter.split(
                "-- first; still comment\nSELECT 1; /* block; /* nested; */ still; */ SELECT 2;");
        assertThat(s).hasSize(2);
        assertThat(s.get(0)).endsWith("SELECT 1");
        assertThat(s.get(1)).endsWith("SELECT 2");
    }

    @Test
    void dropsCommentOnlyChunks() {
        assertThat(SqlStatementSplitter.split("SELECT 1;\n-- trailing comment\n/* and another */\n"))
                .containsExactly("SELECT 1");
    }

    @Test
    void keepsPostgresFunctionBodiesTogether() {
        String fn = "CREATE FUNCTION touch() RETURNS trigger AS $$\nBEGIN\n  NEW.updated := now();\n"
                + "  RETURN NEW;\nEND;\n$$ LANGUAGE plpgsql";
        String tagged = "DO $body$ BEGIN PERFORM 1; END $body$";
        assertThat(SqlStatementSplitter.split(fn + ";\n" + tagged + ";")).containsExactly(fn, tagged);
    }

    @Test
    void positionalParametersAndDollarIdentifiersAreNotDollarQuotes() {
        assertThat(SqlStatementSplitter.split("SELECT $1, a$b$c FROM t; SELECT 2"))
                .containsExactly("SELECT $1, a$b$c FROM t", "SELECT 2");
    }

    // ---- MySQL / MariaDB ------------------------------------------------------------------------------------

    @Test
    void mysqlBackslashEscapesBackticksAndHashComments() {
        List<String> s = SqlStatementSplitter.split(
                "# comment; here\nINSERT INTO `we;ird` VALUES ('it\\'s; ok'); SELECT 2;", SqlSyntax.MYSQL);
        assertThat(s).hasSize(2);
        assertThat(s.get(0)).endsWith("INSERT INTO `we;ird` VALUES ('it\\'s; ok')");
        assertThat(s.get(1)).isEqualTo("SELECT 2");
    }

    @Test
    void mysqlDoubleDashNeedsWhitespaceToBeAComment() {
        assertThat(SqlStatementSplitter.split("SELECT 5--1; -- real comment;\nSELECT 3", SqlSyntax.MYSQL))
                .hasSize(2).first().isEqualTo("SELECT 5--1");
    }

    @Test
    void mysqlDelimiterDirectiveKeepsProcedureBodiesTogether() {
        String sql = "CREATE TABLE t (id INT);\n"
                + "DELIMITER //\n"
                + "CREATE PROCEDURE add_t(IN v INT)\nBEGIN\n  INSERT INTO t VALUES (v);\n  SELECT v;\nEND //\n"
                + "DELIMITER ;\n"
                + "CALL add_t(1);";
        List<String> s = SqlStatementSplitter.split(sql, SqlSyntax.MYSQL);
        assertThat(s).hasSize(3);
        assertThat(s.get(0)).isEqualTo("CREATE TABLE t (id INT)");
        assertThat(s.get(1)).startsWith("CREATE PROCEDURE add_t").contains("INSERT INTO t VALUES (v);")
                .endsWith("END");
        assertThat(s.get(2)).isEqualTo("CALL add_t(1)");
    }

    @Test
    void dollarSignsAreOrdinaryInMysql() {
        assertThat(SqlStatementSplitter.split("SELECT '$$'; SELECT 2", SqlSyntax.MYSQL)).hasSize(2);
    }

    // ---- SQL Server -----------------------------------------------------------------------------------------

    @Test
    void sqlServerGoSeparatesBatchesAndSemicolonsStillSplit() {
        String sql = "CREATE TABLE a (id INT);\nCREATE TABLE b (id INT)\ngo\n  GO  \nINSERT INTO a VALUES (1)\nGO\n";
        assertThat(SqlStatementSplitter.split(sql, SqlSyntax.SQLSERVER))
                .containsExactly("CREATE TABLE a (id INT)", "CREATE TABLE b (id INT)", "INSERT INTO a VALUES (1)");
    }

    @Test
    void sqlServerGoOnlyCountsAsAWholeLine() {
        assertThat(SqlStatementSplitter.split("SELECT 1 AS go\nGOTO_label:\nSELECT 'x\nGO\n'", SqlSyntax.SQLSERVER))
                .containsExactly("SELECT 1 AS go\nGOTO_label:\nSELECT 'x\nGO\n'");
    }

    @Test
    void sqlServerRoutineBodyRunsToGo() {
        String sql = "CREATE TABLE price (code NVARCHAR(20));\n"
                + "GO\n"
                + "-- keeps NAVs\n"
                + "CREATE OR ALTER PROCEDURE dbo.add_price @c NVARCHAR(20) AS\nBEGIN\n  SET NOCOUNT ON;\n"
                + "  INSERT INTO price VALUES (@c);\nEND;\n"
                + "GO\n"
                + "EXEC dbo.add_price N'SKU-1001';";
        List<String> s = SqlStatementSplitter.split(sql, SqlSyntax.SQLSERVER);
        assertThat(s).hasSize(3);
        assertThat(s.get(0)).isEqualTo("CREATE TABLE price (code NVARCHAR(20))");
        assertThat(s.get(1)).startsWith("-- keeps NAVs\nCREATE OR ALTER PROCEDURE")
                .contains("SET NOCOUNT ON;").endsWith("END;");
        assertThat(s.get(2)).isEqualTo("EXEC dbo.add_price N'SKU-1001'");
    }

    @Test
    void sqlServerRoutineWithoutGoRunsToEndOfFile() {
        assertThat(SqlStatementSplitter.split("CREATE VIEW v AS SELECT 1 AS a; ", SqlSyntax.SQLSERVER))
                .containsExactly("CREATE VIEW v AS SELECT 1 AS a;");
    }

    @Test
    void sqlServerBracketIdentifiersAndNestedComments() {
        assertThat(SqlStatementSplitter.split(
                "/* a; /* b; */ c; */ CREATE TABLE [we;ird]]x] ([GO] INT); SELECT N'it''s; ok'", SqlSyntax.SQLSERVER))
                .hasSize(2).last().isEqualTo("SELECT N'it''s; ok'");
    }

    @Test
    void sqlServerGoWithRepeatCountIsRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> SqlStatementSplitter.split("INSERT INTO t VALUES (1)\nGO 5\n", SqlSyntax.SQLSERVER))
                .hasMessageContaining("GO 5");
    }
}
