package org.sqlcj.sql;

/** The rejection of a query's SQL, with the text it is about where that is known. */
public class SqlParseException extends RuntimeException {

    private final int start;
    private final int end;

    public SqlParseException(String message) {
        this(message, 0, 0, null);
    }

    public SqlParseException(String message, Throwable cause) {
        this(message, 0, 0, cause);
    }

    SqlParseException(String message, int start, int end, Throwable cause) {
        super(message, cause);

        this.start = start;
        this.end = end;
    }

    /** The character offset in the SQL the rejected text begins at. */
    public int start() {
        return start;
    }

    /**
     * The character offset in the SQL directly after the rejected text, which
     * is {@link #start()} when the rejection names no text.
     */
    public int end() {
        return end;
    }
}
