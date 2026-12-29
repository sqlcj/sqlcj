package org.sqlcj.runtime;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.sqlcj.runtime.exception.ForeignKeyViolationException;
import org.sqlcj.runtime.exception.QueryCardinalityException;
import org.sqlcj.runtime.exception.QueryExecutionException;
import org.sqlcj.runtime.exception.TransactionConflictException;
import org.sqlcj.runtime.exception.TransactionException;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the transaction helper over H2: the committed and rolled-back paths,
 * the executor the constructor's function builds per transaction, the failure
 * of every JDBC call the helper itself makes, and the auto-commit and closing
 * rules it follows on each of those paths.
 */
class JdbcTransactionsTest {

    /** The generated repository the operations of these tests report. */
    private static final String REPOSITORY = "UsersRepository";

    private static final String INSERT_USER = "INSERT INTO users (id, name) VALUES (?, ?)";

    private JdbcDataSource dataSource;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"
        );

        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()
        ) {

            statement.execute("""
                CREATE TABLE users (
                    id   BIGINT PRIMARY KEY,
                    name VARCHAR(255)
                )
                """);
        }
    }

    /**
     * A normal return commits the work of the callback, including a generated
     * operation and a hand-written statement on the same connection, and
     * {@code inTransaction} returns the callback's value. Auto-commit is
     * disabled before the callback runs, restored after the commit, and the
     * connection is closed.
     */
    @Test
    void shouldReturnTheCallbackValueAndCommit() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        String name = transactions.inTransaction(transaction -> {
            assertFalse(transaction.connection().getAutoCommit());

            transaction.executor().execute(
                REPOSITORY,
                "InsertUser",
                INSERT_USER,
                List.of(1L, "Alice")
            );

            insert(transaction.connection(), 2L, "Bob");

            return "committed";
        });

        assertEquals("committed", name);
        assertEquals(List.of("Alice", "Bob"), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "commit", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /** A callback that returns no value commits the same way. */
    @Test
    void shouldCommitACallbackThatReturnsNoValue() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        transactions.useTransaction(transaction -> insert(transaction.connection(), 1L, "Alice"));

        assertEquals(List.of("Alice"), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "commit", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * The callback runs its generated operations through the executor the
     * constructor's function built, so a decorating executor observes every
     * operation, in order, of a committed and of a rolled-back transaction. The
     * function is applied once per transaction, on that transaction's own
     * connection.
     */
    @Test
    void shouldRunTheCallbackOperationsThroughTheConstructedExecutor() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);

        List<String> operations = new ArrayList<>();
        List<Connection> built = new ArrayList<>();

        JdbcTransactions transactions = new JdbcTransactions(
            recorder.dataSource(),
            connection -> {
                built.add(connection);

                return new RecordingQueryExecutor(new JdbcQueryExecutor(connection), operations);
            }
        );

        List<Connection> received = new ArrayList<>();

        List<Long> committed = transactions.inTransaction(transaction -> {
            received.add(transaction.connection());

            transaction.executor().execute(
                REPOSITORY,
                "InsertUser",
                INSERT_USER,
                List.of(1L, "Alice")
            );

            return transaction.executor().queryMany(
                REPOSITORY,
                "ListUserIds",
                "SELECT id FROM users ORDER BY id",
                List.of(),
                resultSet -> resultSet.getLong("id")
            );
        });

        assertEquals(List.of(1L), committed);

        IllegalStateException thrown = new IllegalStateException("callback failed");

        IllegalStateException failure = assertThrows(
            IllegalStateException.class,
            () -> transactions.useTransaction(transaction -> {
                received.add(transaction.connection());

                transaction.executor().execute(
                    REPOSITORY,
                    "InsertUser",
                    INSERT_USER,
                    List.of(2L, "Bob")
                );

                throw thrown;
            })
        );

        assertSame(thrown, failure);

        // Only the committed transaction's write survives, and both ran every
        // operation through the decorator the function built.
        assertEquals(List.of("Alice"), names());

        assertEquals(
            List.of("execute(InsertUser)", "queryMany(ListUserIds)", "execute(InsertUser)"),
            operations
        );

        // One application of the function per transaction, each on that
        // transaction's own connection.
        assertEquals(2, built.size());
        assertEquals(2, received.size());

        assertSame(received.get(0), built.get(0));
        assertSame(received.get(1), built.get(1));
        assertNotSame(built.get(0), built.get(1));

        assertEquals(
            List.of(
                "getConnection",
                "setAutoCommit(false)",
                "commit",
                "setAutoCommit(true)",
                "close",
                "getConnection",
                "setAutoCommit(false)",
                "rollback",
                "setAutoCommit(true)",
                "close"
            ),
            recorder.calls
        );

        assertEquals(2, recorder.connections.size());
        recorder.assertAllConnectionsClosed();
    }

    /**
     * A runtime exception the constructor's function throws rolls the
     * transaction back and is rethrown as the same instance, exactly as a
     * failure of the callback is, and the callback does not run.
     */
    @Test
    void shouldRollBackAndRethrowAFailureOfTheExecutorFunction() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);

        IllegalStateException thrown = new IllegalStateException("executor failed");

        JdbcTransactions transactions = new JdbcTransactions(
            recorder.dataSource(),
            connection -> {
                throw thrown;
            }
        );

        AtomicBoolean ran = new AtomicBoolean();

        IllegalStateException failure = assertThrows(
            IllegalStateException.class,
            () -> transactions.useTransaction(transaction -> ran.set(true))
        );

        assertSame(thrown, failure);
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(ran.get());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "rollback", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * A runtime exception the callback throws rolls the transaction back and is
     * rethrown as the same instance, after which auto-commit is restored and
     * the connection is closed.
     */
    @Test
    void shouldRollBackAndRethrowARuntimeException() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        IllegalStateException thrown = new IllegalStateException("callback failed");

        IllegalStateException failure = assertThrows(
            IllegalStateException.class,
            () -> transactions.useTransaction(transaction -> {
                insert(transaction.connection(), 1L, "Alice");

                throw thrown;
            })
        );

        assertSame(thrown, failure);
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(List.of(), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "rollback", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /** An error the callback throws rolls the transaction back the same way. */
    @Test
    void shouldRollBackAndRethrowAnError() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        CallbackError thrown = new CallbackError();

        CallbackError failure = assertThrows(
            CallbackError.class,
            () -> transactions.useTransaction(transaction -> {
                insert(transaction.connection(), 1L, "Alice");

                throw thrown;
            })
        );

        assertSame(thrown, failure);
        assertEquals(List.of(), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "rollback", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * A checked {@link SQLException} raised by hand-written JDBC in the
     * callback rolls the transaction back and is rethrown as the same instance,
     * without the caller catching anything the helper added.
     */
    @Test
    void shouldRollBackAndRethrowACheckedSqlException() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        AtomicReference<SQLException> raised = new AtomicReference<>();

        SQLException failure = assertThrows(
            SQLException.class,
            () -> transactions.useTransaction(transaction -> {
                insert(transaction.connection(), 1L, "Alice");

                try (
                    PreparedStatement statement = transaction.connection().prepareStatement(
                        "INSERT INTO missing_table (id) VALUES (?)"
                    )
                ) {
                    statement.setLong(1, 2L);
                    statement.executeUpdate();
                } catch (SQLException e) {
                    raised.set(e);

                    throw e;
                }
            })
        );

        assertSame(raised.get(), failure);
        assertEquals(List.of(), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "rollback", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * A {@link QueryCardinalityException} a generated operation raises on the
     * callback's connection rolls the transaction back, so the write the same
     * transaction already made is discarded, and is rethrown as the same
     * instance.
     */
    @Test
    void shouldRollBackAndRethrowACardinalityFailure() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        AtomicReference<QueryCardinalityException> raised = new AtomicReference<>();

        QueryCardinalityException failure = assertThrows(
            QueryCardinalityException.class,
            () -> transactions.useTransaction(transaction -> {
                QueryExecutor executor = transaction.executor();

                executor.execute(REPOSITORY, "InsertUser", INSERT_USER, List.of(1L, "Alice"));

                try {
                    executor.queryOne(
                        REPOSITORY,
                        "GetUser",
                        "SELECT id FROM users WHERE id = ?",
                        List.of(999L),
                        resultSet -> resultSet.getLong("id")
                    );
                } catch (QueryCardinalityException e) {
                    raised.set(e);

                    throw e;
                }
            })
        );

        assertSame(raised.get(), failure);

        assertEquals(
            "Query 'GetUser' in UsersRepository returned no row; expected exactly one",
            failure.getMessage()
        );

        assertEquals(List.of(), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "rollback", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * An unchecked failure of a row mapper reaches the callback as the
     * {@link QueryExecutionException} naming the query and its repository, and
     * rolls the transaction back exactly as a cardinality failure does, so the
     * write the same transaction already made is discarded.
     */
    @Test
    void shouldRollBackAndRethrowAMapperFailure() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        IllegalStateException mapperFailure = new IllegalStateException("mapper failure");

        AtomicReference<QueryExecutionException> raised = new AtomicReference<>();

        QueryExecutionException failure = assertThrows(
            QueryExecutionException.class,
            () -> transactions.useTransaction(transaction -> {
                QueryExecutor executor = transaction.executor();

                executor.execute(REPOSITORY, "InsertUser", INSERT_USER, List.of(1L, "Alice"));

                try {
                    executor.queryOne(
                        REPOSITORY,
                        "GetUser",
                        "SELECT id FROM users WHERE id = ?",
                        List.of(1L),
                        resultSet -> {
                            throw mapperFailure;
                        }
                    );
                } catch (QueryExecutionException e) {
                    raised.set(e);

                    throw e;
                }
            })
        );

        assertSame(raised.get(), failure);
        assertEquals(QueryExecutionException.class, failure.getClass());

        assertEquals(
            "Failed to execute query 'GetUser' in UsersRepository",
            failure.getMessage()
        );

        assertSame(mapperFailure, failure.getCause());

        assertEquals(List.of(), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "rollback", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * A connection that cannot be obtained fails the transaction before the
     * callback runs, and no connection is left to release.
     */
    @Test
    void shouldFailWhenTheConnectionCannotBeObtained() {
        SQLException cause = new SQLException("no connection");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .failing("getConnection", cause);

        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        AtomicBoolean ran = new AtomicBoolean();

        TransactionException failure = assertThrows(
            TransactionException.class,
            () -> transactions.useTransaction(transaction -> ran.set(true))
        );

        assertEquals("Failed to begin a transaction", failure.getMessage());
        assertSame(cause, failure.getCause());
        assertEquals(0, failure.getSuppressed().length);

        assertFalse(ran.get());
        assertEquals(List.of("getConnection"), recorder.calls);
        assertTrue(recorder.connections.isEmpty());
    }

    /**
     * A connection whose auto-commit cannot be disabled fails the transaction
     * before the callback runs, and that connection is still closed.
     */
    @Test
    void shouldFailWhenAutoCommitCannotBeDisabled() throws SQLException {
        SQLException cause = new SQLException("cannot disable auto-commit");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .failing("setAutoCommit(false)", cause);

        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        AtomicBoolean ran = new AtomicBoolean();

        TransactionException failure = assertThrows(
            TransactionException.class,
            () -> transactions.useTransaction(transaction -> ran.set(true))
        );

        assertEquals("Failed to begin a transaction", failure.getMessage());
        assertSame(cause, failure.getCause());
        assertEquals(0, failure.getSuppressed().length);

        assertFalse(ran.get());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * A commit that fails raises a {@link TransactionException}, leaves
     * auto-commit untouched so that the restore cannot commit the open
     * transaction, and still closes the connection, which discards the work.
     */
    @Test
    void shouldFailWhenTheCommitFails() throws SQLException {
        SQLException cause = new SQLException("cannot commit");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .failing("commit", cause);

        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        TransactionException failure = assertThrows(
            TransactionException.class,
            () -> transactions.useTransaction(transaction -> insert(transaction.connection(), 1L, "Alice"))
        );

        assertEquals("Failed to commit the transaction", failure.getMessage());
        assertSame(cause, failure.getCause());
        assertEquals(0, failure.getSuppressed().length);

        assertEquals(List.of(), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "commit", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * A commit that fails with a SQLSTATE the runtime maps raises that type
     * instead, so a serialization failure and a deadlock PostgreSQL reports at
     * the {@code COMMIT} are caught exactly as one a statement reported, and a
     * constraint PostgreSQL checked at the commit is a constraint violation.
     * The message, the cause, and the auto-commit and closing behavior of a
     * failed commit are unchanged.
     */
    @Test
    void shouldRaiseTheMappedExceptionOfACommitFailure() throws SQLException {
        Map<String, Class<? extends QueryExecutionException>> mapped = new LinkedHashMap<>();

        mapped.put("40001", TransactionConflictException.class);
        mapped.put("40P01", TransactionConflictException.class);
        mapped.put("23503", ForeignKeyViolationException.class);

        for (Map.Entry<String, Class<? extends QueryExecutionException>> state : mapped.entrySet()) {
            SQLException cause = new SQLException("cannot commit", state.getKey());

            TransactionRecorder recorder = new TransactionRecorder(dataSource)
                .failing("commit", cause);

            JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

            QueryExecutionException failure = assertThrows(
                QueryExecutionException.class,
                () -> transactions.useTransaction(transaction -> insert(transaction.connection(), 1L, "Alice"))
            );

            assertEquals(state.getValue(), failure.getClass());
            assertEquals("Failed to commit the transaction", failure.getMessage());
            assertSame(cause, failure.getCause());
            assertEquals(state.getKey(), failure.sqlState());
            assertEquals(0, failure.getSuppressed().length);

            assertEquals(List.of(), names());

            assertEquals(
                List.of("getConnection", "setAutoCommit(false)", "commit", "close"),
                recorder.calls
            );

            recorder.assertOneClosedConnection();
        }

        SQLException commitCause = new SQLException("cannot commit", "40001");
        SQLException closeCause = new SQLException("cannot close");

        TransactionRecorder pendingRecorder = new TransactionRecorder(dataSource)
            .failing("commit", commitCause)
            .failing("close", closeCause);

        JdbcTransactions pendingTransactions = new JdbcTransactions(pendingRecorder.dataSource());

        TransactionConflictException pendingFailure = assertThrows(
            TransactionConflictException.class,
            () -> pendingTransactions.useTransaction(
                transaction -> insert(transaction.connection(), 2L, "Bob")
            )
        );

        assertSame(commitCause, pendingFailure.getCause());
        assertEquals(1, pendingFailure.getSuppressed().length);

        TransactionException suppressed = assertInstanceOf(
            TransactionException.class,
            pendingFailure.getSuppressed()[0]
        );

        assertEquals("Failed to release the transaction's connection", suppressed.getMessage());
        assertSame(closeCause, suppressed.getCause());

        pendingRecorder.closeDelegates();
    }

    /**
     * A failure to begin or to roll back stays a {@link TransactionException}
     * even when it carries a SQLSTATE the runtime maps, because the mapped
     * types name what a statement or a commit did.
     */
    @Test
    void shouldKeepABeginOrRollbackFailureCarryingAMappedSqlStateATransactionException()
        throws SQLException {
        SQLException beginCause = new SQLException("cannot disable auto-commit", "40001");

        TransactionRecorder beginRecorder = new TransactionRecorder(dataSource)
            .failing("setAutoCommit(false)", beginCause);

        JdbcTransactions beginTransactions = new JdbcTransactions(beginRecorder.dataSource());

        TransactionException beginFailure = assertThrows(
            TransactionException.class,
            () -> beginTransactions.useTransaction(
                transaction -> insert(transaction.connection(), 1L, "Alice")
            )
        );

        assertEquals("Failed to begin a transaction", beginFailure.getMessage());
        assertSame(beginCause, beginFailure.getCause());

        beginRecorder.assertOneClosedConnection();

        SQLException rollbackCause = new SQLException("cannot roll back", "40P01");

        TransactionRecorder rollbackRecorder = new TransactionRecorder(dataSource)
            .failing("rollback", rollbackCause);

        JdbcTransactions rollbackTransactions = new JdbcTransactions(rollbackRecorder.dataSource());

        IllegalStateException thrown = new IllegalStateException("callback failed");

        IllegalStateException callbackFailure = assertThrows(
            IllegalStateException.class,
            () -> rollbackTransactions.useTransaction(transaction -> {
                insert(transaction.connection(), 1L, "Alice");

                throw thrown;
            })
        );

        assertSame(thrown, callbackFailure);
        assertEquals(1, callbackFailure.getSuppressed().length);

        TransactionException suppressed = assertInstanceOf(
            TransactionException.class,
            callbackFailure.getSuppressed()[0]
        );

        assertEquals("Failed to roll back the transaction", suppressed.getMessage());
        assertSame(rollbackCause, suppressed.getCause());

        rollbackRecorder.assertOneClosedConnection();
    }

    /**
     * A rollback that fails is attached to the callback's failure as a
     * suppressed {@link TransactionException}, and auto-commit is left
     * untouched so that the restore cannot commit the work the rollback failed
     * to discard.
     */
    @Test
    void shouldAttachARollbackFailureToTheCallbackFailure() throws SQLException {
        SQLException cause = new SQLException("cannot roll back");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .failing("rollback", cause);

        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        IllegalStateException thrown = new IllegalStateException("callback failed");

        IllegalStateException failure = assertThrows(
            IllegalStateException.class,
            () -> transactions.useTransaction(transaction -> {
                insert(transaction.connection(), 1L, "Alice");

                throw thrown;
            })
        );

        assertSame(thrown, failure);
        assertEquals(1, failure.getSuppressed().length);

        TransactionException suppressed = assertInstanceOf(
            TransactionException.class,
            failure.getSuppressed()[0]
        );

        assertEquals("Failed to roll back the transaction", suppressed.getMessage());
        assertSame(cause, suppressed.getCause());

        assertEquals(List.of(), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "rollback", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * Auto-commit that cannot be restored after a successful commit raises a
     * {@link TransactionException} naming the release, and the connection is
     * closed all the same.
     */
    @Test
    void shouldFailWhenAutoCommitCannotBeRestored() throws SQLException {
        SQLException cause = new SQLException("cannot restore auto-commit");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .failing("setAutoCommit(true)", cause);

        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        TransactionException failure = assertThrows(
            TransactionException.class,
            () -> transactions.useTransaction(transaction -> insert(transaction.connection(), 1L, "Alice"))
        );

        assertEquals("Failed to release the transaction's connection", failure.getMessage());
        assertSame(cause, failure.getCause());
        assertEquals(0, failure.getSuppressed().length);

        assertEquals(List.of("Alice"), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "commit", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * A connection that cannot be closed raises a {@link TransactionException}
     * naming the release when the transaction itself succeeded, and is attached
     * to a pending failure as a suppressed exception otherwise.
     */
    @Test
    void shouldReportAFailureToCloseTheConnection() throws SQLException {
        SQLException closeCause = new SQLException("cannot close");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .failing("close", closeCause);

        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        TransactionException failure = assertThrows(
            TransactionException.class,
            () -> transactions.useTransaction(transaction -> insert(transaction.connection(), 1L, "Alice"))
        );

        assertEquals("Failed to release the transaction's connection", failure.getMessage());
        assertSame(closeCause, failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(List.of("Alice"), names());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "commit", "setAutoCommit(true)", "close"),
            recorder.calls
        );

        SQLException commitCause = new SQLException("cannot commit");

        TransactionRecorder pendingRecorder = new TransactionRecorder(dataSource)
            .failing("commit", commitCause)
            .failing("close", closeCause);

        JdbcTransactions pendingTransactions = new JdbcTransactions(pendingRecorder.dataSource());

        TransactionException pendingFailure = assertThrows(
            TransactionException.class,
            () -> pendingTransactions.useTransaction(
                transaction -> insert(transaction.connection(), 2L, "Bob")
            )
        );

        assertEquals("Failed to commit the transaction", pendingFailure.getMessage());
        assertSame(commitCause, pendingFailure.getCause());
        assertEquals(1, pendingFailure.getSuppressed().length);

        TransactionException suppressed = assertInstanceOf(
            TransactionException.class,
            pendingFailure.getSuppressed()[0]
        );

        assertEquals("Failed to release the transaction's connection", suppressed.getMessage());
        assertSame(closeCause, suppressed.getCause());

        assertEquals(
            List.of("getConnection", "setAutoCommit(false)", "commit", "close"),
            pendingRecorder.calls
        );

        recorder.closeDelegates();
        pendingRecorder.closeDelegates();
    }

    /**
     * A connection the DataSource hands out with auto-commit already disabled
     * is not reconfigured at all: the helper neither disables nor restores
     * auto-commit, and only commits and closes.
     */
    @Test
    void shouldNotTouchAutoCommitOfAConnectionThatAlreadyHasItDisabled() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .handingOutConnectionsWithoutAutoCommit();

        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        transactions.useTransaction(transaction -> insert(transaction.connection(), 1L, "Alice"));

        assertEquals(List.of("Alice"), names());

        assertEquals(
            List.of("getConnection", "commit", "close"),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * The options are one statement, run before the executor function and the
     * callback. Each method returns a new helper that keeps the options and the
     * executor function of the one it is called on, which stays unchanged.
     */
    @Test
    void shouldSetTheOptionsBeforeTheCallback() {
        TransactionRecorder recorder = new TransactionRecorder(dataSource).recordingStatements();

        JdbcTransactions plain = new JdbcTransactions(recorder.dataSource(), connection -> {
            recorder.calls.add("executor");

            return new JdbcQueryExecutor(connection);
        });

        Map<JdbcTransactions, List<String>> expected = new LinkedHashMap<>();

        JdbcTransactions serializable = plain.withIsolation(IsolationLevel.SERIALIZABLE);

        expected.put(serializable, List.of("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE"));
        expected.put(plain.readOnly(), List.of("SET TRANSACTION READ ONLY"));
        expected.put(
            serializable.readOnly().withIsolation(IsolationLevel.REPEATABLE_READ),
            List.of("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        );
        expected.put(plain, List.of());

        for (Map.Entry<JdbcTransactions, List<String>> entry : expected.entrySet()) {
            recorder.calls.clear();

            entry.getKey().useTransaction(transaction -> recorder.calls.add("callback"));

            List<String> calls = new ArrayList<>(List.of("getConnection", "setAutoCommit(false)"));

            calls.addAll(entry.getValue());
            calls.addAll(List.of("executor", "callback", "commit", "setAutoCommit(true)", "close"));

            assertEquals(calls, recorder.calls);
        }

        assertThrows(NullPointerException.class, () -> plain.withIsolation(null));
    }

    /** Options that cannot be set are a failure to begin, and the connection is clean. */
    @Test
    void shouldFailWhenTheOptionsCannotBeSet() throws SQLException {
        SQLException cause = new SQLException("cannot set");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .recordingStatements()
            .failing("SET TRANSACTION READ ONLY", cause);

        TransactionException failure = assertThrows(
            TransactionException.class,
            () -> new JdbcTransactions(recorder.dataSource())
                .readOnly()
                .useTransaction(transaction -> recorder.calls.add("callback"))
        );

        assertEquals("Failed to begin a transaction", failure.getMessage());
        assertSame(cause, failure.getCause());
        assertEquals(0, failure.getSuppressed().length);

        assertEquals(
            List.of(
                "getConnection",
                "setAutoCommit(false)",
                "SET TRANSACTION READ ONLY",
                "rollback",
                "setAutoCommit(true)",
                "close"
            ),
            recorder.calls
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * With an option, a failed commit is rolled back before auto-commit is
     * restored, and the conflict keeps its type.
     */
    @Test
    void shouldRestoreAutoCommitAfterAFailedCommitWithOptions() throws SQLException {
        SQLException cause = new SQLException("cannot commit", "40001");

        TransactionRecorder recorder = new TransactionRecorder(dataSource)
            .recordingStatements()
            .failing("commit", cause);

        TransactionConflictException failure = assertThrows(
            TransactionConflictException.class,
            () -> new JdbcTransactions(recorder.dataSource())
                .withIsolation(IsolationLevel.SERIALIZABLE)
                .useTransaction(transaction -> insert(transaction.connection(), 1L, "Alice"))
        );

        assertSame(cause, failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(List.of(), names());

        assertEquals(
            List.of("commit", "rollback", "setAutoCommit(true)", "close"),
            recorder.calls.subList(3, recorder.calls.size())
        );

        recorder.assertOneClosedConnection();
    }

    /**
     * With an option, a connection that cannot be cleaned up is aborted before
     * it is closed. Every failure is reported, also that of the abort.
     */
    @Test
    void shouldAbortAConnectionWithOptionsThatCannotBeCleanedUp() throws SQLException {
        SQLException abortCause = new SQLException("cannot abort");
        SQLException restoreCause = new SQLException("cannot restore");

        TransactionRecorder restoring = new TransactionRecorder(dataSource)
            .recordingStatements()
            .failing("setAutoCommit(true)", restoreCause)
            .failing("abort", abortCause);

        TransactionException restoreFailure = assertThrows(
            TransactionException.class,
            () -> new JdbcTransactions(restoring.dataSource())
                .readOnly()
                .useTransaction(transaction -> {
                })
        );

        assertSame(restoreCause, restoreFailure.getCause());
        assertEquals(1, restoreFailure.getSuppressed().length);
        assertSame(abortCause, restoreFailure.getSuppressed()[0].getCause());
        assertEquals(
            List.of("commit", "setAutoCommit(true)", "abort", "close"),
            restoring.calls.subList(3, restoring.calls.size())
        );

        SQLException commitCause = new SQLException("cannot commit");
        SQLException rollbackCause = new SQLException("cannot roll back");

        TransactionRecorder rollingBack = new TransactionRecorder(dataSource)
            .recordingStatements()
            .failing("commit", commitCause)
            .failing("rollback", rollbackCause);

        TransactionException commitFailure = assertThrows(
            TransactionException.class,
            () -> new JdbcTransactions(rollingBack.dataSource())
                .readOnly()
                .useTransaction(transaction -> {
                })
        );

        assertSame(commitCause, commitFailure.getCause());
        assertEquals(1, commitFailure.getSuppressed().length);
        assertSame(rollbackCause, commitFailure.getSuppressed()[0].getCause());
        assertEquals(
            List.of("commit", "rollback", "abort", "close"),
            rollingBack.calls.subList(3, rollingBack.calls.size())
        );
    }

    /**
     * A call made inside another call's callback runs on its own connection as
     * an independent transaction: its commit stands even though the outer
     * transaction is rolled back afterwards.
     */
    @Test
    void shouldRunANestedCallAsAnIndependentTransaction() throws SQLException {
        TransactionRecorder recorder = new TransactionRecorder(dataSource);
        JdbcTransactions transactions = new JdbcTransactions(recorder.dataSource());

        IllegalStateException thrown = new IllegalStateException("outer failed");

        IllegalStateException failure = assertThrows(
            IllegalStateException.class,
            () -> transactions.useTransaction(outer -> {
                insert(outer.connection(), 1L, "Alice");

                transactions.useTransaction(inner -> {
                    assertNotSame(outer.connection(), inner.connection());

                    insert(inner.connection(), 2L, "Bob");
                });

                throw thrown;
            })
        );

        assertSame(thrown, failure);
        assertEquals(List.of("Bob"), names());

        assertEquals(
            List.of(
                "getConnection",
                "setAutoCommit(false)",
                "getConnection",
                "setAutoCommit(false)",
                "commit",
                "setAutoCommit(true)",
                "close",
                "rollback",
                "setAutoCommit(true)",
                "close"
            ),
            recorder.calls
        );

        assertEquals(2, recorder.connections.size());
        recorder.assertAllConnectionsClosed();
    }

    /**
     * A callback that throws no checked exception needs neither a
     * {@code catch} nor a {@code throws} clause, so this test method declares
     * neither.
     */
    @Test
    void shouldRequireNoCatchOrThrowsForACallbackThatThrowsNothing() {
        JdbcTransactions transactions = new JdbcTransactions(dataSource);

        long rows = transactions.inTransaction(transaction -> 1L);

        assertEquals(1L, rows);

        transactions.useTransaction(Assertions::assertNotNull);
    }

    private void insert(Connection connection, long id, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_USER)) {
            statement.setLong(1, id);
            statement.setString(2, name);

            assertEquals(1, statement.executeUpdate());
        }
    }

    /** The committed names, read on a connection of its own. */
    private List<String> names() throws SQLException {
        List<String> names = new ArrayList<>();

        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery("SELECT name FROM users ORDER BY id")
        ) {
            while (resultSet.next()) {
                names.add(resultSet.getString("name"));
            }
        }

        return names;
    }

    /** An error a callback of these tests throws, distinct from an assertion failure. */
    private static final class CallbackError extends Error {
    }

    /**
     * The application's decorated executor: it records the operation and the
     * query of every call it is given, in order, and delegates each one, so a
     * test can assert both what the callback ran through it and what reached
     * the database.
     */
    private static final class RecordingQueryExecutor implements QueryExecutor {

        private final QueryExecutor delegate;

        private final List<String> operations;

        private RecordingQueryExecutor(QueryExecutor delegate, List<String> operations) {
            this.delegate = delegate;
            this.operations = operations;
        }

        @Override
        public <T> T queryOne(
            String repository,
            String query,
            String sql,
            List<?> parameters,
            RowMapper<T> mapper
        ) {
            record("queryOne", query);

            return delegate.queryOne(repository, query, sql, parameters, mapper);
        }

        @Override
        public <T> Optional<T> queryOptional(
            String repository,
            String query,
            String sql,
            List<?> parameters,
            RowMapper<T> mapper
        ) {
            record("queryOptional", query);

            return delegate.queryOptional(repository, query, sql, parameters, mapper);
        }

        @Override
        public <T> List<T> queryMany(
            String repository,
            String query,
            String sql,
            List<?> parameters,
            RowMapper<T> mapper
        ) {
            record("queryMany", query);

            return delegate.queryMany(repository, query, sql, parameters, mapper);
        }

        @Override
        public int execute(String repository, String query, String sql, List<?> parameters) {
            record("execute", query);

            return delegate.execute(repository, query, sql, parameters);
        }

        @Override
        public int[] executeBatch(
            String repository,
            String query,
            String sql,
            List<? extends List<?>> batch
        ) {
            record("executeBatch", query);

            return delegate.executeBatch(repository, query, sql, batch);
        }

        private void record(String operation, String query) {
            operations.add("%s(%s)".formatted(operation, query));
        }
    }

    /**
     * Records the transaction calls the helper made and can fail any one of
     * them. A tracked DataSource and connection are dynamic proxies that
     * delegate every other call; a call configured to fail is recorded and then
     * raises its {@link SQLException} instead of reaching the delegate, so the
     * delegate connection of a failing {@code close} is released by
     * {@link #closeDelegates()} instead.
     */
    private static final class TransactionRecorder {

        /** The connection calls that are recorded and that can be made to fail. */
        private static final List<String> RECORDED = List.of(
            "setAutoCommit",
            "commit",
            "rollback",
            "abort",
            "close"
        );

        private final DataSource delegate;

        private final List<String> calls = new ArrayList<>();

        private final List<Connection> connections = new ArrayList<>();

        private final Map<String, SQLException> failures = new LinkedHashMap<>();

        private boolean autoCommitAlreadyDisabled;

        private boolean recordingStatements;

        private TransactionRecorder(DataSource delegate) {
            this.delegate = delegate;
        }

        /** Fails the named recorded call with the given {@link SQLException}. */
        private TransactionRecorder failing(String call, SQLException failure) {
            failures.put(call, failure);

            return this;
        }

        /**
         * Hands out connections whose auto-commit is already disabled, without
         * recording that preparation as a call of the helper.
         */
        private TransactionRecorder handingOutConnectionsWithoutAutoCommit() {
            autoCommitAlreadyDisabled = true;

            return this;
        }

        /**
         * Records the SQL of a plain statement instead of running it, because
         * H2 does not know {@code SET TRANSACTION}.
         */
        private TransactionRecorder recordingStatements() {
            recordingStatements = true;

            return this;
        }

        private Statement recordedStatement() {
            return (Statement) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { Statement.class },
                (proxy, method, arguments) -> {
                    if ("execute".equals(method.getName())) {
                        record((String) arguments[0]);

                        return false;
                    }

                    assertEquals("close", method.getName());

                    return null;
                }
            );
        }

        private DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { DataSource.class },
                (proxy, method, arguments) -> {
                    if (!"getConnection".equals(method.getName())) {
                        return invoke(delegate, method, arguments);
                    }

                    record("getConnection");

                    Connection connection = (Connection) invoke(delegate, method, arguments);

                    connections.add(connection);

                    if (autoCommitAlreadyDisabled) {
                        connection.setAutoCommit(false);
                    }

                    return track(connection);
                }
            );
        }

        private Connection track(Connection connection) {
            return (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, arguments) -> {
                    if (RECORDED.contains(method.getName())) {
                        record(call(method, arguments));
                    }

                    if (recordingStatements && "createStatement".equals(method.getName())) {
                        return recordedStatement();
                    }

                    return invoke(connection, method, arguments);
                }
            );
        }

        /** The recorded name of a call, with the argument of {@code setAutoCommit}. */
        private String call(Method method, Object[] arguments) {
            if ("setAutoCommit".equals(method.getName())) {
                return "setAutoCommit(%s)".formatted(arguments[0]);
            }

            return method.getName();
        }

        private void record(String call) throws SQLException {
            calls.add(call);

            SQLException failure = failures.get(call);

            if (failure != null) {
                throw failure;
            }
        }

        private Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
            try {
                return method.invoke(target, arguments);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        private void assertOneClosedConnection() throws SQLException {
            assertEquals(1, connections.size());

            assertAllConnectionsClosed();
        }

        private void assertAllConnectionsClosed() throws SQLException {
            for (Connection connection : connections) {
                assertTrue(connection.isClosed());
            }
        }

        /** Closes the delegate connections a failing {@code close} left open. */
        private void closeDelegates() throws SQLException {
            for (Connection connection : connections) {
                connection.close();
            }
        }
    }
}
