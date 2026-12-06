package dev.liberio.schemora.internal.sql;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a migration file into individual SQL statements at {@code ;}, without being fooled by semicolons inside:
 * <ul>
 *   <li>string literals {@code 'a;b'} (with {@code ''} escapes, and PostgreSQL {@code E'..\'..'} escapes)</li>
 *   <li>quoted identifiers {@code "a;b"}</li>
 *   <li>line comments {@code -- ;} and block comments {@code /* ; *}{@code /} (nested, as in PostgreSQL)</li>
 *   <li>PostgreSQL dollar-quoted bodies {@code $$ ... $$} and {@code $tag$ ... $tag$}, used by functions</li>
 * </ul>
 * Chunks that contain only whitespace and comments are dropped. This covers PostgreSQL and H2; MySQL's
 * {@code DELIMITER} support is added with the MySQL dialect.
 */
public final class SqlStatementSplitter {

    private SqlStatementSplitter() {
    }

    public static List<String> split(String sql) {
        List<String> statements = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        boolean hasCode = false;
        int n = sql.length();
        int i = 0;

        while (i < n) {
            char c = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : '\0';

            if (c == '-' && next == '-') {                       // line comment
                int end = sql.indexOf('\n', i);
                end = end < 0 ? n : end;
                current.append(sql, i, end);
                i = end;
            } else if (c == '/' && next == '*') {                // block comment, possibly nested
                int depth = 0;
                int j = i;
                while (j < n) {
                    if (sql.startsWith("/*", j)) {
                        depth++;
                        j += 2;
                    } else if (sql.startsWith("*/", j)) {
                        depth--;
                        j += 2;
                        if (depth == 0) {
                            break;
                        }
                    } else {
                        j++;
                    }
                }
                current.append(sql, i, j);
                i = j;
            } else if (c == '\'') {                              // string literal
                boolean backslashEscapes = isEscapeStringPrefix(current);
                int j = i + 1;
                while (j < n) {
                    char ch = sql.charAt(j);
                    if (backslashEscapes && ch == '\\') {
                        j += 2;
                    } else if (ch == '\'') {
                        if (j + 1 < n && sql.charAt(j + 1) == '\'') {
                            j += 2;
                        } else {
                            j++;
                            break;
                        }
                    } else {
                        j++;
                    }
                }
                j = Math.min(j, n);
                current.append(sql, i, j);
                i = j;
                hasCode = true;
            } else if (c == '"') {                               // quoted identifier
                int j = i + 1;
                while (j < n) {
                    if (sql.charAt(j) == '"') {
                        if (j + 1 < n && sql.charAt(j + 1) == '"') {
                            j += 2;
                            continue;
                        }
                        j++;
                        break;
                    }
                    j++;
                }
                current.append(sql, i, j);
                i = j;
                hasCode = true;
            } else if (c == '$' && dollarTagEnd(sql, i, current) > 0) {   // $tag$ ... $tag$
                int tagEnd = dollarTagEnd(sql, i, current);
                String tag = sql.substring(i, tagEnd);
                int close = sql.indexOf(tag, tagEnd);
                int end = close < 0 ? n : close + tag.length();
                current.append(sql, i, end);
                i = end;
                hasCode = true;
            } else if (c == ';') {
                if (hasCode) {
                    statements.add(current.toString().trim());
                }
                current.setLength(0);
                hasCode = false;
                i++;
            } else {
                current.append(c);
                if (!Character.isWhitespace(c)) {
                    hasCode = true;
                }
                i++;
            }
        }
        if (hasCode) {
            statements.add(current.toString().trim());
        }
        return statements;
    }

    /** True if the literal about to start is a PostgreSQL escape string: {@code E'...'} (but not {@code namE'}). */
    private static boolean isEscapeStringPrefix(StringBuilder current) {
        int len = current.length();
        if (len == 0) {
            return false;
        }
        char last = current.charAt(len - 1);
        if (last != 'E' && last != 'e') {
            return false;
        }
        return len == 1 || !isIdentifierChar(current.charAt(len - 2));
    }

    /**
     * If a dollar-quote tag starts at {@code start} ({@code $$} or {@code $name$}), returns the index just after it,
     * otherwise -1. Positional parameters ({@code $1}) and identifiers containing {@code $} are not tags.
     */
    private static int dollarTagEnd(String sql, int start, StringBuilder current) {
        if (current.length() > 0 && isIdentifierChar(current.charAt(current.length() - 1))) {
            return -1;
        }
        int j = start + 1;
        if (j < sql.length() && Character.isDigit(sql.charAt(j))) {
            return -1;
        }
        while (j < sql.length() && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) {
            j++;
        }
        return j < sql.length() && sql.charAt(j) == '$' ? j + 1 : -1;
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
