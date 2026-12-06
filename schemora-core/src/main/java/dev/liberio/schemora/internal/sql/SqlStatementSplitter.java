package dev.liberio.schemora.internal.sql;

import dev.liberio.schemora.SchemoraException;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits a migration file into individual SQL statements at the delimiter ({@code ;} by default), without being
 * fooled by delimiters inside:
 * <ul>
 *   <li>string literals {@code 'a;b'} (with {@code ''} escapes; backslash escapes in PostgreSQL {@code E'..'}
 *       strings and in every MySQL string)</li>
 *   <li>quoted identifiers {@code "a;b"} and, in MySQL, {@code `a;b`}</li>
 *   <li>line comments {@code --} (and MySQL {@code #}) and block comments (nested in PostgreSQL)</li>
 *   <li>PostgreSQL dollar-quoted bodies {@code $$ ... $$} and {@code $tag$ ... $tag$}, used by functions</li>
 * </ul>
 * In MySQL syntax, a line {@code DELIMITER //} changes the delimiter (as in the mysql client), so stored
 * procedures with semicolons in their body can be written the usual way. In SQL Server syntax, a line {@code GO}
 * ends a batch (as in SSMS), {@code [..]} quotes identifiers, and a {@code CREATE PROCEDURE/FUNCTION/TRIGGER/VIEW}
 * runs to the end of its batch. Chunks that contain only whitespace and comments are dropped.
 */
public final class SqlStatementSplitter {

    private static final String DELIMITER_KEYWORD = "DELIMITER";
    /** A T-SQL batch separator line: {@code GO}, optionally with a repeat count. */
    private static final Pattern GO_LINE = Pattern.compile("(?i)GO(?:[ \\t]+(\\d+))?[ \\t]*\\r?(?:\\n|$)");
    /** T-SQL statements whose body extends to the end of the batch. */
    private static final Pattern ROUTINE = Pattern.compile(
            "(?i)(?:CREATE\\s+(?:OR\\s+ALTER\\s+)?|ALTER\\s+)(?:PROC|PROCEDURE|FUNCTION|TRIGGER|VIEW)\\b");

    private SqlStatementSplitter() {
    }

    /** Splits with PostgreSQL rules. */
    public static List<String> split(String sql) {
        return split(sql, SqlSyntax.POSTGRES);
    }

    public static List<String> split(String sql, SqlSyntax syntax) {
        List<String> statements = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        boolean hasCode = false;
        boolean inRoutine = false;
        String delimiter = ";";
        int n = sql.length();
        int i = 0;

        while (i < n) {
            char c = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : '\0';

            Matcher go = syntax.goBatchSeparator && (c == 'G' || c == 'g') && atLineStart(sql, i)
                    ? GO_LINE.matcher(sql).region(i, n) : null;
            if (go != null && go.lookingAt()) {
                if (go.group(1) != null && !"1".equals(go.group(1))) {
                    throw new SchemoraException("'GO " + go.group(1) + "' (repeat a batch) is not supported in "
                            + "migrations; write the statements out instead.");
                }
                if (hasCode) {
                    statements.add(current.toString().trim());
                }
                current.setLength(0);
                hasCode = false;
                inRoutine = false;
                i = go.end();
            } else if (syntax.delimiterDirective && !hasCode && atLineStart(sql, i)
                    && sql.regionMatches(true, i, DELIMITER_KEYWORD, 0, DELIMITER_KEYWORD.length())
                    && i + DELIMITER_KEYWORD.length() < n
                    && Character.isWhitespace(sql.charAt(i + DELIMITER_KEYWORD.length()))) {
                int end = sql.indexOf('\n', i);
                end = end < 0 ? n : end;
                String value = sql.substring(i + DELIMITER_KEYWORD.length(), end).trim();
                if (!value.isEmpty()) {
                    delimiter = value;
                }
                current.setLength(0); // drop comments collected before the directive
                i = end;
            } else if (isLineComment(sql, i, c, next, syntax)) {
                int end = sql.indexOf('\n', i);
                end = end < 0 ? n : end;
                current.append(sql, i, end);
                i = end;
            } else if (c == '/' && next == '*') {
                int end = blockCommentEnd(sql, i, syntax.nestedBlockComments);
                current.append(sql, i, end);
                i = end;
            } else if (c == '\'') {
                boolean backslash = syntax.backslashEscapesInAllStrings
                        || (syntax.escapeStringPrefix && isEscapeStringPrefix(current));
                int end = quotedEnd(sql, i, '\'', backslash);
                current.append(sql, i, end);
                i = end;
                hasCode = true;
            } else if (c == '"') {
                int end = quotedEnd(sql, i, '"', syntax.backslashEscapesInAllStrings);
                current.append(sql, i, end);
                i = end;
                hasCode = true;
            } else if (c == '[' && syntax.bracketIdentifiers) {
                int end = quotedEnd(sql, i, ']', false);
                current.append(sql, i, end);
                i = end;
                hasCode = true;
            } else if (c == '`' && syntax.backtickIdentifiers) {
                int end = quotedEnd(sql, i, '`', false);
                current.append(sql, i, end);
                i = end;
                hasCode = true;
            } else if (c == '$' && syntax.dollarQuotes && dollarTagEnd(sql, i, current) > 0) {
                int tagEnd = dollarTagEnd(sql, i, current);
                String tag = sql.substring(i, tagEnd);
                int close = sql.indexOf(tag, tagEnd);
                int end = close < 0 ? n : close + tag.length();
                current.append(sql, i, end);
                i = end;
                hasCode = true;
            } else if (!inRoutine && sql.startsWith(delimiter, i)) {
                if (hasCode) {
                    statements.add(current.toString().trim());
                }
                current.setLength(0);
                hasCode = false;
                i += delimiter.length();
            } else {
                if (!hasCode && !Character.isWhitespace(c) && syntax.routineTakesWholeBatch
                        && ROUTINE.matcher(sql).region(i, n).lookingAt()) {
                    inRoutine = true;
                }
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

    private static boolean isLineComment(String sql, int i, char c, char next, SqlSyntax syntax) {
        if (c == '#' && syntax.hashComments) {
            return true;
        }
        if (c != '-' || next != '-') {
            return false;
        }
        if (!syntax.hashComments) { // PostgreSQL/H2: "--" always starts a comment
            return true;
        }
        // MySQL: "--" must be followed by whitespace or end of input
        return i + 2 >= sql.length() || Character.isWhitespace(sql.charAt(i + 2));
    }

    private static int blockCommentEnd(String sql, int start, boolean nested) {
        int n = sql.length();
        int depth = 0;
        int j = start;
        while (j < n) {
            if (sql.startsWith("/*", j) && (nested || depth == 0)) {
                depth++;
                j += 2;
            } else if (sql.startsWith("*/", j)) {
                depth--;
                j += 2;
                if (depth == 0) {
                    return j;
                }
            } else {
                j++;
            }
        }
        return n;
    }

    /** Index just after the closing quote (doubled quotes are escapes; optionally backslash escapes too). */
    private static int quotedEnd(String sql, int start, char quote, boolean backslashEscapes) {
        int n = sql.length();
        int j = start + 1;
        while (j < n) {
            char ch = sql.charAt(j);
            if (backslashEscapes && ch == '\\') {
                j += 2;
            } else if (ch == quote) {
                if (j + 1 < n && sql.charAt(j + 1) == quote) {
                    j += 2;
                } else {
                    return j + 1;
                }
            } else {
                j++;
            }
        }
        return n;
    }

    private static boolean atLineStart(String sql, int i) {
        for (int j = i - 1; j >= 0; j--) {
            char ch = sql.charAt(j);
            if (ch == '\n') {
                return true;
            }
            if (!Character.isWhitespace(ch)) {
                return false;
            }
        }
        return true;
    }

    /** True if the literal about to start is a PostgreSQL escape string: {@code E'...'} (but not {@code namE'}). */
    private static boolean isEscapeStringPrefix(StringBuilder current) {
        int len = current.length();
        if (len == 0) {
            return false;
        }
        char last = current.charAt(len - 1);
        if (Character.toUpperCase(last) != 'E') {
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
