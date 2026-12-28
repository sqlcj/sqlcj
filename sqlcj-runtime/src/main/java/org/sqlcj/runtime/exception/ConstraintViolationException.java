package org.sqlcj.runtime.exception;

import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.ConstraintNameReader;
import org.sqlcj.runtime.JdbcTransactions;

/**
 * Thrown when a statement violated a constraint of the schema, which SQLSTATE
 * class {@code 23} reports.
 *
 * <p>A violation the database names precisely raises one of the four
 * subclasses {@link UniqueViolationException},
 * {@link ForeignKeyViolationException}, {@link NotNullViolationException}, and
 * {@link CheckViolationException} instead. This class itself is raised for
 * every other code of class {@code 23}, such as PostgreSQL's exclusion
 * violation {@code 23P01}, so code that catches it covers every constraint
 * violation, however precisely a database reports it.
 *
 * <p>{@link #constraintName()} tells two constraints of one table apart, when
 * the executor was given a {@link ConstraintNameReader}. The underlying
 * {@code SQLException} is the cause, and {@link #sqlState()} reports its
 * SQLSTATE.
 */
public class ConstraintViolationException extends QueryExecutionException {

    private final @Nullable String constraintName;

    public ConstraintViolationException(String message, Throwable cause) {
        this(message, cause, null);
    }

    public ConstraintViolationException(
        String message,
        Throwable cause,
        @Nullable String constraintName
    ) {
        super(message, cause);

        this.constraintName = constraintName;
    }

    /**
     * The name of the constraint that was violated, as the database reports
     * it, or {@code null} when it is unknown.
     *
     * <p>It is unknown when the executor was given no
     * {@link ConstraintNameReader}, when the database reports no name, as
     * PostgreSQL does for a {@code NOT NULL} column, and when the commit of a
     * {@link JdbcTransactions} transaction reported the violation.
     */
    public @Nullable String constraintName() {
        return constraintName;
    }
}
