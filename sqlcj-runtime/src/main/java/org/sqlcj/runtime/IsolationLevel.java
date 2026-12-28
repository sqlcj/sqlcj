package org.sqlcj.runtime;

/**
 * The isolation level of a transaction, given to
 * {@link JdbcTransactions#withIsolation}.
 *
 * <p>PostgreSQL runs {@code READ UNCOMMITTED} as {@code READ COMMITTED}, so
 * there is no constant for it.
 */
public enum IsolationLevel {

    /** Each statement sees the rows committed before that statement began. */
    READ_COMMITTED("READ COMMITTED"),

    /**
     * Every query sees the rows committed before the transaction's first query
     * began. Changing a row that another transaction changed in the meantime is
     * a conflict.
     */
    REPEATABLE_READ("REPEATABLE READ"),

    /**
     * The committed transactions have the same effect as if they had run one
     * after another. Whatever would break that is a conflict.
     */
    SERIALIZABLE("SERIALIZABLE");

    private final String sql;

    IsolationLevel(String sql) {
        this.sql = sql;
    }

    /** The level as SQL names it. */
    String sql() {
        return sql;
    }
}
