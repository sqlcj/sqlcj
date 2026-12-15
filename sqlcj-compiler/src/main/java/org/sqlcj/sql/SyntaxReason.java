package org.sqlcj.sql;

import org.sqlcj.pgparser.PgParserException;

/**
 * The corrective fact of a schema statement or a query PostgreSQL rejected,
 * which is PostgreSQL's own message, such as
 * {@code syntax error at or near ";"}, optionally followed by the column of
 * the file PostgreSQL stopped at.
 *
 * <p>A message that quotes text spanning lines is quoted with its line breaks
 * escaped, so a diagnostic stays one line.
 */
public final class SyntaxReason {

    private SyntaxReason() {
    }

    /** PostgreSQL's own message alone, for a failure that states no position. */
    public static String of(PgParserException failure) {
        return message(failure);
    }

    /** PostgreSQL's own message, followed by the column it stopped at. */
    public static String at(PgParserException failure, int column) {
        return "%s at column %d".formatted(message(failure), column);
    }

    private static String message(PgParserException failure) {
        String message = failure.getMessage();

        if (message == null || message.isBlank()) {
            return "PostgreSQL rejected the statement";
        }

        return message
            .replace("\r", "\\r")
            .replace("\n", "\\n");
    }
}
