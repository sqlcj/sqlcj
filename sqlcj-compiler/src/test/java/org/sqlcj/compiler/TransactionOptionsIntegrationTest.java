package org.sqlcj.compiler;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.TestPostgres;
import org.sqlcj.runtime.IsolationLevel;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.JdbcTransactions;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.exception.QueryExecutionException;
import org.sqlcj.runtime.exception.TransactionConflictException;
import org.sqlcj.runtime.exception.TransactionException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the transaction helper's isolation level and read-only mode, and the
 * cleanup after a transaction of the helper or of a batch, against PostgreSQL.
 * The tests run on a pool of one connection that restores nothing itself, so
 * whatever a transaction leaves behind is seen by the next one.
 *
 * <p>The class is skipped when Docker is unavailable, unless
 * {@code -Dsqlcj.test.requireDocker=true} turns that into a failure.
 */
@EnabledIf("dockerAvailable")
class TransactionOptionsIntegrationTest {

    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    private static PostgreSQLContainer<?> postgres;

    /** Opens a connection of its own for each call, beside the pool. */
    private static PGSimpleDataSource direct;

    private Pool pool;

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean(REQUIRE_DOCKER_PROPERTY)) {
            throw new IllegalStateException(
                "Docker is unavailable, but " + REQUIRE_DOCKER_PROPERTY + " requires these tests to run."
            );
        }

        return available;
    }

    @BeforeAll
    static void startPostgres() {
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();

        direct = newDataSource();

        execute(new JdbcQueryExecutor(direct), "CREATE TABLE users (id BIGINT PRIMARY KEY, name TEXT NOT NULL)");
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void setUp() throws SQLException {
        QueryExecutor executor = new JdbcQueryExecutor(direct);

        execute(executor, "TRUNCATE users");
        execute(executor, "INSERT INTO users VALUES (1, 'Alice'), (2, 'Bob')");

        pool = new Pool(direct.getConnection());
    }

    @AfterEach
    void closePool() throws SQLException {
        pool.connection.close();
    }

    /**
     * PostgreSQL refuses a write of a read-only transaction and still answers
     * its reads. The same connection writes again afterwards.
     */
    @Test
    void shouldRefuseAWriteInAReadOnlyTransaction() throws SQLException {
        JdbcTransactions transactions = new JdbcTransactions(pool.dataSource());
        JdbcTransactions readOnly = transactions.readOnly();

        assertEquals("2", readOnly.inTransaction(transaction -> userCount(transaction.executor())));
        assertCleanConnection("read committed");

        QueryExecutionException failure = assertThrows(
            QueryExecutionException.class,
            () -> readOnly.useTransaction(
                transaction -> execute(transaction.executor(), "INSERT INTO users VALUES (3, 'Carol')")
            )
        );

        assertEquals("25006", failure.sqlState());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals("2", userCount(new JdbcQueryExecutor(direct)));
        assertCleanConnection("read committed");

        transactions.useTransaction(
            transaction -> execute(transaction.executor(), "INSERT INTO users VALUES (3, 'Carol')")
        );

        assertEquals("3", userCount(new JdbcQueryExecutor(direct)));
    }

    /** Each level is the one PostgreSQL uses, with and without read-only. */
    @ParameterizedTest
    @EnumSource(IsolationLevel.class)
    void shouldRunAtTheIsolationLevel(IsolationLevel level) throws SQLException {
        String expected = level.name().toLowerCase().replace('_', ' ');

        JdbcTransactions transactions = new JdbcTransactions(pool.dataSource()).withIsolation(level);

        transactions.useTransaction(transaction -> {
            assertEquals(expected, show(transaction.executor(), "transaction_isolation"));
            assertEquals("off", show(transaction.executor(), "transaction_read_only"));
        });

        assertCleanConnection("read committed");

        transactions.readOnly().useTransaction(transaction -> {
            assertEquals(expected, show(transaction.executor(), "transaction_isolation"));
            assertEquals("on", show(transaction.executor(), "transaction_read_only"));
        });

        assertCleanConnection("read committed");
    }

    /** The level replaces the connection's own default for one transaction only. */
    @Test
    void shouldKeepTheDefaultLevelOfTheConnection() throws SQLException {
        execute(
            new JdbcQueryExecutor(pool.connection),
            "SET default_transaction_isolation = 'serializable'"
        );

        new JdbcTransactions(pool.dataSource())
            .withIsolation(IsolationLevel.READ_COMMITTED)
            .useTransaction(
                transaction -> assertEquals(
                    "read committed",
                    show(transaction.executor(), "transaction_isolation")
                )
            );

        assertCleanConnection("serializable");
    }

    /**
     * A row another transaction commits between two reads is seen by the second
     * read at {@code READ COMMITTED} only.
     */
    @Test
    void shouldReadFromOneSnapshotAtRepeatableRead() {
        JdbcTransactions transactions = new JdbcTransactions(pool.dataSource());

        assertEquals("3", countAfterARivalInsert(transactions.withIsolation(IsolationLevel.READ_COMMITTED), 3));
        assertEquals("3", countAfterARivalInsert(transactions.withIsolation(IsolationLevel.REPEATABLE_READ), 4));
        assertEquals("4", userCount(new JdbcQueryExecutor(direct)));
    }

    private String countAfterARivalInsert(JdbcTransactions transactions, int id) {
        return transactions.inTransaction(transaction -> {
            userCount(transaction.executor());

            execute(new JdbcQueryExecutor(direct), "INSERT INTO users VALUES (" + id + ", 'Rival')");

            return userCount(transaction.executor());
        });
    }

    /**
     * Two {@code SERIALIZABLE} transactions that each write what the other one
     * read conflict at the second commit. The connection of the failed one is
     * clean, and running the work again on it succeeds.
     */
    @Test
    void shouldReportAConflictAtTheCommitAndLeaveTheConnectionClean() throws SQLException {
        JdbcTransactions serializable = new JdbcTransactions(pool.dataSource())
            .withIsolation(IsolationLevel.SERIALIZABLE);
        JdbcTransactions rival = new JdbcTransactions(direct).withIsolation(IsolationLevel.SERIALIZABLE);

        TransactionConflictException failure = assertThrows(
            TransactionConflictException.class,
            () -> serializable.useTransaction(transaction -> {
                userCount(transaction.executor());

                rival.useTransaction(other -> {
                    userCount(other.executor());
                    execute(other.executor(), "INSERT INTO users VALUES (3, 'Rival')");
                    // Neither transaction sees the insert of the other one.
                    execute(transaction.executor(), "INSERT INTO users VALUES (4, 'Mine')");
                });
            })
        );

        assertEquals("Failed to commit the transaction", failure.getMessage());
        assertEquals("40001", failure.sqlState());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals("3", userCount(new JdbcQueryExecutor(direct)));
        assertCleanConnection("read committed");

        serializable.useTransaction(
            transaction -> execute(transaction.executor(), "INSERT INTO users VALUES (4, 'Mine')")
        );

        assertEquals("4", userCount(new JdbcQueryExecutor(direct)));
        assertCleanConnection("read committed");
    }

    /**
     * Without an option too, a failed commit leaves a clean connection, so a
     * later write outside a transaction is stored. The commit fails here on a
     * constraint that PostgreSQL checks only then.
     */
    @Test
    void shouldLeaveTheConnectionCleanAfterAFailedCommitWithoutOptions() throws SQLException {
        createCodes();

        QueryExecutionException failure = assertThrows(
            QueryExecutionException.class,
            () -> new JdbcTransactions(pool.dataSource()).useTransaction(
                transaction -> execute(transaction.executor(), "INSERT INTO codes VALUES (1), (1)")
            )
        );

        assertEquals("Failed to commit the transaction", failure.getMessage());
        assertEquals("23505", failure.sqlState());
        assertCleanConnection("read committed");

        execute(new JdbcQueryExecutor(pool.dataSource()), "INSERT INTO users VALUES (3, 'Carol')");

        assertEquals("3", userCount(new JdbcQueryExecutor(direct)));
    }

    /** The same for a batch, which is a transaction of its own here. */
    @Test
    void shouldLeaveTheConnectionCleanAfterAFailedCommitOfABatch() throws SQLException {
        createCodes();

        QueryExecutor executor = new JdbcQueryExecutor(pool.dataSource());

        QueryExecutionException failure = assertThrows(
            QueryExecutionException.class,
            () -> executor.executeBatch(
                "Test",
                "InsertCodes",
                "INSERT INTO codes VALUES (?)",
                List.of(List.of(1), List.of(1))
            )
        );

        assertEquals("23505", failure.sqlState());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals("0", text(new JdbcQueryExecutor(direct), "SELECT count(*) FROM codes"));
        assertCleanConnection("read committed");

        execute(executor, "INSERT INTO users VALUES (3, 'Carol')");

        assertEquals("3", userCount(new JdbcQueryExecutor(direct)));
    }

    /** A table whose unique constraint PostgreSQL checks only at the commit. */
    private static void createCodes() {
        QueryExecutor executor = new JdbcQueryExecutor(direct);

        execute(executor, "DROP TABLE IF EXISTS codes");
        execute(executor, "CREATE TABLE codes (code INT UNIQUE DEFERRABLE INITIALLY DEFERRED)");
    }

    /** A conflict a statement reports is the same type as one of the commit. */
    @Test
    void shouldReportAConflictOfAStatementAndLeaveTheConnectionClean() throws SQLException {
        JdbcTransactions serializable = new JdbcTransactions(pool.dataSource())
            .withIsolation(IsolationLevel.SERIALIZABLE);

        TransactionConflictException failure = assertThrows(
            TransactionConflictException.class,
            () -> serializable.useTransaction(transaction -> {
                userCount(transaction.executor());

                execute(new JdbcQueryExecutor(direct), "UPDATE users SET name = 'Rival' WHERE id = 1");
                execute(transaction.executor(), "UPDATE users SET name = 'Mine' WHERE id = 1");
            })
        );

        assertEquals("40001", failure.sqlState());
        assertEquals(0, failure.getSuppressed().length);
        assertCleanConnection("read committed");
    }

    /**
     * A connection that cannot be cleaned up is ended rather than left in the
     * pool with an open transaction or without auto-commit, and the caller is
     * told.
     */
    @ParameterizedTest
    @ValueSource(strings = { "rollback", "setAutoCommit(true)" })
    void shouldEndAConnectionItCannotCleanUp(String failingCall) throws SQLException {
        pool.failingCall = failingCall;

        IllegalStateException failure = assertThrows(
            IllegalStateException.class,
            () -> new JdbcTransactions(pool.dataSource()).useTransaction(transaction -> {
                throw new IllegalStateException("callback failed");
            })
        );

        assertEquals(1, failure.getSuppressed().length);
        assertInstanceOf(TransactionException.class, failure.getSuppressed()[0]);
        assertTrue(pool.connection.isClosed());
    }

    /** The same for a batch, here one whose second row fails. */
    @ParameterizedTest
    @ValueSource(strings = { "rollback", "setAutoCommit(true)" })
    void shouldEndAConnectionABatchCannotCleanUp(String failingCall) throws SQLException {
        pool.failingCall = failingCall;

        QueryExecutionException failure = assertThrows(
            QueryExecutionException.class,
            () -> new JdbcQueryExecutor(pool.dataSource()).executeBatch(
                "Test",
                "InsertUsers",
                "INSERT INTO users VALUES (?, ?)",
                List.of(List.of(3L, "Carol"), List.of(1L, "Alice"))
            )
        );

        assertEquals("23505", failure.sqlState());
        assertEquals(1, failure.getSuppressed().length);
        assertInstanceOf(QueryExecutionException.class, failure.getSuppressed()[0]);
        assertTrue(pool.connection.isClosed());
        assertEquals("2", userCount(new JdbcQueryExecutor(direct)));
    }

    /**
     * Asserts what the pool's connection would give its next user: auto-commit,
     * writes, and the given isolation level.
     */
    private void assertCleanConnection(String isolation) throws SQLException {
        assertFalse(pool.connection.isClosed());
        assertTrue(pool.connection.getAutoCommit());
        assertFalse(pool.connection.isReadOnly());

        QueryExecutor executor = new JdbcQueryExecutor(pool.connection);

        assertEquals("off", show(executor, "transaction_read_only"));
        assertEquals("off", show(executor, "default_transaction_read_only"));
        assertEquals(isolation, show(executor, "transaction_isolation"));
        assertEquals(isolation, show(executor, "default_transaction_isolation"));
    }

    private static PGSimpleDataSource newDataSource() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();

        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());

        return dataSource;
    }

    private static void execute(QueryExecutor executor, String sql) {
        executor.execute("Test", "Execute", sql, List.of());
    }

    private static String show(QueryExecutor executor, String setting) {
        return text(executor, "SHOW " + setting);
    }

    private static String userCount(QueryExecutor executor) {
        return text(executor, "SELECT count(*) FROM users");
    }

    private static String text(QueryExecutor executor, String sql) {
        return executor.queryOne("Test", "Read", sql, List.of(), resultSet -> resultSet.getString(1));
    }

    /**
     * A pool of one connection. Closing what it hands out keeps the physical
     * connection open and restores nothing. One call can be made to fail, but
     * only while auto-commit is disabled, because JDBC makes
     * {@code setAutoCommit(true)} a call without effect in auto-commit mode.
     */
    private static final class Pool {

        private final Connection connection;

        private String failingCall = "";

        private Pool(Connection connection) {
            this.connection = connection;
        }

        private DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { DataSource.class },
                (proxy, method, arguments) -> {
                    assertEquals("getConnection", method.getName());

                    return handedOut();
                }
            );
        }

        private Connection handedOut() {
            return (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, arguments) -> {
                    if (method.getName().equals("close")) {
                        return null;
                    }

                    if (
                        call(method, arguments).equals(failingCall)
                            && !connection.getAutoCommit()
                    ) {
                        throw new SQLException("cannot " + failingCall);
                    }

                    try {
                        return method.invoke(connection, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }
            );
        }

        private static String call(Method method, Object[] arguments) {
            return method.getName().equals("setAutoCommit")
                ? "setAutoCommit(%s)".formatted(arguments[0])
                : method.getName();
        }
    }
}
