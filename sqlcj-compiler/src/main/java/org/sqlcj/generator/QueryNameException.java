package org.sqlcj.generator;

/** The rejection of the Java name one query generates. */
public final class QueryNameException extends IllegalArgumentException {

    private final String queryName;

    QueryNameException(String message, String queryName) {
        super(message);

        this.queryName = queryName;
    }

    /** The query whose own source has to change. */
    public String queryName() {
        return queryName;
    }
}
