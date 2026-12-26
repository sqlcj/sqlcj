package org.sqlcj.analysis;

/**
 * The rejection of a column name that no source of a query has, with the
 * position of that name in the query's SQL.
 */
public final class UnknownColumnException extends IllegalArgumentException {

    private final int start;
    private final int end;

    UnknownColumnException(String message, int start, int end) {
        super(message);

        this.start = start;
        this.end = end;
    }

    /** The character offset in the query's SQL the name begins at. */
    public int start() {
        return start;
    }

    /** The character offset in the query's SQL directly after the name. */
    public int end() {
        return end;
    }
}
