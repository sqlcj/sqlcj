package org.sqlcj.runtime;

import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.exception.ConstraintViolationException;

import java.sql.SQLException;

/**
 * Reads the name of the constraint a statement violated from the driver's
 * exception, for {@link ConstraintViolationException#constraintName()}.
 *
 * <p>The JDBC API does not expose the name, and the runtime depends on no
 * driver, so the application states how its driver reports it. With the
 * PostgreSQL driver:
 *
 * <pre>{@code
 * QueryExecutor executor = new JdbcQueryExecutor(
 *     dataSource,
 *     e -> e instanceof PSQLException p && p.getServerErrorMessage() != null
 *         ? p.getServerErrorMessage().getConstraint()
 *         : null
 * );
 * }</pre>
 *
 * <p>{@link JdbcQueryExecutor} calls the reader only for a constraint
 * violation. It hands over the exception it caught and then, while the reader
 * returns {@code null}, each {@code SQLException} among its causes, because a
 * driver may wrap the exception that holds the name, as the PostgreSQL driver
 * does for a batch. A reader is called from every thread that uses the
 * executor.
 */
@FunctionalInterface
public interface ConstraintNameReader {

    /**
     * The name of the constraint {@code failure} reports, or {@code null} when
     * it reports none.
     */
    @Nullable
    String constraintName(SQLException failure);
}
