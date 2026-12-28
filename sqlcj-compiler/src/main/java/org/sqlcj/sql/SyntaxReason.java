package org.sqlcj.sql;

import org.sqlcj.diagnostic.MessageText;
import org.sqlcj.pgparser.PgParserException;

/**
 * The corrective fact of a schema statement or a query PostgreSQL rejected,
 * which is PostgreSQL's own message, such as
 * {@code syntax error at or near ";"}, optionally followed by the column of
 * the file PostgreSQL stopped at.
 *
 * <p>A message that quotes text spanning lines is quoted with its line breaks
 * escaped, so a diagnostic stays one line, and one that quotes the rest of a
 * file is shortened.
 */
public final class SyntaxReason {

    /** What the parser library says of a tree it cannot hand over. */
    private static final String TOO_DEEP = "parse tree is nested too deeply to serialize to protobuf";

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

        if (message.equals(TOO_DEEP)) {
            return "the statement is nested too deeply";
        }

        return MessageText.shortened(MessageText.oneLine(message));
    }
}
