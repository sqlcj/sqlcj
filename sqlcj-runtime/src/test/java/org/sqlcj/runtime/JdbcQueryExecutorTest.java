package org.sqlcj.runtime;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcQueryExecutorTest {

    /** The generated repository every operation of these tests reports. */
    private static final String REPOSITORY = "UsersRepository";

    /** The read the single-row operations of the mapping tests execute. */
    private static final String SELECT_USER = "SELECT id, name FROM users WHERE id = ?";

    /**
     * Every SQLSTATE the executor maps to a type of its own, one further code
     * of class {@code 23}, an unmapped code, and a driver failure that reports
     * no code at all, each with the exception the executor must raise for it.
     */
    private static final List<MappedState> MAPPED_STATES = List.of(
        new MappedState("23505", UniqueViolationException.class),
        new MappedState("23503", ForeignKeyViolationException.class),
        new MappedState("23502", NotNullViolationException.class),
        new MappedState("23514", CheckViolationException.class),
        new MappedState("23P01", ConstraintViolationException.class),
        new MappedState("40001", TransactionConflictException.class),
        new MappedState("40P01", TransactionConflictException.class),
        new MappedState("57014", QueryTimeoutException.class),
        new MappedState("42P01", QueryExecutionException.class),
        new MappedState(null, QueryExecutionException.class)
    );

    private JdbcDataSource dataSource;
    private JdbcQueryExecutor executor;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"
        );

        executor = new JdbcQueryExecutor(dataSource);

        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()
        ) {

            statement.execute("""
                CREATE TABLE users (
                    id BIGINT PRIMARY KEY,
                    name VARCHAR(255),
                    active BOOLEAN,
                    birth_date DATE,
                    created_at TIMESTAMP,
                    balance DECIMAL(10, 2)
                )
                """);

            statement.execute("""
                INSERT INTO users
                    (id, name, active, birth_date, created_at, balance)
                VALUES
                    (1, 'Alice', TRUE, '1990-01-15',
                     '2026-01-01 10:00:00', 100.50),
                    (2, 'Bob', FALSE, '1985-05-20',
                     '2026-02-01 11:30:00', 200.75),
                    (3, 'Charlie', TRUE, '1995-10-10',
                     '2026-03-01 12:45:00', 300.25)
                """);
        }
    }

    @Test
    void shouldBindSingleParameter() {
        Long result = executor.queryOne(
            REPOSITORY,
            "GetUser",
            "SELECT id FROM users WHERE id = ?",
            List.of(1L),
            resultSet -> resultSet.getLong("id")
        );

        assertEquals(1L, result);
    }

    @Test
    void shouldBindParametersInOrder() {
        String result = executor.queryOne(
            REPOSITORY,
            "GetUser",
            """
                SELECT name
                FROM users
                WHERE id = ?
                  AND active = ?
                """,
            List.of(2L, false),
            resultSet -> resultSet.getString("name")
        );

        assertEquals("Bob", result);
    }

    @Test
    void shouldBindSupportedJavaTypes() {
        String result = executor.queryOne(
            REPOSITORY,
            "GetUser",
            """
                SELECT name
                FROM users
                WHERE birth_date = ?
                  AND created_at = ?
                  AND balance = ?
                """,
            List.of(
                LocalDate.of(1990, 1, 15),
                LocalDateTime.of(2026, 1, 1, 10, 0),
                new BigDecimal("100.50")
            ),
            resultSet -> resultSet.getString("name")
        );

        assertEquals("Alice", result);
    }

    /**
     * An {@link UntypedText} argument is bound as its text without a declared
     * SQL type, so the database types it from the context of its placeholder,
     * while every other argument keeps its untouched {@code setObject} binding.
     */
    @Test
    void shouldBindUntypedTextWithoutADeclaredSqlType() throws SQLException {
        BindingRecorder recorder = new BindingRecorder();

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                recorder.track(connection)
            );

            assertEquals(
                1,
                connectionExecutor.execute(
                    REPOSITORY,
                    "UpdateUserName",
                    "UPDATE users SET name = ? WHERE id = ?",
                    Arrays.asList(new UntypedText("Alicia"), 1L)
                )
            );
        }

        assertEquals(
            List.of(
                new BoundParameter(1, "Alicia", Types.OTHER),
                new BoundParameter(2, 1L, null)
            ),
            recorder.bindings
        );
    }

    /** A null {@link UntypedText} value is bound without a declared SQL type too. */
    @Test
    void shouldBindNullUntypedTextWithoutADeclaredSqlType() throws SQLException {
        BindingRecorder recorder = new BindingRecorder();

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                recorder.track(connection)
            );

            assertEquals(
                1,
                connectionExecutor.execute(
                    REPOSITORY,
                    "UpdateUserName",
                    "UPDATE users SET name = ? WHERE id = ?",
                    Arrays.asList(new UntypedText(null), 1L)
                )
            );
        }

        assertEquals(
            List.of(
                new BoundParameter(1, null, Types.OTHER),
                new BoundParameter(2, 1L, null)
            ),
            recorder.bindings
        );

        assertNull(
            executor.queryOne(
                REPOSITORY,
                "GetUser",
                "SELECT name FROM users WHERE id = ?",
                List.of(1L),
                resultSet -> resultSet.getString("name")
            )
        );
    }

    /**
     * A {@link SqlArray} argument is bound as a server array of its element
     * type, built on the connection the operation runs on, and its null
     * elements are carried into that array. Every other argument keeps its
     * untouched {@code setObject} binding.
     */
    @Test
    void shouldBindSqlArrayAsAServerArray() throws SQLException {
        BindingRecorder recorder = new BindingRecorder();

        try (Connection connection = dataSource.getConnection()) {
            createTaggedTable(connection);

            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                recorder.track(connection)
            );

            assertEquals(
                1,
                connectionExecutor.execute(
                    REPOSITORY,
                    "InsertTagged",
                    "INSERT INTO tagged (id, tags) VALUES (?, ?)",
                    Arrays.asList(1L, new SqlArray("varchar", Arrays.asList("a", null, "b")))
                )
            );
        }

        assertEquals(
            List.of(new BoundParameter(1, 1L, null)),
            recorder.bindings
        );

        assertEquals(
            List.of(new CreatedArray("varchar", Arrays.asList("a", null, "b"))),
            recorder.createdArrays
        );

        assertEquals(List.of(2), recorder.arrayPositions);
        assertTrue(recorder.nullBindings.isEmpty());
    }

    /**
     * A {@link SqlArray} whose elements are {@code null} is bound as a SQL
     * {@code NULL} array, so no array value is built at all.
     */
    @Test
    void shouldBindNullSqlArrayElementsAsANullArray() throws SQLException {
        BindingRecorder recorder = new BindingRecorder();

        try (Connection connection = dataSource.getConnection()) {
            createTaggedTable(connection);

            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                recorder.track(connection)
            );

            assertEquals(
                1,
                connectionExecutor.execute(
                    REPOSITORY,
                    "InsertTagged",
                    "INSERT INTO tagged (id, tags) VALUES (?, ?)",
                    Arrays.asList(1L, new SqlArray("varchar", null))
                )
            );
        }

        assertEquals(
            List.of(new BoundParameter(2, null, Types.ARRAY)),
            recorder.nullBindings
        );

        assertTrue(recorder.createdArrays.isEmpty());
        assertTrue(recorder.arrayPositions.isEmpty());
    }

    private void createTaggedTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                CREATE TABLE tagged (
                    id   BIGINT PRIMARY KEY,
                    tags VARCHAR ARRAY
                )
                """);
        }
    }

    @Test
    void shouldReturnAllRowsForQueryMany() {
        List<User> results = executor.queryMany(
            REPOSITORY,
            "ListUsers",
            """
                SELECT id, name
                FROM users
                WHERE active = ?
                ORDER BY id
                """,
            List.of(true),
            resultSet -> new User(
                resultSet.getLong("id"),
                resultSet.getString("name")
            )
        );

        assertEquals(
            List.of(
                new User(1L, "Alice"),
                new User(3L, "Charlie")
            ),
            results
        );
    }

    @Test
    void shouldReturnEmptyListWhenQueryManyFindsNoRows() {
        List<User> results = executor.queryMany(
            REPOSITORY,
            "ListUsers",
            """
                SELECT id, name
                FROM users
                WHERE id = ?
                """,
            List.of(999L),
            resultSet -> new User(
                resultSet.getLong("id"),
                resultSet.getString("name")
            )
        );

        assertTrue(results.isEmpty());
    }

    @Test
    void shouldReturnTheRowWhenQueryOneFindsExactlyOneRow() {
        User result = executor.queryOne(
            REPOSITORY,
            "GetUser",
            "SELECT id, name FROM users WHERE id = ?",
            List.of(1L),
            userMapper()
        );

        assertEquals(new User(1L, "Alice"), result);
    }

    @Test
    void shouldFailWhenQueryOneFindsNoRow() {
        QueryCardinalityException exception = assertThrows(
            QueryCardinalityException.class,
            () -> executor.queryOne(
                REPOSITORY,
                "GetUser",
                "SELECT id, name FROM users WHERE id = ?",
                List.of(999L),
                userMapper()
            )
        );

        assertEquals(
            "Query 'GetUser' in UsersRepository returned no row; expected exactly one",
            exception.getMessage()
        );

        assertNull(exception.getCause());
        assertInstanceOf(QueryExecutionException.class, exception);
    }

    @Test
    void shouldFailWhenQueryOneFindsMoreThanOneRow() {
        QueryCardinalityException exception = assertThrows(
            QueryCardinalityException.class,
            () -> executor.queryOne(
                REPOSITORY,
                "GetUser",
                "SELECT id, name FROM users WHERE active = ? ORDER BY id",
                List.of(true),
                userMapper()
            )
        );

        assertEquals(
            "Query 'GetUser' in UsersRepository returned more than one row; expected exactly one",
            exception.getMessage()
        );

        assertNull(exception.getCause());
    }

    @Test
    void shouldReturnTheRowWhenQueryOptionalFindsOneRow() {
        Optional<User> result = executor.queryOptional(
            REPOSITORY,
            "FindUser",
            "SELECT id, name FROM users WHERE id = ?",
            List.of(2L),
            userMapper()
        );

        assertEquals(Optional.of(new User(2L, "Bob")), result);
    }

    @Test
    void shouldReturnEmptyOptionalWhenQueryOptionalFindsNoRow() {
        Optional<User> result = executor.queryOptional(
            REPOSITORY,
            "FindUser",
            "SELECT id, name FROM users WHERE id = ?",
            List.of(999L),
            userMapper()
        );

        assertTrue(result.isEmpty());
    }

    @Test
    void shouldFailWhenQueryOptionalFindsMoreThanOneRow() {
        QueryCardinalityException exception = assertThrows(
            QueryCardinalityException.class,
            () -> executor.queryOptional(
                REPOSITORY,
                "FindUser",
                "SELECT id, name FROM users WHERE active = ? ORDER BY id",
                List.of(true),
                userMapper()
            )
        );

        assertEquals(
            "Query 'FindUser' in UsersRepository returned more than one row; expected at most one",
            exception.getMessage()
        );

        assertNull(exception.getCause());
    }

    @Test
    void shouldReturnAffectedRowCountForExecute() {
        int affected = executor.execute(
            REPOSITORY,
            "UpdateUserName",
            """
                UPDATE users
                SET name = ?
                WHERE id = ?
                """,
            List.of("Alicia", 1L)
        );

        assertEquals(1, affected);

        String name = executor.queryOne(
            REPOSITORY,
            "GetUserName",
            "SELECT name FROM users WHERE id = ?",
            List.of(1L),
            resultSet -> resultSet.getString("name")
        );

        assertEquals("Alicia", name);
    }

    @Test
    void shouldWrapSqlExceptionForExecute() {
        QueryExecutionException exception = assertThrows(
            QueryExecutionException.class,
            () -> executor.execute(
                REPOSITORY,
                "DeleteUsers",
                "DELETE FROM missing_table",
                List.of()
            )
        );

        assertEquals(
            "Failed to execute query 'DeleteUsers' in UsersRepository",
            exception.getMessage()
        );

        assertInstanceOf(SQLException.class, exception.getCause());
    }

    @Test
    void shouldWrapSqlException() {
        QueryExecutionException exception = assertThrows(
            QueryExecutionException.class,
            () -> executor.queryOne(
                REPOSITORY,
                "GetUser",
                "SELECT * FROM missing_table",
                List.of(),
                resultSet -> resultSet.getLong("id")
            )
        );

        assertEquals(
            "Failed to execute query 'GetUser' in UsersRepository",
            exception.getMessage()
        );

        assertInstanceOf(SQLException.class, exception.getCause());
    }

    /**
     * A batch over a DataSource executes its SQL once per argument list, in
     * batch order, reports the count of each one, and is committed.
     */
    @Test
    void shouldReturnPerRowCountsForABatchInsert() {
        int[] counts = executor.executeBatch(
            REPOSITORY,
            "InsertUsers",
            "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
            List.of(
                List.of(4L, "Dora", true),
                List.of(5L, "Eve", false)
            )
        );

        assertArrayEquals(new int[] { 1, 1 }, counts);

        assertEquals(
            List.of(
                new User(4L, "Dora"),
                new User(5L, "Eve")
            ),
            executor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users WHERE id > ? ORDER BY id",
                List.of(3L),
                userMapper()
            )
        );
    }

    /** A row that affects nothing reports its own count of zero. */
    @Test
    void shouldReturnPerRowCountsForABatchUpdate() {
        int[] counts = executor.executeBatch(
            REPOSITORY,
            "RenameUser",
            "UPDATE users SET name = ? WHERE id = ?",
            List.of(
                List.of("Alicia", 1L),
                List.of("Nobody", 999L),
                List.of("Bobby", 2L)
            )
        );

        assertArrayEquals(new int[] { 1, 0, 1 }, counts);

        assertEquals(
            List.of(
                new User(1L, "Alicia"),
                new User(2L, "Bobby"),
                new User(3L, "Charlie")
            ),
            executor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users ORDER BY id",
                List.of(),
                userMapper()
            )
        );
    }

    @Test
    void shouldReturnPerRowCountsForABatchDelete() {
        int[] counts = executor.executeBatch(
            REPOSITORY,
            "DeleteUser",
            "DELETE FROM users WHERE id = ?",
            List.of(
                List.of(1L),
                List.of(999L),
                List.of(3L)
            )
        );

        assertArrayEquals(new int[] { 1, 0, 1 }, counts);

        assertEquals(
            List.of(new User(2L, "Bob")),
            executor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users ORDER BY id",
                List.of(),
                userMapper()
            )
        );
    }

    /**
     * An empty batch executes nothing: it obtains no connection of a
     * DataSource, prepares no statement of a caller-owned connection, and
     * returns an empty array.
     */
    @Test
    void shouldExecuteNothingForAnEmptyBatch() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        assertArrayEquals(
            new int[0],
            dataSourceExecutor.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                List.of()
            )
        );

        assertTrue(tracker.connections.isEmpty());
        assertEquals(List.of(), tracker.calls);

        try (Connection connection = dataSource.getConnection()) {
            JdbcResourceTracker connectionTracker = new JdbcResourceTracker();

            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                connectionTracker.track(Connection.class, connection)
            );

            assertArrayEquals(
                new int[0],
                connectionExecutor.executeBatch(
                    REPOSITORY,
                    "InsertUsers",
                    "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                    List.of()
                )
            );

            assertTrue(connectionTracker.statements.isEmpty());
            assertEquals(List.of(), connectionTracker.calls);
        }
    }

    @Test
    void shouldRejectANullBatch() {
        assertThrows(
            NullPointerException.class,
            () -> executor.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                null
            )
        );
    }

    /**
     * An {@link UntypedText} argument of a batch row is bound as its text
     * without a declared SQL type, exactly as a single execution binds it, and
     * every other argument of that row keeps its untouched {@code setObject}
     * binding.
     */
    @Test
    void shouldBindUntypedTextOfEachBatchRow() throws SQLException {
        BindingRecorder recorder = new BindingRecorder();

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                recorder.track(connection)
            );

            assertArrayEquals(
                new int[] { 1, 1 },
                connectionExecutor.executeBatch(
                    REPOSITORY,
                    "UpdateUserName",
                    "UPDATE users SET name = ? WHERE id = ?",
                    List.of(
                        Arrays.asList(new UntypedText("Alicia"), 1L),
                        Arrays.asList(new UntypedText(null), 2L)
                    )
                )
            );
        }

        assertEquals(
            List.of(
                new BoundParameter(1, "Alicia", Types.OTHER),
                new BoundParameter(2, 1L, null),
                new BoundParameter(1, null, Types.OTHER),
                new BoundParameter(2, 2L, null)
            ),
            recorder.bindings
        );
    }

    /**
     * A {@link SqlArray} argument of a batch row is bound as a server array
     * built on the connection the batch runs on, and a null list of a row is
     * bound as a SQL {@code NULL} array, exactly as a single execution binds
     * either.
     */
    @Test
    void shouldBindSqlArrayOfEachBatchRow() throws SQLException {
        BindingRecorder recorder = new BindingRecorder();

        try (Connection connection = dataSource.getConnection()) {
            createTaggedTable(connection);

            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                recorder.track(connection)
            );

            assertArrayEquals(
                new int[] { 1, 1 },
                connectionExecutor.executeBatch(
                    REPOSITORY,
                    "InsertTagged",
                    "INSERT INTO tagged (id, tags) VALUES (?, ?)",
                    List.of(
                        Arrays.asList(1L, new SqlArray("varchar", Arrays.asList("a", null))),
                        Arrays.asList(2L, new SqlArray("varchar", null))
                    )
                )
            );
        }

        assertEquals(
            List.of(
                new BoundParameter(1, 1L, null),
                new BoundParameter(1, 2L, null)
            ),
            recorder.bindings
        );

        assertEquals(
            List.of(new CreatedArray("varchar", Arrays.asList("a", null))),
            recorder.createdArrays
        );

        assertEquals(List.of(2), recorder.arrayPositions);

        assertEquals(
            List.of(new BoundParameter(2, null, Types.ARRAY)),
            recorder.nullBindings
        );
    }

    /**
     * A failing row of a batch over a DataSource rolls the whole batch back,
     * so no row of it is written. The failure names the query and its
     * repository, carries the driver's {@link BatchUpdateException}, and
     * auto-commit is restored on the connection before it is closed.
     */
    @Test
    void shouldRollBackADataSourceBatchWhoseRowFails() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        QueryExecutionException exception = assertThrows(
            QueryExecutionException.class,
            () -> dataSourceExecutor.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                List.of(
                    List.of(4L, "Dora", true),
                    List.of(1L, "Duplicate", true),
                    List.of(5L, "Eve", true)
                )
            )
        );

        assertEquals(
            "Failed to execute query 'InsertUsers' in UsersRepository",
            exception.getMessage()
        );

        assertInstanceOf(BatchUpdateException.class, exception.getCause());
        assertEquals(0, exception.getSuppressed().length);

        assertTrue(
            executor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users WHERE id > ? ORDER BY id",
                List.of(3L),
                userMapper()
            ).isEmpty()
        );

        assertEquals(
            List.of(
                "getConnection",
                "setAutoCommit(true)",
                "setAutoCommit(false)",
                "rollback",
                "setAutoCommit(true)",
                "close"
            ),
            tracker.calls
        );

        assertEquals(1, tracker.connections.size());
        assertEquals(1, tracker.statements.size());

        tracker.assertAllConnectionsClosed();
        tracker.assertAllStatementsAndResultSetsClosed();
    }

    /**
     * An unchecked failure of a batch over a DataSource, here a null argument
     * list of a row, rolls the whole batch back, so no row of it is written.
     * The failure is rethrown untranslated, and auto-commit is restored on the
     * connection before it is closed.
     */
    @Test
    void shouldReleaseADataSourceConnectionWhenABatchFailsWithAnUncheckedException()
        throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        assertThrows(
            NullPointerException.class,
            () -> dataSourceExecutor.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                Arrays.asList(List.of(4L, "Dora", true), null)
            )
        );

        assertEquals(
            List.of(
                "getConnection",
                "setAutoCommit(true)",
                "setAutoCommit(false)",
                "rollback",
                "setAutoCommit(true)",
                "close"
            ),
            tracker.calls
        );

        assertEquals(1, tracker.connections.size());
        assertEquals(1, tracker.statements.size());

        tracker.assertAllConnectionsClosed();
        tracker.assertAllStatementsAndResultSetsClosed();

        assertTrue(
            executor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users WHERE id > ? ORDER BY id",
                List.of(3L),
                userMapper()
            ).isEmpty()
        );
    }

    /**
     * A connection a DataSource hands out with auto-commit already disabled is
     * in a transaction of its own, so the batch takes part in it and is never
     * committed, rolled back, or reconfigured: closing that connection
     * discards the batch.
     */
    @Test
    void shouldLeaveADataSourceConnectionAlreadyInATransactionUncommitted() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker()
            .handingOutConnectionsInATransaction();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        assertArrayEquals(
            new int[] { 1, 1 },
            dataSourceExecutor.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                List.of(
                    List.of(4L, "Dora", true),
                    List.of(5L, "Eve", false)
                )
            )
        );

        assertEquals(List.of("getConnection", "close"), tracker.calls);

        assertEquals(1, tracker.connections.size());
        assertEquals(1, tracker.statements.size());

        tracker.assertAllConnectionsClosed();
        tracker.assertAllStatementsAndResultSetsClosed();

        assertTrue(
            executor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users WHERE id > ? ORDER BY id",
                List.of(3L),
                userMapper()
            ).isEmpty()
        );
    }

    /**
     * A batch on a caller-owned connection reports its counts and leaves the
     * connection open, uncommitted, and configured as it was, so the
     * application's own rollback discards the batch.
     */
    @Test
    void shouldLeaveCallerOwnedConnectionUnchangedForABatch() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);

            int isolation = connection.getTransactionIsolation();

            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                tracker.track(Connection.class, connection)
            );

            assertArrayEquals(
                new int[] { 1, 1 },
                connectionExecutor.executeBatch(
                    REPOSITORY,
                    "InsertUsers",
                    "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                    List.of(
                        List.of(4L, "Dora", true),
                        List.of(5L, "Eve", false)
                    )
                )
            );

            assertEquals(List.of(), tracker.calls);

            assertEquals(1, tracker.statements.size());
            tracker.assertAllStatementsAndResultSetsClosed();

            assertFalse(connection.isClosed());
            assertFalse(connection.getAutoCommit());
            assertEquals(isolation, connection.getTransactionIsolation());

            connection.rollback();

            assertTrue(
                connectionExecutor.queryMany(
                    REPOSITORY,
                    "ListUsers",
                    "SELECT id, name FROM users WHERE id > ? ORDER BY id",
                    List.of(3L),
                    userMapper()
                ).isEmpty()
            );
        }
    }

    @Test
    void shouldWrapSqlExceptionForExecuteBatch() throws SQLException {
        QueryExecutionException exception = assertThrows(
            QueryExecutionException.class,
            () -> executor.executeBatch(
                REPOSITORY,
                "DeleteUsers",
                "DELETE FROM missing_table WHERE id = ?",
                List.of(List.of(1L))
            )
        );

        assertEquals(
            "Failed to execute query 'DeleteUsers' in UsersRepository",
            exception.getMessage()
        );

        assertInstanceOf(SQLException.class, exception.getCause());

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(connection);

            QueryExecutionException connectionException = assertThrows(
                QueryExecutionException.class,
                () -> connectionExecutor.executeBatch(
                    REPOSITORY,
                    "DeleteUsers",
                    "DELETE FROM missing_table WHERE id = ?",
                    List.of(List.of(1L))
                )
            );

            assertEquals(
                "Failed to execute query 'DeleteUsers' in UsersRepository",
                connectionException.getMessage()
            );

            assertInstanceOf(SQLException.class, connectionException.getCause());

            assertFalse(connection.isClosed());
        }
    }

    @Test
    void shouldQueryThroughCallerOwnedConnection() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(connection);

            User result = connectionExecutor.queryOne(
                REPOSITORY,
                "GetUser",
                """
                    SELECT id, name
                    FROM users
                    WHERE id = ?
                      AND active = ?
                    """,
                List.of(1L, true),
                userMapper()
            );

            assertEquals(new User(1L, "Alice"), result);

            assertTrue(
                connectionExecutor.queryOptional(
                    REPOSITORY,
                    "FindUser",
                    "SELECT id, name FROM users WHERE id = ?",
                    List.of(999L),
                    userMapper()
                ).isEmpty()
            );

            QueryCardinalityException exception = assertThrows(
                QueryCardinalityException.class,
                () -> connectionExecutor.queryOne(
                    REPOSITORY,
                    "GetUser",
                    "SELECT id, name FROM users WHERE id = ?",
                    List.of(999L),
                    userMapper()
                )
            );

            assertEquals(
                "Query 'GetUser' in UsersRepository returned no row; expected exactly one",
                exception.getMessage()
            );

            assertFalse(connection.isClosed());
        }
    }

    @Test
    void shouldQueryManyThroughCallerOwnedConnection() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(connection);

            List<User> results = connectionExecutor.queryMany(
                REPOSITORY,
                "ListUsers",
                """
                    SELECT id, name
                    FROM users
                    WHERE active = ?
                    ORDER BY id
                    """,
                List.of(true),
                userMapper()
            );

            assertEquals(
                List.of(
                    new User(1L, "Alice"),
                    new User(3L, "Charlie")
                ),
                results
            );

            assertTrue(
                connectionExecutor.queryMany(
                    REPOSITORY,
                    "ListUsers",
                    "SELECT id, name FROM users WHERE id = ?",
                    List.of(999L),
                    userMapper()
                ).isEmpty()
            );
        }
    }

    @Test
    void shouldReturnAffectedRowCountForExecuteThroughCallerOwnedConnection() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(connection);

            int affected = connectionExecutor.execute(
                REPOSITORY,
                "RenameActiveUsers",
                """
                    UPDATE users
                    SET name = ?
                    WHERE active = ?
                    """,
                List.of("Renamed", true)
            );

            assertEquals(2, affected);

            assertEquals(
                "Renamed",
                connectionExecutor.queryOne(
                    REPOSITORY,
                    "GetUserName",
                    "SELECT name FROM users WHERE id = ?",
                    List.of(1L),
                    resultSet -> resultSet.getString("name")
                )
            );
        }
    }

    /**
     * Two operations run on the same caller-owned connection inside one
     * application-controlled transaction: the connection stays open, its
     * auto-commit setting and isolation level are unchanged, and the
     * application's rollback discards both operations.
     */
    @Test
    void shouldLeaveCallerOwnedConnectionOpenAndItsTransactionStateUnchanged() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);

            int isolation = connection.getTransactionIsolation();

            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(connection);

            connectionExecutor.execute(
                REPOSITORY,
                "InsertUser",
                "INSERT INTO users (id, name, active) VALUES (?, ?, ?)",
                List.of(4L, "Dora", true)
            );

            connectionExecutor.execute(
                REPOSITORY,
                "UpdateUserName",
                "UPDATE users SET name = ? WHERE id = ?",
                List.of("Alicia", 1L)
            );

            assertEquals(
                List.of(
                    new User(1L, "Alicia"),
                    new User(4L, "Dora")
                ),
                connectionExecutor.queryMany(
                    REPOSITORY,
                    "ListUsers",
                    """
                        SELECT id, name
                        FROM users
                        WHERE id IN (?, ?)
                        ORDER BY id
                        """,
                    List.of(1L, 4L),
                    userMapper()
                )
            );

            assertFalse(connection.isClosed());
            assertFalse(connection.getAutoCommit());
            assertEquals(isolation, connection.getTransactionIsolation());

            connection.rollback();

            assertEquals(
                List.of(new User(1L, "Alice")),
                connectionExecutor.queryMany(
                    REPOSITORY,
                    "ListUsers",
                    """
                        SELECT id, name
                        FROM users
                        WHERE id IN (?, ?)
                        ORDER BY id
                        """,
                    List.of(1L, 4L),
                    userMapper()
                )
            );
        }
    }

    @Test
    void shouldCloseStatementsAndResultSetsOfCallerOwnedConnection() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                tracker.track(Connection.class, connection)
            );

            connectionExecutor.queryOne(
                REPOSITORY,
                "GetUser",
                "SELECT id FROM users WHERE id = ?",
                List.of(1L),
                resultSet -> resultSet.getLong("id")
            );

            connectionExecutor.queryOptional(
                REPOSITORY,
                "FindUser",
                "SELECT id FROM users WHERE id = ?",
                List.of(1L),
                resultSet -> resultSet.getLong("id")
            );

            connectionExecutor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id FROM users",
                List.of(),
                resultSet -> resultSet.getLong("id")
            );

            connectionExecutor.execute(
                REPOSITORY,
                "UpdateUserName",
                "UPDATE users SET name = ? WHERE id = ?",
                List.of("Alicia", 1L)
            );

            assertEquals(4, tracker.statements.size());
            assertEquals(3, tracker.resultSets.size());
            tracker.assertAllStatementsAndResultSetsClosed();

            assertFalse(connection.isClosed());
        }
    }

    @Test
    void shouldCloseStatementWhenExecutionFailsOnCallerOwnedConnection() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                tracker.track(Connection.class, connection)
            );

            QueryExecutionException exception = assertThrows(
                QueryExecutionException.class,
                () -> connectionExecutor.queryOne(
                    REPOSITORY,
                    "GetUser",
                    "SELECT id FROM users WHERE id = ?",
                    List.of(),
                    resultSet -> resultSet.getLong("id")
                )
            );

            assertEquals(
                "Failed to execute query 'GetUser' in UsersRepository",
                exception.getMessage()
            );

            assertInstanceOf(SQLException.class, exception.getCause());

            assertEquals(1, tracker.statements.size());
            tracker.assertAllStatementsAndResultSetsClosed();

            assertFalse(connection.isClosed());
        }
    }

    /**
     * A cardinality failure is raised after the statement has executed, so the
     * statement and its result set are still closed and the caller-owned
     * connection is left open.
     */
    @Test
    void shouldCloseStatementWhenCardinalityFailsOnCallerOwnedConnection() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                tracker.track(Connection.class, connection)
            );

            QueryCardinalityException exception = assertThrows(
                QueryCardinalityException.class,
                () -> connectionExecutor.queryOne(
                    REPOSITORY,
                    "GetUser",
                    "SELECT id FROM users WHERE active = ?",
                    List.of(true),
                    resultSet -> resultSet.getLong("id")
                )
            );

            assertEquals(
                "Query 'GetUser' in UsersRepository returned more than one row; expected exactly one",
                exception.getMessage()
            );

            assertEquals(1, tracker.statements.size());
            assertEquals(1, tracker.resultSets.size());
            tracker.assertAllStatementsAndResultSetsClosed();

            assertFalse(connection.isClosed());
        }
    }

    @Test
    void shouldWrapSqlExceptionForCallerOwnedConnection() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(connection);

            QueryExecutionException queryException = assertThrows(
                QueryExecutionException.class,
                () -> connectionExecutor.queryOne(
                    REPOSITORY,
                    "GetUser",
                    "SELECT * FROM missing_table",
                    List.of(),
                    resultSet -> resultSet.getLong("id")
                )
            );

            assertEquals(
                "Failed to execute query 'GetUser' in UsersRepository",
                queryException.getMessage()
            );

            assertInstanceOf(SQLException.class, queryException.getCause());

            QueryExecutionException executeException = assertThrows(
                QueryExecutionException.class,
                () -> connectionExecutor.execute(
                    REPOSITORY,
                    "DeleteUsers",
                    "DELETE FROM missing_table",
                    List.of()
                )
            );

            assertEquals(
                "Failed to execute query 'DeleteUsers' in UsersRepository",
                executeException.getMessage()
            );

            assertInstanceOf(SQLException.class, executeException.getCause());

            assertFalse(connection.isClosed());
        }
    }

    @Test
    void shouldCloseAcquiredConnectionForEachDataSourceOperation() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        dataSourceExecutor.queryOne(
            REPOSITORY,
            "GetUser",
            "SELECT id FROM users WHERE id = ?",
            List.of(1L),
            resultSet -> resultSet.getLong("id")
        );

        dataSourceExecutor.queryOptional(
            REPOSITORY,
            "FindUser",
            "SELECT id FROM users WHERE id = ?",
            List.of(1L),
            resultSet -> resultSet.getLong("id")
        );

        dataSourceExecutor.queryMany(
            REPOSITORY,
            "ListUsers",
            "SELECT id FROM users",
            List.of(),
            resultSet -> resultSet.getLong("id")
        );

        dataSourceExecutor.execute(
            REPOSITORY,
            "UpdateUserName",
            "UPDATE users SET name = ? WHERE id = ?",
            List.of("Alicia", 1L)
        );

        assertEquals(4, tracker.connections.size());
        assertEquals(4, tracker.statements.size());
        assertEquals(3, tracker.resultSets.size());

        tracker.assertAllConnectionsClosed();
        tracker.assertAllStatementsAndResultSetsClosed();
    }

    @Test
    void shouldCloseAcquiredConnectionWhenDataSourceOperationFails() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        QueryExecutionException exception = assertThrows(
            QueryExecutionException.class,
            () -> dataSourceExecutor.queryOne(
                REPOSITORY,
                "GetUser",
                "SELECT id FROM users WHERE id = ?",
                List.of(),
                resultSet -> resultSet.getLong("id")
            )
        );

        assertEquals(
            "Failed to execute query 'GetUser' in UsersRepository",
            exception.getMessage()
        );

        assertInstanceOf(SQLException.class, exception.getCause());

        assertEquals(1, tracker.connections.size());
        assertEquals(1, tracker.statements.size());

        tracker.assertAllConnectionsClosed();
        tracker.assertAllStatementsAndResultSetsClosed();
    }

    /**
     * A cardinality failure on the DataSource path closes the acquired
     * connection together with the statement and its result set.
     */
    @Test
    void shouldCloseAcquiredConnectionWhenCardinalityFails() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        QueryCardinalityException exception = assertThrows(
            QueryCardinalityException.class,
            () -> dataSourceExecutor.queryOptional(
                REPOSITORY,
                "FindUser",
                "SELECT id FROM users WHERE active = ?",
                List.of(true),
                resultSet -> resultSet.getLong("id")
            )
        );

        assertEquals(
            "Query 'FindUser' in UsersRepository returned more than one row; expected at most one",
            exception.getMessage()
        );

        assertEquals(1, tracker.connections.size());
        assertEquals(1, tracker.statements.size());
        assertEquals(1, tracker.resultSets.size());

        tracker.assertAllConnectionsClosed();
        tracker.assertAllStatementsAndResultSetsClosed();
    }

    /**
     * Every SQLSTATE a failed statement may carry raises its own
     * database-neutral type on a connection the executor obtains per
     * operation, and every operation reports the same type, the same message
     * naming its query, the driver's exception as its cause, and that
     * SQLSTATE.
     */
    @Test
    void shouldRaiseTheMappedExceptionOfEverySqlStateOnADataSourceOperation() {
        for (MappedState state : MAPPED_STATES) {
            SQLException cause = state.failure();

            assertEveryOperationRaises(
                new JdbcQueryExecutor(new FailingStatements(cause).dataSource(dataSource)),
                cause,
                state.type()
            );
        }
    }

    /** The caller-owned connection path maps the same codes the same way. */
    @Test
    void shouldRaiseTheMappedExceptionOfEverySqlStateOnACallerOwnedConnection() throws SQLException {
        for (MappedState state : MAPPED_STATES) {
            SQLException cause = state.failure();

            try (Connection connection = dataSource.getConnection()) {
                assertEveryOperationRaises(
                    new JdbcQueryExecutor(new FailingStatements(cause).connection(connection)),
                    cause,
                    state.type()
                );

                assertFalse(connection.isClosed());
            }
        }
    }

    /**
     * A mapped SQLSTATE carried by a failure to obtain or to close a
     * connection stays a plain {@link QueryExecutionException}: the mapped
     * types name what a statement did, and no statement ran. The code itself
     * stays reachable through {@code sqlState()}.
     */
    @Test
    void shouldKeepAConnectionFailureCarryingAMappedSqlStatePlain() throws SQLException {
        SQLException cause = new SQLException("deadlock detected", "40P01");

        FailingConnections failingToAcquire = new FailingConnections(
            dataSource,
            "getConnection",
            cause
        );

        QueryExecutionException acquireFailure = assertThrows(
            QueryExecutionException.class,
            () -> new JdbcQueryExecutor(failingToAcquire.dataSource()).execute(
                REPOSITORY,
                "DeleteUsers",
                "DELETE FROM users WHERE id = ?",
                List.of(1L)
            )
        );

        assertEquals(QueryExecutionException.class, acquireFailure.getClass());

        assertEquals(
            "Failed to execute query 'DeleteUsers' in UsersRepository",
            acquireFailure.getMessage()
        );

        assertSame(cause, acquireFailure.getCause());
        assertEquals("40P01", acquireFailure.sqlState());

        FailingConnections failingToClose = new FailingConnections(dataSource, "close", cause);

        QueryExecutionException closeFailure = assertThrows(
            QueryExecutionException.class,
            () -> new JdbcQueryExecutor(failingToClose.dataSource()).execute(
                REPOSITORY,
                "DeleteUsers",
                "DELETE FROM users WHERE id = ?",
                List.of(1L)
            )
        );

        assertEquals(QueryExecutionException.class, closeFailure.getClass());

        assertEquals(
            "Failed to execute query 'DeleteUsers' in UsersRepository",
            closeFailure.getMessage()
        );

        assertSame(cause, closeFailure.getCause());
        assertEquals("40P01", closeFailure.sqlState());

        failingToClose.closeDelegates();
    }

    /**
     * The commit of a batch that is its own transaction is mapped like a
     * statement, because PostgreSQL reports a serialization conflict there.
     * The batch is then rolled back, so that restoring auto-commit cannot
     * commit it.
     */
    @Test
    void shouldMapTheFailedCommitOfABatchOnAnAcquiredConnection() throws SQLException {
        SQLException cause = new SQLException("could not serialize access", "40001");

        FailingConnections failingToCommit = new FailingConnections(dataSource, "commit", cause);

        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor batchExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, failingToCommit.dataSource())
        );

        TransactionConflictException failure = assertThrows(
            TransactionConflictException.class,
            () -> batchExecutor.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name) VALUES (?, ?)",
                List.of(List.of(4L, "Dora"), List.of(5L, "Eve"))
            )
        );

        assertEquals(
            "Failed to execute query 'InsertUsers' in UsersRepository",
            failure.getMessage()
        );

        assertSame(cause, failure.getCause());
        assertEquals("40001", failure.sqlState());
        assertEquals(0, failure.getSuppressed().length);

        assertEquals(
            List.of(
                "getConnection",
                "setAutoCommit(true)",
                "setAutoCommit(false)",
                "commit",
                "rollback",
                "setAutoCommit(true)",
                "close"
            ),
            tracker.calls
        );

        assertTrue(
            executor.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users WHERE id > ? ORDER BY id",
                List.of(3L),
                userMapper()
            ).isEmpty()
        );
    }

    /**
     * A connection whose batch cannot be rolled back is aborted before it is
     * closed, and its auto-commit is left alone.
     */
    @Test
    void shouldAbortAnAcquiredConnectionWhoseBatchCannotBeRolledBack() {
        SQLException cause = new SQLException("cannot roll back");

        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor batchExecutor = new JdbcQueryExecutor(
            tracker.track(
                DataSource.class,
                new FailingConnections(dataSource, "rollback", cause).dataSource()
            )
        );

        QueryExecutionException failure = assertThrows(
            QueryExecutionException.class,
            () -> batchExecutor.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name) VALUES (?, ?)",
                List.of(List.of(4L, "Dora"), List.of(4L, "Eve"))
            )
        );

        assertEquals(1, failure.getSuppressed().length);
        assertSame(cause, failure.getSuppressed()[0].getCause());

        assertEquals(
            List.of(
                "getConnection",
                "setAutoCommit(true)",
                "setAutoCommit(false)",
                "rollback",
                "abort",
                "close"
            ),
            tracker.calls
        );
    }

    /**
     * A batch in a transaction a server owns takes part in it, although the
     * connection reports auto-commit mode: the server's rollback discards it.
     */
    @Test
    void shouldLeaveABatchInAServersTransactionToTheServer() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);

            JdbcQueryExecutor serverExecutor = new JdbcQueryExecutor(
                tracker.track(
                    DataSource.class,
                    handingOut(() -> serverConnection(connection))
                )
            );

            assertArrayEquals(
                new int[] { 1, 1 },
                serverExecutor.executeBatch(
                    REPOSITORY,
                    "InsertUsers",
                    "INSERT INTO users (id, name) VALUES (?, ?)",
                    List.of(List.of(4L, "Dora"), List.of(5L, "Eve"))
                )
            );

            assertEquals(
                List.of("getConnection", "setAutoCommit(true)", "close"),
                tracker.calls
            );

            tracker.assertAllStatementsAndResultSetsClosed();

            assertEquals(List.of(4L, 5L), addedUserIds(connection));

            connection.rollback();

            assertEquals(List.of(), addedUserIds(connection));
        }
    }

    /**
     * A batch after an earlier write in a transaction a server owns takes part
     * in it like that write does: the server's rollback discards both.
     */
    @Test
    void shouldLeaveABatchAfterAWriteInAServersTransactionToTheServer() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);

            JdbcQueryExecutor serverExecutor = new JdbcQueryExecutor(
                tracker.track(
                    DataSource.class,
                    handingOut(() -> serverConnection(connection))
                )
            );

            assertEquals(
                1,
                serverExecutor.execute(
                    REPOSITORY,
                    "InsertUser",
                    "INSERT INTO users (id, name) VALUES (?, ?)",
                    List.of(4L, "Dora")
                )
            );

            tracker.calls.clear();

            assertArrayEquals(
                new int[] { 1, 1 },
                serverExecutor.executeBatch(
                    REPOSITORY,
                    "InsertUsers",
                    "INSERT INTO users (id, name) VALUES (?, ?)",
                    List.of(List.of(5L, "Eve"), List.of(6L, "Frank"))
                )
            );

            assertEquals(
                List.of("getConnection", "setAutoCommit(true)", "close"),
                tracker.calls
            );

            tracker.assertAllStatementsAndResultSetsClosed();

            assertEquals(List.of(4L, 5L, 6L), addedUserIds(connection));

            connection.rollback();

            assertEquals(List.of(), addedUserIds(connection));
        }
    }

    /**
     * A failing batch in a transaction a server owns raises its own failure
     * alone, and the rollback is left to the server.
     */
    @Test
    void shouldLeaveTheRollbackOfAFailedBatchInAServersTransactionToTheServer()
        throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);

            JdbcQueryExecutor serverExecutor = new JdbcQueryExecutor(
                tracker.track(
                    DataSource.class,
                    handingOut(() -> serverConnection(connection))
                )
            );

            UniqueViolationException failure = assertThrows(
                UniqueViolationException.class,
                () -> serverExecutor.executeBatch(
                    REPOSITORY,
                    "InsertUsers",
                    "INSERT INTO users (id, name) VALUES (?, ?)",
                    List.of(List.of(4L, "Dora"), List.of(1L, "Duplicate"))
                )
            );

            assertEquals(0, failure.getSuppressed().length);

            assertEquals(
                List.of("getConnection", "setAutoCommit(true)", "close"),
                tracker.calls
            );

            tracker.assertAllStatementsAndResultSetsClosed();
        }
    }

    /**
     * A failure to disable auto-commit for a batch stays a plain
     * {@link QueryExecutionException} whatever its SQLSTATE, because the batch
     * did not run, and the connection is closed.
     */
    @Test
    void shouldNotRunABatchWhoseAutoCommitCannotBeDisabled() throws SQLException {
        SQLException cause = new SQLException("deadlock detected", "40P01");

        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            Connection refusing = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, arguments) -> {
                    if (
                        "setAutoCommit".equals(method.getName())
                            && Boolean.FALSE.equals(arguments[0])
                    ) {
                        throw cause;
                    }

                    return delegate(connection, method, arguments);
                }
            );

            JdbcQueryExecutor batchExecutor = new JdbcQueryExecutor(
                tracker.track(DataSource.class, handingOut(() -> refusing))
            );

            QueryExecutionException failure = assertThrows(
                QueryExecutionException.class,
                () -> batchExecutor.executeBatch(
                    REPOSITORY,
                    "InsertUsers",
                    "INSERT INTO users (id, name) VALUES (?, ?)",
                    List.of(List.of(4L, "Dora"), List.of(5L, "Eve"))
                )
            );

            assertEquals(QueryExecutionException.class, failure.getClass());
            assertSame(cause, failure.getCause());
            assertEquals(0, failure.getSuppressed().length);

            assertEquals(
                List.of(
                    "getConnection",
                    "setAutoCommit(true)",
                    "setAutoCommit(false)",
                    "close"
                ),
                tracker.calls
            );

            tracker.assertAllConnectionsClosed();
            tracker.assertAllStatementsAndResultSetsClosed();
        }

        try (Connection connection = dataSource.getConnection()) {
            assertEquals(List.of(), addedUserIds(connection));
        }
    }

    /**
     * Every violation carries the name the reader reads from the driver's
     * exception, and a reader is asked about nothing else.
     */
    @Test
    void shouldNameTheConstraintOfEveryViolation() {
        for (MappedState state : MAPPED_STATES) {
            SQLException cause = state.failure();
            List<SQLException> read = new ArrayList<>();

            QueryExecutionException failure = failureReadBy(cause, e -> {
                read.add(e);

                return "users_email_key";
            });

            assertEquals(state.type(), failure.getClass());

            if (failure instanceof ConstraintViolationException violation) {
                assertEquals("users_email_key", violation.constraintName());
                assertEquals(List.of(cause), read);
            } else {
                assertEquals(List.of(), read);
            }
        }
    }

    /** A driver may wrap the exception that carries the name. */
    @Test
    void shouldReadTheConstraintNameFromACause() {
        SQLException inner = new SQLException("inner", "23505");
        SQLException outer = new SQLException(
            "outer",
            "23505",
            new IllegalStateException("between", inner)
        );

        ConstraintViolationException failure = assertInstanceOf(
            ConstraintViolationException.class,
            failureReadBy(outer, e -> e == inner ? "users_email_key" : null)
        );

        assertEquals("users_email_key", failure.constraintName());
        assertSame(outer, failure.getCause());
    }

    /** A reader that fails does not hide the violation it was asked about. */
    @Test
    void shouldRaiseTheViolationWhenTheReaderFails() {
        SQLException cause = new SQLException("driver failure", "23505");
        RuntimeException raised = new IllegalStateException("reader failure");

        UniqueViolationException failure = assertInstanceOf(
            UniqueViolationException.class,
            failureReadBy(cause, e -> {
                throw raised;
            })
        );

        assertNull(failure.constraintName());
        assertSame(cause, failure.getCause());
        assertArrayEquals(new Throwable[] { raised }, failure.getSuppressed());
    }

    /** The failure of a statement on an executor with the given reader. */
    private QueryExecutionException failureReadBy(SQLException cause, ConstraintNameReader reader) {
        JdbcQueryExecutor failing = new JdbcQueryExecutor(
            new FailingStatements(cause).dataSource(dataSource),
            reader
        );

        return assertThrows(
            QueryExecutionException.class,
            () -> failing.execute(
                REPOSITORY,
                "DeleteUser",
                "DELETE FROM users WHERE id = ?",
                List.of(1L)
            )
        );
    }

    /**
     * A cardinality failure reports no SQLSTATE, because the statement itself
     * succeeded and the failure carries no {@code SQLException}.
     */
    @Test
    void shouldReportNoSqlStateForACardinalityFailure() {
        QueryCardinalityException failure = assertThrows(
            QueryCardinalityException.class,
            () -> executor.queryOne(
                REPOSITORY,
                "GetUser",
                "SELECT id, name FROM users WHERE id = ?",
                List.of(999L),
                userMapper()
            )
        );

        assertNull(failure.sqlState());
        assertNull(failure.getCause());
    }

    /**
     * An unchecked failure of a row mapper names the query and its repository
     * instead of leaving the executor as it was raised. Every read of a
     * connection the executor obtains per operation reports the same plain
     * {@link QueryExecutionException} with the mapper's own exception as its
     * cause and no SQLSTATE, and the statement, its result set, and the
     * acquired connection are still closed.
     */
    @Test
    void shouldReportAMapperFailureOfADataSourceOperation() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        JdbcQueryExecutor dataSourceExecutor = new JdbcQueryExecutor(
            tracker.track(DataSource.class, dataSource)
        );

        assertEveryReadReportsItsMapperFailure(dataSourceExecutor);

        assertEquals(3, tracker.connections.size());
        assertEquals(3, tracker.statements.size());
        assertEquals(3, tracker.resultSets.size());

        tracker.assertAllConnectionsClosed();
        tracker.assertAllStatementsAndResultSetsClosed();
    }

    /**
     * The caller-owned connection path reports the same failure, closes the
     * statement and its result set, and leaves the connection open.
     */
    @Test
    void shouldReportAMapperFailureOnACallerOwnedConnection() throws SQLException {
        JdbcResourceTracker tracker = new JdbcResourceTracker();

        try (Connection connection = dataSource.getConnection()) {
            JdbcQueryExecutor connectionExecutor = new JdbcQueryExecutor(
                tracker.track(Connection.class, connection)
            );

            assertEveryReadReportsItsMapperFailure(connectionExecutor);

            assertEquals(3, tracker.statements.size());
            assertEquals(3, tracker.resultSets.size());

            tracker.assertAllStatementsAndResultSetsClosed();

            assertFalse(connection.isClosed());
        }
    }

    /**
     * A value the generated API cannot represent, which a generated enum's
     * {@code fromValue} raises while a row is mapped, keeps its
     * {@link UnmappableValueException} type, its type, and its value, names
     * the query and its repository, and carries the original as its cause.
     */
    @Test
    void shouldRethrowAnUnmappableValueOfAMapper() {
        UnmappableValueException raised = new UnmappableValueException(
            "Unknown value for enum type stage_setting: covered",
            "stage_setting",
            "covered",
            null
        );

        UnmappableValueException failure = assertThrows(
            UnmappableValueException.class,
            () -> executor.queryOne(
                REPOSITORY,
                "GetUser",
                SELECT_USER,
                List.of(1L),
                failingMapper(raised)
            )
        );

        assertEquals(UnmappableValueException.class, failure.getClass());

        assertEquals(
            "Failed to execute query 'GetUser' in UsersRepository",
            failure.getMessage()
        );

        assertEquals("stage_setting", failure.type());
        assertEquals("covered", failure.value());
        assertSame(raised, failure.getCause());
        assertNull(failure.sqlState());
    }

    /** An {@link Error} a row mapper raises is rethrown as the same instance. */
    @Test
    void shouldRethrowAnErrorAMapperRaises() {
        MapperError raised = new MapperError();

        assertSame(
            raised,
            assertThrows(
                MapperError.class,
                () -> executor.queryOne(
                    REPOSITORY,
                    "GetUser",
                    SELECT_USER,
                    List.of(1L),
                    resultSet -> {
                        throw raised;
                    }
                )
            )
        );
    }

    /**
     * Runs every read of the given executor with a row mapper that fails with
     * one unchecked exception of its own, and asserts that each one raises a
     * plain {@link QueryExecutionException} naming its query, with that
     * exception as its cause and no SQLSTATE.
     */
    private void assertEveryReadReportsItsMapperFailure(JdbcQueryExecutor target) {
        RuntimeException raised = new IllegalStateException("mapper failure");

        Map<String, Executable> reads = new LinkedHashMap<>();

        reads.put(
            "GetUser",
            () -> target.queryOne(
                REPOSITORY,
                "GetUser",
                SELECT_USER,
                List.of(1L),
                failingMapper(raised)
            )
        );
        reads.put(
            "FindUser",
            () -> target.queryOptional(
                REPOSITORY,
                "FindUser",
                SELECT_USER,
                List.of(1L),
                failingMapper(raised)
            )
        );
        reads.put(
            "ListUsers",
            () -> target.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users ORDER BY id",
                List.of(),
                failingMapper(raised)
            )
        );

        reads.forEach((query, read) -> {
            QueryExecutionException failure = assertThrows(QueryExecutionException.class, read);

            assertEquals(QueryExecutionException.class, failure.getClass(), query);

            assertEquals(
                "Failed to execute query '%s' in UsersRepository".formatted(query),
                failure.getMessage()
            );

            assertSame(raised, failure.getCause());
            assertNull(failure.sqlState());
        });
    }

    /** A row mapper that fails with the given unchecked exception. */
    private RowMapper<User> failingMapper(RuntimeException failure) {
        return resultSet -> {
            throw failure;
        };
    }

    /** An error a row mapper of these tests throws, distinct from an assertion failure. */
    private static final class MapperError extends Error {
    }

    /**
     * Runs every executor operation on an executor whose statements fail, and
     * asserts that each one raises the expected type with its own query's
     * message, the same cause instance, and the SQLSTATE of that cause.
     */
    private void assertEveryOperationRaises(
        JdbcQueryExecutor failing,
        SQLException cause,
        Class<? extends QueryExecutionException> type
    ) {
        Map<String, Executable> operations = new LinkedHashMap<>();

        operations.put(
            "GetUser",
            () -> failing.queryOne(REPOSITORY, "GetUser", SELECT_USER, List.of(1L), userMapper())
        );
        operations.put(
            "FindUser",
            () -> failing.queryOptional(
                REPOSITORY,
                "FindUser",
                SELECT_USER,
                List.of(1L),
                userMapper()
            )
        );
        operations.put(
            "ListUsers",
            () -> failing.queryMany(
                REPOSITORY,
                "ListUsers",
                "SELECT id, name FROM users ORDER BY id",
                List.of(),
                userMapper()
            )
        );
        operations.put(
            "DeleteUser",
            () -> failing.execute(
                REPOSITORY,
                "DeleteUser",
                "DELETE FROM users WHERE id = ?",
                List.of(1L)
            )
        );
        operations.put(
            "InsertUsers",
            () -> failing.executeBatch(
                REPOSITORY,
                "InsertUsers",
                "INSERT INTO users (id, name) VALUES (?, ?)",
                List.of(List.of(4L, "Dora"))
            )
        );

        operations.forEach((query, operation) -> {
            QueryExecutionException failure = assertThrows(
                QueryExecutionException.class,
                operation
            );

            assertEquals(type, failure.getClass(), query);

            assertEquals(
                "Failed to execute query '%s' in UsersRepository".formatted(query),
                failure.getMessage()
            );

            assertSame(cause, failure.getCause());
            assertEquals(cause.getSQLState(), failure.sqlState());
        });
    }

    private RowMapper<User> userMapper() {
        return resultSet -> new User(
            resultSet.getLong("id"),
            resultSet.getString("name")
        );
    }

    private record User(
        long id,
        String name
    ) {
    }

    /**
     * One SQLSTATE a driver may report and the exception type the executor
     * must raise for it. A {@code null} state is the failure of a driver that
     * reported none.
     */
    private record MappedState(
        String sqlState,
        Class<? extends QueryExecutionException> type
    ) {

        /** The driver failure this state arrives as. */
        private SQLException failure() {
            return new SQLException("driver failure", sqlState);
        }
    }

    /**
     * A DataSource and a caller-owned connection whose prepared statements
     * fail every execution with one given {@link SQLException}, so one
     * SQLSTATE can be driven through every operation of both construction
     * paths. Every other call reaches H2, so the executor prepares, binds, and
     * closes against a real driver around the failure.
     */
    private static final class FailingStatements {

        /** The statement calls through which an operation executes its SQL. */
        private static final List<String> EXECUTIONS = List.of(
            "executeQuery",
            "executeUpdate",
            "executeBatch"
        );

        private final SQLException failure;

        private FailingStatements(SQLException failure) {
            this.failure = failure;
        }

        private DataSource dataSource(DataSource target) {
            return (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { DataSource.class },
                (proxy, method, arguments) -> {
                    Object result = delegate(target, method, arguments);

                    return result instanceof Connection acquired ? connection(acquired) : result;
                }
            );
        }

        private Connection connection(Connection target) {
            return (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, arguments) -> {
                    Object result = delegate(target, method, arguments);

                    return result instanceof PreparedStatement prepared
                        ? statement(prepared)
                        : result;
                }
            );
        }

        private PreparedStatement statement(PreparedStatement target) {
            return (PreparedStatement) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, arguments) -> {
                    if (EXECUTIONS.contains(method.getName())) {
                        throw failure;
                    }

                    return delegate(target, method, arguments);
                }
            );
        }
    }

    /**
     * A DataSource whose one named JDBC call fails with one given
     * {@link SQLException}: either its own {@code getConnection} or that call
     * on every connection it hands out. Every other call reaches H2, so the
     * delegate connection of a failing {@code close} is released by
     * {@link #closeDelegates()} instead.
     */
    private static final class FailingConnections {

        private final DataSource target;

        private final String failingCall;

        private final SQLException failure;

        private final List<Connection> acquired = new ArrayList<>();

        private FailingConnections(DataSource target, String failingCall, SQLException failure) {
            this.target = target;
            this.failingCall = failingCall;
            this.failure = failure;
        }

        private DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { DataSource.class },
                (proxy, method, arguments) -> {
                    if (failingCall.equals(method.getName())) {
                        throw failure;
                    }

                    Object result = delegate(target, method, arguments);

                    if (result instanceof Connection connection) {
                        acquired.add(connection);

                        return track(connection);
                    }

                    return result;
                }
            );
        }

        private Connection track(Connection connection) {
            return (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, arguments) -> {
                    if (failingCall.equals(method.getName())) {
                        throw failure;
                    }

                    return delegate(connection, method, arguments);
                }
            );
        }

        /** Closes the delegate connections a failing {@code close} left open. */
        private void closeDelegates() throws SQLException {
            for (Connection connection : acquired) {
                connection.close();
            }
        }
    }

    /** The ids the given connection reads beyond the users of the set-up. */
    private List<Long> addedUserIds(Connection connection) {
        return new JdbcQueryExecutor(connection).queryMany(
            REPOSITORY,
            "ListAddedUserIds",
            "SELECT id FROM users WHERE id > ? ORDER BY id",
            List.of(3L),
            resultSet -> resultSet.getLong(1)
        );
    }

    /** A DataSource that hands out the connections of the given supplier. */
    private static DataSource handingOut(Supplier<Connection> connections) {
        return (DataSource) Proxy.newProxyInstance(
            JdbcQueryExecutorTest.class.getClassLoader(),
            new Class<?>[] { DataSource.class },
            (proxy, method, arguments) -> {
                if ("getConnection".equals(method.getName())) {
                    return connections.get();
                }

                throw new UnsupportedOperationException(method.getName());
            }
        );
    }

    /**
     * A handle on the connection of a transaction a server owns, as Open
     * Liberty hands it out: it always reports auto-commit mode, joins the
     * transaction at its first {@code prepareStatement}, refuses every
     * transaction call from then on, and leaves the connection open when it is
     * closed. Before it has joined, a commit or a rollback reaches the
     * connection, and a change of auto-commit is accepted.
     */
    private static Connection serverConnection(Connection target) {
        AtomicBoolean joined = new AtomicBoolean();

        return (Connection) Proxy.newProxyInstance(
            JdbcQueryExecutorTest.class.getClassLoader(),
            new Class<?>[] { Connection.class },
            (proxy, method, arguments) -> {
                switch (method.getName()) {
                    case "getAutoCommit" -> {
                        return true;
                    }
                    case "close" -> {
                        return null;
                    }
                    case "commit", "rollback", "setAutoCommit" -> {
                        if (joined.get()) {
                            throw new SQLException("the server owns the transaction");
                        }

                        if ("setAutoCommit".equals(method.getName())) {
                            return null;
                        }
                    }
                    case "prepareStatement" -> joined.set(true);
                    default -> {
                    }
                }

                return delegate(target, method, arguments);
            }
        );
    }

    /** Calls one method on a proxy's delegate, unwrapping its own failure. */
    private static Object delegate(
        Object target,
        Method method,
        Object[] arguments
    ) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /**
     * One {@code PreparedStatement.setObject} call an executor made, with the
     * SQL type it declared or {@code null} when it declared none.
     */
    private record BoundParameter(
        int position,
        Object value,
        Integer sqlType
    ) {
    }

    /**
     * One {@code Connection.createArrayOf} call an executor made, with the
     * element type name it named and the elements it passed.
     */
    private record CreatedArray(
        String typeName,
        List<Object> elements
    ) {
    }

    /**
     * Records the parameter bindings an executor made, in call order. A tracked
     * connection is returned as a dynamic proxy that delegates every call and
     * records the {@code setObject} calls of the prepared statements it hands
     * out.
     */
    private static final class BindingRecorder {

        private final List<BoundParameter> bindings = new ArrayList<>();

        private final List<CreatedArray> createdArrays = new ArrayList<>();

        private final List<Integer> arrayPositions = new ArrayList<>();

        private final List<BoundParameter> nullBindings = new ArrayList<>();

        private Connection track(Connection connection) {
            return (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, arguments) -> {
                    if ("createArrayOf".equals(method.getName())) {
                        createdArrays.add(
                            new CreatedArray(
                                (String) arguments[0],
                                Arrays.asList((Object[]) arguments[1])
                            )
                        );
                    }

                    Object result = invoke(connection, method, arguments);

                    if (result instanceof PreparedStatement statement) {
                        return trackStatement(statement);
                    }

                    return result;
                }
            );
        }

        private PreparedStatement trackStatement(PreparedStatement statement) {
            return (PreparedStatement) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, arguments) -> {
                    if ("setObject".equals(method.getName())) {
                        bindings.add(
                            new BoundParameter(
                                (Integer) arguments[0],
                                arguments[1],
                                arguments.length > 2
                                    ? (Integer) arguments[2]
                                    : null
                            )
                        );
                    }

                    if ("setArray".equals(method.getName())) {
                        arrayPositions.add((Integer) arguments[0]);
                    }

                    if ("setNull".equals(method.getName())) {
                        nullBindings.add(
                            new BoundParameter(
                                (Integer) arguments[0],
                                null,
                                (Integer) arguments[1]
                            )
                        );
                    }

                    return invoke(statement, method, arguments);
                }
            );
        }

        private Object invoke(Object delegate, Method method, Object[] arguments) throws Throwable {
            try {
                return method.invoke(delegate, arguments);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    /**
     * Records the JDBC resources an executor opened, so a test can assert which
     * of them were closed. A tracked object is returned as a dynamic proxy that
     * delegates every call and tracks the connections, prepared statements, and
     * result sets it hands out.
     */
    private static final class JdbcResourceTracker {

        /** The calls of an executor that are recorded, in call order. */
        private static final List<String> RECORDED = List.of(
            "setAutoCommit",
            "commit",
            "rollback",
            "abort",
            "close"
        );

        private final List<Connection> connections = new ArrayList<>();

        private final List<PreparedStatement> statements = new ArrayList<>();

        private final List<ResultSet> resultSets = new ArrayList<>();

        private final List<String> calls = new ArrayList<>();

        private boolean autoCommitAlreadyDisabled;

        /**
         * Hands out connections whose auto-commit is already disabled, without
         * recording that preparation as a call of the executor.
         */
        private JdbcResourceTracker handingOutConnectionsInATransaction() {
            autoCommitAlreadyDisabled = true;

            return this;
        }

        private <T> T track(Class<T> type, Object delegate) {
            return type.cast(
                Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] { type },
                    (proxy, method, arguments) -> {
                        recordCall(type, method, arguments);

                        return record(invoke(delegate, method, arguments));
                    }
                )
            );
        }

        /**
         * Records the connections an executor obtained from a tracked
         * DataSource and the transaction calls it made on a connection, so a
         * test can assert the transaction handling of an operation. A call on
         * a tracked statement or result set is not a call of either kind.
         */
        private void recordCall(Class<?> type, Method method, Object[] arguments) {
            if (type == DataSource.class && "getConnection".equals(method.getName())) {
                calls.add("getConnection");
            }

            if (type != Connection.class || !RECORDED.contains(method.getName())) {
                return;
            }

            calls.add(
                "setAutoCommit".equals(method.getName())
                    ? "setAutoCommit(%s)".formatted(arguments[0])
                    : method.getName()
            );
        }

        private Object record(Object result) throws SQLException {
            if (result instanceof Connection connection) {
                connections.add(connection);

                if (autoCommitAlreadyDisabled) {
                    connection.setAutoCommit(false);
                }

                return track(Connection.class, connection);
            }

            if (result instanceof PreparedStatement statement) {
                statements.add(statement);

                return track(PreparedStatement.class, statement);
            }

            if (result instanceof ResultSet resultSet) {
                resultSets.add(resultSet);

                return track(ResultSet.class, resultSet);
            }

            return result;
        }

        private Object invoke(Object delegate, Method method, Object[] arguments) throws Throwable {
            try {
                return method.invoke(delegate, arguments);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        private void assertAllConnectionsClosed() throws SQLException {
            for (Connection connection : connections) {
                assertTrue(connection.isClosed());
            }
        }

        private void assertAllStatementsAndResultSetsClosed() throws SQLException {
            for (PreparedStatement statement : statements) {
                assertTrue(statement.isClosed());
            }

            for (ResultSet resultSet : resultSets) {
                assertTrue(resultSet.isClosed());
            }
        }
    }
}
