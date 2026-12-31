package org.sqlcj.runtime;

import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.exception.CheckViolationException;
import org.sqlcj.runtime.exception.ConstraintViolationException;
import org.sqlcj.runtime.exception.ForeignKeyViolationException;
import org.sqlcj.runtime.exception.NotNullViolationException;
import org.sqlcj.runtime.exception.QueryCardinalityException;
import org.sqlcj.runtime.exception.QueryExecutionException;
import org.sqlcj.runtime.exception.QueryTimeoutException;
import org.sqlcj.runtime.exception.TransactionConflictException;
import org.sqlcj.runtime.exception.UniqueViolationException;
import org.sqlcj.runtime.exception.UnmappableValueException;
import org.sqlcj.runtime.type.SqlArray;
import org.sqlcj.runtime.type.UntypedText;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Executes generated queries over JDBC.
 *
 * <p>An executor is constructed either with a {@link DataSource} or with a
 * caller-owned {@link Connection}. Both construction paths share the same
 * positional parameter binding, row mapping, cardinality enforcement,
 * affected-row counting, and exception translation. Only connection ownership
 * differs:
 *
 * <ul>
 * <li>{@link #JdbcQueryExecutor(DataSource)} obtains one connection per
 * operation and closes it before the operation returns. Each operation
 * therefore runs on that connection's own transaction state, typically one
 * auto-committed statement.</li>
 * <li>{@link #JdbcQueryExecutor(Connection)} runs every operation on the
 * supplied connection and never closes, commits, or rolls it back, never
 * changes its auto-commit setting, and never otherwise configures it. The
 * application alone controls the connection's lifetime and transaction, so
 * several generated operations can take part in one application-controlled
 * commit or rollback.</li>
 * </ul>
 *
 * <p>Each argument is bound at its one-based position with
 * {@link PreparedStatement#setObject(int, Object)}, so a null argument is bound
 * as SQL {@code NULL}. There are two exceptions. An {@link UntypedText}
 * argument's {@link UntypedText#value() value} is bound with
 * {@link java.sql.Types#OTHER}, which sends the text without a declared SQL
 * type and lets the database type it from the context of its placeholder. A
 * {@link SqlArray} argument's {@link SqlArray#elements() elements} are bound
 * with {@link PreparedStatement#setArray(int, java.sql.Array)} as an array
 * built with {@link Connection#createArrayOf} on the connection the operation
 * runs on, and a null list is bound with
 * {@link PreparedStatement#setNull(int, int)} and
 * {@link java.sql.Types#ARRAY}.
 *
 * <p>{@link #queryOne} reads the first row, maps it, and then advances the
 * result set once more to prove that there is no second row.
 * {@link #queryOptional} does the same but reports no row as
 * {@link Optional#empty()}. A row count an annotation does not allow raises a
 * {@link QueryCardinalityException} naming the query and its repository; the
 * statement has already executed, so a returning write that fails the check has
 * already changed the database.
 *
 * <p>An unchecked failure of the row mapper of {@link #queryOne},
 * {@link #queryOptional}, or {@link #queryMany} is rethrown as a
 * {@link QueryExecutionException} with the message {@code "Failed to execute
 * query '<query>' in <repository>"} and the mapper's own exception as its
 * cause, so a mapping failure names the query it was read for. A value the
 * generated API cannot represent, which the generated enum's
 * {@code fromValue} reports as an {@link UnmappableValueException}, keeps that
 * type, its {@link UnmappableValueException#type() type}, and its
 * {@link UnmappableValueException#value() value}; every other unchecked
 * failure becomes a plain {@link QueryExecutionException}. An {@link Error} a
 * mapper raises is rethrown unchanged.
 *
 * <p>{@link #executeBatch} executes its SQL once per element of the batch, in
 * the order of the batch, as one JDBC batch on one connection, binds each
 * element exactly as a single execution binds its arguments, and returns the
 * counts the driver reported, unchanged. An empty batch executes nothing,
 * obtains no connection, and returns an empty array. Its transaction handling
 * follows the connection it runs on:
 *
 * <ul>
 * <li>On a connection obtained from the {@link DataSource} in auto-commit mode
 * the batch is one transaction: auto-commit is disabled for it, a successful
 * batch is committed, one that fails, at its commit too, is rolled back, and
 * auto-commit is restored only after a successful commit or rollback, because
 * changing it during an open transaction commits that transaction. When the
 * rollback fails or auto-commit cannot be restored, the connection is aborted
 * before it is closed, so a pool cannot hand it out again in an unknown
 * state.</li>
 * <li>A connection the {@link DataSource} hands out with auto-commit already
 * disabled is in a transaction of its own, so the batch takes part in it and is
 * never committed, rolled back, or reconfigured.</li>
 * <li>A connection of an application server's transaction can report
 * auto-commit mode although the server owns the transaction, as Open Liberty's
 * does. It is recognized once the statement is prepared, which is when such a
 * server joins its transaction: the connection then refuses
 * {@code setAutoCommit(true)}, a call that changes nothing on any other
 * connection in auto-commit mode. The batch takes part in the server's
 * transaction and is never committed, rolled back, or reconfigured here: the
 * server commits it or rolls it back with the rest of the transaction. The
 * refusal itself is not reported.</li>
 * <li>On a caller-owned connection the batch is never committed or rolled back,
 * and the connection's auto-commit setting is never changed, as for every other
 * operation.</li>
 * </ul>
 *
 * <p>Every {@link SQLException} a batch raises, a
 * {@link java.sql.BatchUpdateException} included, is translated exactly as
 * every other operation's is, by the SQLSTATE of that exception itself, and a
 * failure to roll back, to restore auto-commit, or to close the obtained
 * connection that follows it is attached to it as a suppressed
 * {@link QueryExecutionException}. The commit of a batch that is its own
 * transaction is translated the same way, because PostgreSQL reports a
 * serialization conflict or a deferred constraint there.
 *
 * <p>An unchecked failure of a batch on a connection obtained from the
 * {@link DataSource} is rethrown unchanged, as the same instance, after the
 * batch is rolled back, when auto-commit was disabled for it, and the
 * connection is closed. A failure to roll back, to restore auto-commit, or to
 * close that connection is attached to it as a suppressed
 * {@link QueryExecutionException}.
 *
 * <p>In both paths the {@link PreparedStatement} and any {@link ResultSet}
 * opened for an operation are closed before that operation returns, on success,
 * on a cardinality failure, and on any other failure, and a connection obtained
 * for an operation is closed on every path.
 *
 * <p>Every {@link SQLException} raised while acquiring a connection, preparing
 * a statement, binding parameters, executing, reading results, or closing a
 * DataSource-acquired connection is translated into a
 * {@link QueryExecutionException} with the message {@code "Failed to execute
 * query '<query>' in <repository>"} and the {@code SQLException} as its cause.
 *
 * <p>A failed statement, a failed batch, and the commit of a batch that is its
 * own transaction raise the subclass of {@link QueryExecutionException} that
 * their SQLSTATE names, such as {@link UniqueViolationException} or
 * {@link TransactionConflictException}, and a plain
 * {@link QueryExecutionException} for every other code. The connection steps
 * around them stay plain: acquiring a connection, disabling and restoring a
 * batch's auto-commit, rolling a failed batch back, and closing an acquired
 * connection.
 *
 * <p>A {@link ConstraintViolationException} names its constraint when the
 * executor was given a {@link ConstraintNameReader}. A {@link RuntimeException}
 * the reader throws does not replace the violation: the violation is raised
 * without a name, with the reader's exception attached as suppressed.
 *
 * <p>This executor is blocking and synchronous. An instance constructed with a
 * caller-owned connection inherits that connection's confinement to a single
 * thread at a time.
 */
public final class JdbcQueryExecutor implements QueryExecutor {

    /** The reader of an executor that was given none. */
    private static final ConstraintNameReader NO_NAME = failure -> null;

    private final @Nullable DataSource dataSource;

    private final @Nullable Connection connection;

    private final ConstraintNameReader constraintNames;

    /**
     * Creates an executor that acquires and closes one connection from the
     * given {@code dataSource} per operation.
     */
    public JdbcQueryExecutor(DataSource dataSource) {
        this(dataSource, NO_NAME);
    }

    /**
     * Creates an executor like {@link #JdbcQueryExecutor(DataSource)} whose
     * constraint violations carry the name {@code constraintNames} reads.
     */
    public JdbcQueryExecutor(DataSource dataSource, ConstraintNameReader constraintNames) {
        this.dataSource = dataSource;
        this.connection = null;
        this.constraintNames = Objects.requireNonNull(constraintNames, "constraintNames");
    }

    /**
     * Creates an executor that runs every operation on the given caller-owned
     * {@code connection}. The connection is never closed, committed, rolled
     * back, or reconfigured by this executor.
     */
    public JdbcQueryExecutor(Connection connection) {
        this(connection, NO_NAME);
    }

    /**
     * Creates an executor like {@link #JdbcQueryExecutor(Connection)} whose
     * constraint violations carry the name {@code constraintNames} reads.
     */
    public JdbcQueryExecutor(Connection connection, ConstraintNameReader constraintNames) {
        this.dataSource = null;
        this.connection = connection;
        this.constraintNames = Objects.requireNonNull(constraintNames, "constraintNames");
    }

    @Override
    public <T> T queryOne(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        return onStatement(repository, query, sql, parameters, statement -> {
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new QueryCardinalityException(
                        cardinalityMessage(
                            repository,
                            query,
                            "returned no row; expected exactly one"
                        )
                    );
                }

                T row = map(repository, query, resultSet, mapper);

                if (resultSet.next()) {
                    throw new QueryCardinalityException(
                        cardinalityMessage(
                            repository,
                            query,
                            "returned more than one row; expected exactly one"
                        )
                    );
                }

                return row;
            }
        });
    }

    @Override
    public <T> Optional<T> queryOptional(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        return onStatement(repository, query, sql, parameters, statement -> {
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }

                T row = map(repository, query, resultSet, mapper);

                if (resultSet.next()) {
                    throw new QueryCardinalityException(
                        cardinalityMessage(
                            repository,
                            query,
                            "returned more than one row; expected at most one"
                        )
                    );
                }

                return Optional.of(row);
            }
        });
    }

    @Override
    public <T> List<T> queryMany(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        RowMapper<T> mapper
    ) {
        return onStatement(repository, query, sql, parameters, statement -> {
            try (ResultSet resultSet = statement.executeQuery()) {
                List<T> results = new ArrayList<>();

                while (resultSet.next()) {
                    results.add(map(repository, query, resultSet, mapper));
                }

                return results;
            }
        });
    }

    @Override
    public int execute(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters
    ) {
        return onStatement(repository, query, sql, parameters, PreparedStatement::executeUpdate);
    }

    @Override
    public int[] executeBatch(
        String repository,
        String query,
        String sql,
        List<? extends List<? extends @Nullable Object>> batch
    ) {
        if (Objects.requireNonNull(batch, "batch").isEmpty()) {
            return new int[0];
        }

        String failureMessage = failureMessage(repository, query);

        if (connection != null) {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                return addAndExecuteBatch(connection, statement, batch);
            } catch (SQLException e) {
                throw translate(failureMessage, e);
            }
        }

        return batchOnAcquiredConnection(failureMessage, sql, batch);
    }

    /**
     * Runs the batch on a connection acquired for it, as one transaction when
     * that connection is in auto-commit mode and as part of the connection's
     * open transaction, or of the server's that owns it, otherwise, and closes
     * the connection on every path. The statement is closed before the commit,
     * so a failure to close it cannot follow a stored batch.
     */
    private int[] batchOnAcquiredConnection(
        String failureMessage,
        String sql,
        List<? extends List<? extends @Nullable Object>> batch
    ) {
        Connection acquired = acquireConnection(failureMessage);

        QueryExecutionException failure = null;
        boolean autoCommitDisabled = false;
        boolean restoreAutoCommit = false;
        int[] counts = null;

        try {
            try {
                try (PreparedStatement statement = acquired.prepareStatement(sql)) {
                    autoCommitDisabled = disableAutoCommit(acquired, failureMessage);

                    counts = addAndExecuteBatch(acquired, statement, batch);
                }

                if (autoCommitDisabled) {
                    acquired.commit();

                    restoreAutoCommit = true;
                }
            } catch (SQLException e) {
                failure = translate(failureMessage, e);

                if (autoCommitDisabled) {
                    restoreAutoCommit = rollBack(acquired, failureMessage, failure);
                }
            }
        } catch (RuntimeException | Error e) {
            discard(acquired, autoCommitDisabled, failureMessage, e);

            throw e;
        }

        failure = release(acquired, restoreAutoCommit, failureMessage, failure);

        if (failure != null) {
            throw failure;
        }

        return counts;
    }

    private Connection acquireConnection(String failureMessage) {
        try {
            return Objects.requireNonNull(dataSource).getConnection();
        } catch (SQLException e) {
            throw new QueryExecutionException(failureMessage, e);
        }
    }

    /**
     * Disables auto-commit for a batch that is a transaction of its own, and
     * reports whether it did: not on a connection without auto-commit, and not
     * on one whose transaction a server owns. A server may join its transaction
     * only when a statement is prepared, so the batch's statement must be
     * prepared before this call. A failure is a connection step's, so it stays
     * a plain {@link QueryExecutionException}.
     */
    private static boolean disableAutoCommit(Connection target, String failureMessage) {
        try {
            if (!target.getAutoCommit()) {
                return false;
            }

            try {
                target.setAutoCommit(true);
            } catch (SQLException serverOwnsTransaction) {
                return false;
            }

            target.setAutoCommit(false);

            return true;
        } catch (SQLException e) {
            throw new QueryExecutionException(failureMessage, e);
        }
    }

    /**
     * Adds one batch entry per argument list to the prepared statement and
     * returns the counts the driver reported.
     */
    private int[] addAndExecuteBatch(
        Connection target,
        PreparedStatement statement,
        List<? extends List<? extends @Nullable Object>> batch
    ) throws SQLException {
        for (List<? extends @Nullable Object> parameters : batch) {
            bindParameters(target, statement, parameters);

            statement.addBatch();
        }

        return statement.executeBatch();
    }

    /**
     * Rolls the batch back and releases its connection after an unchecked
     * failure, so that failure can be rethrown untranslated with a rollback,
     * restore, or close failure attached to it as a suppressed
     * {@link QueryExecutionException}.
     */
    private void discard(
        Connection target,
        boolean autoCommitDisabled,
        String failureMessage,
        Throwable failure
    ) {
        boolean restoreAutoCommit = autoCommitDisabled
            && rollBack(target, failureMessage, failure);

        QueryExecutionException released = release(
            target,
            restoreAutoCommit,
            failureMessage,
            null
        );

        if (released != null) {
            failure.addSuppressed(released);
        }
    }

    /**
     * Rolls the failed batch back, attaching a rollback failure to the pending
     * {@code failure} as suppressed, and reports whether the rollback
     * succeeded, because a failed rollback leaves a transaction the restore of
     * auto-commit would commit. A connection whose rollback failed is aborted.
     */
    private boolean rollBack(
        Connection target,
        String failureMessage,
        Throwable failure
    ) {
        try {
            target.rollback();

            return true;
        } catch (SQLException e) {
            failure.addSuppressed(new QueryExecutionException(failureMessage, e));

            abort(target, failureMessage, failure);

            return false;
        }
    }

    /**
     * Ends the physical connection, so that closing it afterwards cannot give a
     * pool a usable connection in an unknown state. A failure to do so is
     * attached to the pending {@code failure} as suppressed.
     */
    private static void abort(Connection target, String failureMessage, Throwable failure) {
        try {
            target.abort(Runnable::run);
        } catch (SQLException e) {
            failure.addSuppressed(new QueryExecutionException(failureMessage, e));
        }
    }

    /**
     * Restores auto-commit when asked and always closes the connection,
     * returning the pending {@code failure} with a failure of either step
     * attached to it as suppressed, that failure itself when none was pending,
     * or {@code null} when nothing failed. A connection whose auto-commit cannot
     * be restored is aborted before it is closed.
     */
    private @Nullable QueryExecutionException release(
        Connection target,
        boolean restoreAutoCommit,
        String failureMessage,
        @Nullable QueryExecutionException failure
    ) {
        QueryExecutionException pending = failure;

        if (restoreAutoCommit) {
            try {
                target.setAutoCommit(true);
            } catch (SQLException e) {
                pending = attach(pending, failureMessage, e);

                abort(target, failureMessage, pending);
            }
        }

        try {
            target.close();
        } catch (SQLException e) {
            pending = attach(pending, failureMessage, e);
        }

        return pending;
    }

    private static QueryExecutionException attach(
        @Nullable QueryExecutionException pending,
        String failureMessage,
        SQLException e
    ) {
        QueryExecutionException failure = new QueryExecutionException(failureMessage, e);

        if (pending == null) {
            return failure;
        }

        pending.addSuppressed(failure);

        return pending;
    }

    /**
     * Runs the given operation on a prepared statement of the connection this
     * executor owns or was given, closing the statement afterward and closing
     * the connection only when this executor acquired it.
     */
    private <T> T onStatement(
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        StatementOperation<T> operation
    ) {
        if (connection != null) {
            return onConnection(connection, repository, query, sql, parameters, operation);
        }

        try (Connection acquired = Objects.requireNonNull(dataSource).getConnection()) {
            return onConnection(acquired, repository, query, sql, parameters, operation);
        } catch (SQLException e) {
            throw new QueryExecutionException(
                failureMessage(repository, query),
                e
            );
        }
    }

    private <T> T onConnection(
        Connection target,
        String repository,
        String query,
        String sql,
        List<? extends @Nullable Object> parameters,
        StatementOperation<T> operation
    ) {
        try (PreparedStatement statement = target.prepareStatement(sql)) {
            bindParameters(target, statement, parameters);

            return operation.run(statement);
        } catch (SQLException e) {
            throw translate(failureMessage(repository, query), e);
        }
    }

    /**
     * Maps the row the result set stands on and names the query and its
     * repository for a failure of the mapper itself, which no SQLSTATE covers:
     * a value the generated API cannot represent keeps its
     * {@link UnmappableValueException} type, its type, and its value, and
     * every other unchecked failure becomes a plain
     * {@link QueryExecutionException}, each with the mapper's own exception as
     * its cause. A {@link SQLException} the mapper raises is translated where
     * every other one of the operation is, and an {@link Error} is rethrown
     * unchanged.
     */
    private <T> T map(
        String repository,
        String query,
        ResultSet resultSet,
        RowMapper<T> mapper
    ) throws SQLException {
        try {
            return mapper.map(resultSet);
        } catch (UnmappableValueException e) {
            throw new UnmappableValueException(
                failureMessage(repository, query),
                e.type(),
                e.value(),
                e
            );
        } catch (RuntimeException e) {
            throw new QueryExecutionException(failureMessage(repository, query), e);
        }
    }

    /**
     * Binds each argument at its one-based position: an {@link UntypedText} as
     * its text without a declared SQL type, a {@link SqlArray} as an array of
     * its element type built on the connection the operation runs on, and every
     * other argument as itself.
     */
    private void bindParameters(
        Connection target,
        PreparedStatement statement,
        List<? extends @Nullable Object> parameters
    ) throws SQLException {
        for (int i = 0; i < parameters.size(); i++) {
            Object parameter = parameters.get(i);

            if (parameter instanceof UntypedText text) {
                statement.setObject(i + 1, text.value(), Types.OTHER);
            } else if (parameter instanceof SqlArray array) {
                bindArray(target, statement, i + 1, array.elementType(), array.elements());
            } else {
                statement.setObject(i + 1, parameter);
            }
        }
    }

    /**
     * Binds one array argument, a null list as a SQL {@code NULL} array and
     * every other list as a server array of its element type, built with
     * {@link Connection#createArrayOf}.
     */
    private void bindArray(
        Connection target,
        PreparedStatement statement,
        int position,
        String elementType,
        @Nullable List<? extends @Nullable Object> elements
    ) throws SQLException {
        if (elements == null) {
            statement.setNull(position, Types.ARRAY);

            return;
        }

        statement.setArray(
            position,
            target.createArrayOf(elementType, elements.toArray())
        );
    }

    /**
     * The failure of a statement, of a batch, or of a batch's own commit: the
     * database-neutral exception its SQLSTATE names, or a plain
     * {@link QueryExecutionException} when no specific type covers that code.
     */
    private QueryExecutionException translate(String failureMessage, SQLException e) {
        QueryExecutionException mapped = mapped(failureMessage, e, constraintNames);

        return mapped != null ? mapped : new QueryExecutionException(failureMessage, e);
    }

    /**
     * The database-neutral exception the SQLSTATE of the given failure names,
     * or {@code null} when no specific type covers it, which leaves the
     * failure a plain {@link QueryExecutionException}.
     *
     * <p>SQLSTATE comes from the SQL standard, so most of this mapping is not
     * one database's own. The code of the failure itself is read: the
     * PostgreSQL driver sets the failed statement's SQLSTATE on a
     * {@link java.sql.BatchUpdateException} too, so a batch is mapped like a
     * single statement.
     *
     * <p>{@link JdbcTransactions} maps a failed commit through this method,
     * because PostgreSQL reports a serialization conflict or a deferred
     * constraint at the {@code COMMIT} rather than at the statement. It has no
     * reader, so a violation mapped here names no constraint.
     */
    static @Nullable QueryExecutionException mapped(String failureMessage, SQLException e) {
        return mapped(failureMessage, e, NO_NAME);
    }

    private static @Nullable QueryExecutionException mapped(
        String failureMessage,
        SQLException e,
        ConstraintNameReader constraintNames
    ) {
        String sqlState = e.getSQLState();

        if (sqlState == null) {
            return null;
        }

        return switch (sqlState) {
            case "40001", "40P01" -> new TransactionConflictException(failureMessage, e);
            case "57014" -> new QueryTimeoutException(failureMessage, e);
            default -> sqlState.startsWith("23")
                ? violation(sqlState, failureMessage, e, constraintNames)
                : null;
        };
    }

    /** The exception of a SQLSTATE of class {@code 23}, with its constraint's name. */
    private static ConstraintViolationException violation(
        String sqlState,
        String failureMessage,
        SQLException e,
        ConstraintNameReader constraintNames
    ) {
        String name = null;
        RuntimeException readerFailure = null;

        try {
            name = constraintName(e, constraintNames);
        } catch (RuntimeException failure) {
            readerFailure = failure;
        }

        ConstraintViolationException violation = switch (sqlState) {
            case "23505" -> new UniqueViolationException(failureMessage, e, name);
            case "23503" -> new ForeignKeyViolationException(failureMessage, e, name);
            case "23502" -> new NotNullViolationException(failureMessage, e, name);
            case "23514" -> new CheckViolationException(failureMessage, e, name);
            default -> new ConstraintViolationException(failureMessage, e, name);
        };

        if (readerFailure != null) {
            violation.addSuppressed(readerFailure);
        }

        return violation;
    }

    /**
     * The first name the reader finds in the failure and its causes, because
     * the PostgreSQL driver's {@link java.sql.BatchUpdateException} holds the
     * exception that carries it as its cause.
     */
    private static @Nullable String constraintName(
        SQLException e,
        ConstraintNameReader constraintNames
    ) {
        for (Throwable failure = e; failure != null; failure = failure.getCause()) {
            if (failure instanceof SQLException sqlFailure) {
                String name = constraintNames.constraintName(sqlFailure);

                if (name != null) {
                    return name;
                }
            }
        }

        return null;
    }

    private static String failureMessage(String repository, String query) {
        return "Failed to execute query '%s' in %s".formatted(query, repository);
    }

    private static String cardinalityMessage(String repository, String query, String outcome) {
        return "Query '%s' in %s %s".formatted(query, repository, outcome);
    }

    private interface StatementOperation<T> {

        T run(PreparedStatement statement) throws SQLException;
    }
}
