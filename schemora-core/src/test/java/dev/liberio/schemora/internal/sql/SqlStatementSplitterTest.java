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
}
