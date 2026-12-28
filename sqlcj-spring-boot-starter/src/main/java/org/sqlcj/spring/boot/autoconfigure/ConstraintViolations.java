package org.sqlcj.spring.boot.autoconfigure;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.util.ClassUtils;

/**
 * Reads which constraint a {@link DataAccessException} reports, so an
 * application tells two unique constraints of one table apart:
 *
 * <pre>{@code
 * try {
 *     userRepository.createUser(name, email);
 * } catch (DuplicateKeyException e) {
 *     if ("users_email_key".equals(ConstraintViolations.constraintName(e))) {
 *         // the email is taken
 *     }
 * }
 * }</pre>
 *
 * <p>The name comes from the PostgreSQL driver's exception among the causes,
 * so it does not matter whether a generated repository, a {@code JdbcTemplate},
 * or the commit of a Spring transaction raised the exception.
 */
@NullMarked
public final class ConstraintViolations {

    /** The driver is an optional dependency, so an application may lack it. */
    private static final boolean DRIVER_PRESENT = ClassUtils.isPresent(
        "org.postgresql.util.PSQLException",
        ConstraintViolations.class.getClassLoader()
    );

    private ConstraintViolations() {
    }

    /**
     * The name of the constraint {@code failure} reports, or {@code null} when
     * it reports none: it is no constraint violation, it is one of a
     * {@code NOT NULL} column, for which PostgreSQL reports no name, or the
     * PostgreSQL driver did not raise it.
     */
    public static @Nullable String constraintName(DataAccessException failure) {
        return DRIVER_PRESENT ? PostgresDriver.constraintName(failure) : null;
    }

    /** Everything that needs the driver's classes, loaded only when they exist. */
    private static final class PostgresDriver {

        private static @Nullable String constraintName(Throwable failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof PSQLException driverFailure) {
                    ServerErrorMessage message = driverFailure.getServerErrorMessage();

                    if (message != null && message.getConstraint() != null) {
                        return message.getConstraint();
                    }
                }
            }

            return null;
        }
    }
}
