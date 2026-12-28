package org.sqlcj.runtime.exception;

import org.jspecify.annotations.Nullable;

/**
 * Thrown when a statement wrote SQL {@code NULL} into a column declared
 * {@code NOT NULL}, which PostgreSQL reports as SQLSTATE {@code 23502}.
 *
 * <p>PostgreSQL reports the column and no constraint name, so
 * {@link #constraintName()} is {@code null} for it.
 *
 * <p>The underlying {@code SQLException} is the cause, and
 * {@link #sqlState()} reports its SQLSTATE.
 */
public final class NotNullViolationException extends ConstraintViolationException {

    public NotNullViolationException(String message, Throwable cause) {
        super(message, cause);
    }

    public NotNullViolationException(
        String message,
        Throwable cause,
        @Nullable String constraintName
    ) {
        super(message, cause, constraintName);
    }
}
