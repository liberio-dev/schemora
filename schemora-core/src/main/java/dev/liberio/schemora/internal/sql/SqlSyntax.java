package dev.liberio.schemora.internal.sql;

/** The lexical rules of a database that matter for splitting a script into statements. */
public final class SqlSyntax {

    /** PostgreSQL: {@code E'..'} strings, {@code $$} bodies, nested block comments. */
    public static final SqlSyntax POSTGRES = new Builder().escapeStringPrefix().dollarQuotes().nestedBlockComments()
            .build();
    /** H2: close to PostgreSQL ({@code $$} is supported for function bodies). */
    public static final SqlSyntax H2 = new Builder().dollarQuotes().build();
    /**
     * MySQL / MariaDB: backslash escapes in every string, backtick identifiers, {@code #} comments,
     * {@code -- } comments only with a following space, and the client-side {@code DELIMITER} directive.
     */
    public static final SqlSyntax MYSQL = new Builder().backslashEscapesInAllStrings().backtickIdentifiers()
            .hashComments().delimiterDirective().build();
    /**
     * Microsoft SQL Server (T-SQL): {@code GO} lines separate batches (as in SSMS and sqlcmd), {@code [bracket]}
     * identifiers, nested block comments, and a {@code CREATE PROCEDURE/FUNCTION/TRIGGER/VIEW} statement extends to
     * the end of its batch (semicolons inside its body do not split it), exactly as SQL Server itself treats it.
     */
    public static final SqlSyntax SQLSERVER = new Builder().bracketIdentifiers().nestedBlockComments()
            .goBatchSeparator().routineTakesWholeBatch().build();

    final boolean backslashEscapesInAllStrings;
    final boolean escapeStringPrefix;
    final boolean dollarQuotes;
    final boolean backtickIdentifiers;
    final boolean bracketIdentifiers;
    final boolean hashComments;
    final boolean delimiterDirective;
    final boolean nestedBlockComments;
    final boolean goBatchSeparator;
    final boolean routineTakesWholeBatch;

    private SqlSyntax(Builder b) {
        this.backslashEscapesInAllStrings = b.backslashEscapesInAllStrings;
        this.escapeStringPrefix = b.escapeStringPrefix;
        this.dollarQuotes = b.dollarQuotes;
        this.backtickIdentifiers = b.backtickIdentifiers;
        this.bracketIdentifiers = b.bracketIdentifiers;
        this.hashComments = b.hashComments;
        this.delimiterDirective = b.delimiterDirective;
        this.nestedBlockComments = b.nestedBlockComments;
        this.goBatchSeparator = b.goBatchSeparator;
        this.routineTakesWholeBatch = b.routineTakesWholeBatch;
    }

    private static final class Builder {
        boolean backslashEscapesInAllStrings;
        boolean escapeStringPrefix;
        boolean dollarQuotes;
        boolean backtickIdentifiers;
        boolean bracketIdentifiers;
        boolean hashComments;
        boolean delimiterDirective;
        boolean nestedBlockComments;
        boolean goBatchSeparator;
        boolean routineTakesWholeBatch;

        Builder backslashEscapesInAllStrings() {
            backslashEscapesInAllStrings = true;
            return this;
        }

        Builder escapeStringPrefix() {
            escapeStringPrefix = true;
            return this;
        }

        Builder dollarQuotes() {
            dollarQuotes = true;
            return this;
        }

        Builder backtickIdentifiers() {
            backtickIdentifiers = true;
            return this;
        }

        Builder bracketIdentifiers() {
            bracketIdentifiers = true;
            return this;
        }

        Builder hashComments() {
            hashComments = true;
            return this;
        }

        Builder delimiterDirective() {
            delimiterDirective = true;
            return this;
        }

        Builder nestedBlockComments() {
            nestedBlockComments = true;
            return this;
        }

        Builder goBatchSeparator() {
            goBatchSeparator = true;
            return this;
        }

        Builder routineTakesWholeBatch() {
            routineTakesWholeBatch = true;
            return this;
        }

        SqlSyntax build() {
            return new SqlSyntax(this);
        }
    }
}
