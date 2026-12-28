package org.sqlcj.schema.parser;

/**
 * Signals that a schema source states something sqlcj cannot read or does not
 * support, at the line of the source it states it on.
 */
public class SchemaParseException extends RuntimeException {

    private final int line;

    /** A failure of the statement being applied, whose line the parser adds. */
    SchemaParseException(String message) {
        this(message, 0, null);
    }

    public SchemaParseException(String message, int line, Throwable cause) {
        super(message, cause);

        this.line = line;
    }

    /**
     * The one-based line of the schema source the failure belongs to, or
     * {@code 0} when the failure names no line.
     */
    public int line() {
        return line;
    }
}
