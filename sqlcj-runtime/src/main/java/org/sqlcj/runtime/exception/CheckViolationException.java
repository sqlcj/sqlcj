package org.sqlcj.runtime.exception;

import org.jspecify.annotations.Nullable;

/**
 * Thrown when a statement wrote a row a {@code CHECK} constraint rejects,
 * which PostgreSQL reports as SQLSTATE {@code 23514}.
 *
 * <p>The underlying {@code SQLException} is the cause, and
 * {@link #sqlState()} reports its SQLSTATE.
 */
public final class CheckViolationException extends ConstraintViolationException {

    public CheckViolationException(String message, Throwable cause) {
        super(message, cause);
    }

    public CheckViolationException(
        String message,
        Throwable cause,
        @Nullable String constraintName
    ) {
        super(message, cause, constraintName);
    }
}
