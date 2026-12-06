package dev.liberio.schemora.internal.sql;

/** The lexical rules of a database that matter for splitting a script into statements. */
public final class SqlSyntax {

    /** PostgreSQL: {@code E'..'} strings, {@code $$} bodies, nested block comments. */
    public static final SqlSyntax POSTGRES = new SqlSyntax(false, true, true, false, false, false, true);
    /** H2: close to PostgreSQL ({@code $$} is supported for function bodies). */
    public static final SqlSyntax H2 = new SqlSyntax(false, false, true, false, false, false, false);
    /**
     * MySQL / MariaDB: backslash escapes in every string, backtick identifiers, {@code #} comments,
     * {@code -- } comments only with a following space, and the client-side {@code DELIMITER} directive.
     */
    public static final SqlSyntax MYSQL = new SqlSyntax(true, false, false, true, true, true, false);

    final boolean backslashEscapesInAllStrings;
    final boolean escapeStringPrefix;
    final boolean dollarQuotes;
    final boolean backtickIdentifiers;
    final boolean hashComments;
    final boolean delimiterDirective;
    final boolean nestedBlockComments;

    private SqlSyntax(boolean backslashEscapesInAllStrings, boolean escapeStringPrefix, boolean dollarQuotes,
                      boolean backtickIdentifiers, boolean hashComments, boolean delimiterDirective,
                      boolean nestedBlockComments) {
        this.backslashEscapesInAllStrings = backslashEscapesInAllStrings;
        this.escapeStringPrefix = escapeStringPrefix;
        this.dollarQuotes = dollarQuotes;
        this.backtickIdentifiers = backtickIdentifiers;
        this.hashComments = hashComments;
        this.delimiterDirective = delimiterDirective;
        this.nestedBlockComments = nestedBlockComments;
    }
}
