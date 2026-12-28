package org.sqlcj.compiler;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.postgresql.ds.PGSimpleDataSource;
import org.postgresql.util.PSQLException;
import org.sqlcj.runtime.ConstraintNameReader;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.exception.CheckViolationException;
import org.sqlcj.runtime.exception.ConstraintViolationException;
import org.sqlcj.runtime.exception.ForeignKeyViolationException;
import org.sqlcj.runtime.exception.NotNullViolationException;
import org.sqlcj.runtime.exception.UniqueViolationException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Proves the constraint name the runtime reports for the violations PostgreSQL
 * raises, read by the reader the documentation shows.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class ConstraintNameIntegrationTest {

    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    private static final String REPOSITORY = "UserRepository";

    private static final String QUERY = "CreateUser";

    private static final String INSERT = """
        INSERT INTO users (id, email, username, age, inviter_id, position)
        VALUES (?, ?, ?, ?, ?, ?)
        """;

    private static final ConstraintNameReader READER = e -> e instanceof PSQLException p
        && p.getServerErrorMessage() != null
            ? p.getServerErrorMessage().getConstraint()
            : null;

    private static PostgreSQLContainer<?> postgres;

    private static PGSimpleDataSource dataSource;

    private final QueryExecutor executor = new JdbcQueryExecutor(dataSource, READER);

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
    static void createSchema() throws Exception {
        postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

        postgres.start();

        dataSource = new PGSimpleDataSource();

        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());

        execute("""
            CREATE TABLE users
            (
                id         BIGINT PRIMARY KEY,
                email      TEXT NOT NULL UNIQUE,
                username   TEXT NOT NULL UNIQUE,
                age        INTEGER CHECK (age > 0),
                inviter_id BIGINT REFERENCES users (id),
                position   INTEGER UNIQUE DEFERRABLE INITIALLY DEFERRED
            )
            """);
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void storeAda() throws Exception {
        execute("TRUNCATE users");

        insert(executor, user(1L, "ada@example.com", "ada", 36, null, 1));
    }

    @Test
    void shouldTellTwoUniqueConstraintsOfOneTableApart() {
        assertViolation(
            UniqueViolationException.class,
            "users_email_key",
            user(2L, "ada@example.com", "grace", 36, null, 2)
        );
        assertViolation(
            UniqueViolationException.class,
            "users_username_key",
            user(2L, "grace@example.com", "ada", 36, null, 2)
        );
        assertViolation(
            UniqueViolationException.class,
            "users_pkey",
            user(1L, "grace@example.com", "grace", 36, null, 2)
        );
    }

    @Test
    void shouldNameAForeignKey() {
        assertViolation(
            ForeignKeyViolationException.class,
            "users_inviter_id_fkey",
            user(2L, "grace@example.com", "grace", 36, 404L, 2)
        );
    }

    @Test
    void shouldNameACheck() {
        assertViolation(
            CheckViolationException.class,
            "users_age_check",
            user(2L, "grace@example.com", "grace", -1, null, 2)
        );
    }

    /** PostgreSQL reports the column of a missing value and no constraint. */
    @Test
    void shouldNameNoConstraintForAMissingValue() {
        assertViolation(
            NotNullViolationException.class,
            null,
            user(2L, null, "grace", 36, null, 2)
        );
    }

    /** The driver wraps the exception that carries the name for a batch. */
    @Test
    void shouldNameTheConstraintOfABatch() {
        UniqueViolationException failure = assertThrows(
            UniqueViolationException.class,
            () -> executor.executeBatch(
                REPOSITORY,
                QUERY,
                INSERT,
                List.of(
                    user(2L, "grace@example.com", "grace", 36, null, 2),
                    user(3L, "alan@example.com", "ada", 36, null, 3)
                )
            )
        );

        assertEquals("users_username_key", failure.constraintName());
        assertMessage(failure);
    }

    /** A deferred constraint fails at the commit of the batch's transaction. */
    @Test
    void shouldNameADeferredConstraintOfABatch() {
        UniqueViolationException failure = assertThrows(
            UniqueViolationException.class,
            () -> executor.executeBatch(
                REPOSITORY,
                QUERY,
                INSERT,
                List.of(user(2L, "grace@example.com", "grace", 36, null, 1))
            )
        );

        assertEquals("users_position_key", failure.constraintName());
        assertMessage(failure);
    }

    @Test
    void shouldNameTheConstraintOnACallerOwnedConnection() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            UniqueViolationException failure = assertThrows(
                UniqueViolationException.class,
                () -> insert(
                    new JdbcQueryExecutor(connection, READER),
                    user(2L, "ada@example.com", "grace", 36, null, 2)
                )
            );

            assertEquals("users_email_key", failure.constraintName());
        }
    }

    @Test
    void shouldNameNoConstraintWithoutAReader() {
        UniqueViolationException failure = assertThrows(
            UniqueViolationException.class,
            () -> insert(
                new JdbcQueryExecutor(dataSource),
                user(2L, "ada@example.com", "grace", 36, null, 2)
            )
        );

        assertNull(failure.constraintName());
    }

    private void assertViolation(
        Class<? extends ConstraintViolationException> type,
        String constraintName,
        List<Object> user
    ) {
        ConstraintViolationException failure = assertThrows(type, () -> insert(executor, user));

        assertEquals(constraintName, failure.constraintName());
        assertMessage(failure);
    }

    /** The message is the runtime's own, so it repeats no value of the row. */
    private static void assertMessage(ConstraintViolationException failure) {
        assertEquals("Failed to execute query 'CreateUser' in UserRepository", failure.getMessage());
    }

    private static void insert(QueryExecutor target, List<Object> user) {
        target.execute(REPOSITORY, QUERY, INSERT, user);
    }

    private static List<Object> user(
        long id,
        String email,
        String username,
        int age,
        Long inviterId,
        int position
    ) {
        return Arrays.asList(id, email, username, age, inviterId, position);
    }

    private static void execute(String sql) throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()
        ) {
            statement.execute(sql);
        }
    }
}
