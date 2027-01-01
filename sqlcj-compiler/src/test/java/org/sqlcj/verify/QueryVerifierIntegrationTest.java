package org.sqlcj.verify;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.TestPostgres;
import org.sqlcj.compiler.CompilationException;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Proves the comparison of analyzed queries with a migrated PostgreSQL 16: what
 * it reports, what it accepts, and that it changes nothing.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class QueryVerifierIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    private static final String SCHEMA = """
        CREATE TYPE Mood AS ENUM ('happy', 'sad');
        CREATE TYPE "User Role" AS ENUM ('admin', 'member');
        CREATE DOMAIN short_text AS VARCHAR(100);
        CREATE DOMAIN email AS short_text;
        CREATE TABLE users
        (
            id     SERIAL PRIMARY KEY,
            name   TEXT NOT NULL,
            nick   VARCHAR(20),
            code   CHAR(2),
            email  email,
            mood   Mood,
            role   "User Role",
            moods  Mood[],
            scores INTEGER[],
            labels VARCHAR[],
            visits BIGINT NOT NULL DEFAULT 0
        );
        CREATE TABLE orders
        (
            id      BIGSERIAL PRIMARY KEY,
            user_id INTEGER NOT NULL REFERENCES users (id),
            total   NUMERIC(10, 2)
        );
        CREATE TABLE remarks
        (
            id      BIGINT PRIMARY KEY,
            note    TEXT,
            body    JSONB,
            address INET,
            network CIDR,
            hosts   INET[],
            labels  TEXT[]
        );
        """;

    private static PostgreSQLContainer<?> postgres;

    @TempDir
    Path directory;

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
    static void migrate() throws SQLException {
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();

        execute(SCHEMA);
        execute("INSERT INTO users (name) VALUES ('a'), ('b')");

        // Other types under the names of the modeled ones, which no search_path
        // reaches.
        execute("""
            CREATE SCHEMA "Billing App";
            CREATE TYPE "Billing App".mood AS ENUM ('paid');
            CREATE DOMAIN "Billing App".email AS BIGINT;
            CREATE TABLE "Billing App".users (
                id BIGSERIAL PRIMARY KEY, email "Billing App".email, mood "Billing App".mood
            );
            """);
    }

    @AfterAll
    static void stop() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void shouldReportWhatPostgresRejects() throws Exception {
        assertEquals(
            List.of(
                at("queries.sql", 1, "UnknownFunction")
                    + "PostgreSQL rejects it: function lowre(text) does not exist",
                at("queries.sql", 3, "TextWithNumber")
                    + "PostgreSQL rejects it: operator does not exist: text = integer",
                at("queries.sql", 5, "Ungrouped")
                    + "PostgreSQL rejects it: column \"users.name\" must appear in the GROUP BY clause"
                    + " or be used in an aggregate function"
            ),
            verify(
                SCHEMA,
                """
                    -- name: UnknownFunction :many
                    SELECT * FROM users WHERE lowre(name) = 'x';
                    -- name: TextWithNumber :many
                    SELECT * FROM users WHERE name = 5;
                    -- name: Ungrouped :many
                    SELECT name, count(*) FROM users;
                    -- name: Fine :many
                    SELECT name FROM users;
                    """
            )
        );
    }

    /** One run reports every query of every entry, in their order. */
    @Test
    void shouldReportTheTypesASchemaSourceStatesWrongly() throws Exception {
        write(
            "wrong.sql", SCHEMA.replace("visits BIGINT", "visits INTEGER").replace("scores INTEGER[]", "scores TEXT")
        );
        write("right.sql", SCHEMA);
        write("wrong-queries.sql", """
            -- name: Read :many
            SELECT visits, scores FROM users;

            -- name: Find :many
            SELECT name FROM users WHERE visits = :visits OR visits > :visits;

            -- name: Page :many
            SELECT id FROM users WHERE visits > :visits LIMIT :size;

            -- name: Embedded :many
            SELECT u.*, o.* FROM users u JOIN orders o ON o.user_id = u.id;
            """);
        write("right-queries.sql", """
            -- name: Broken :many
            SELECT lowre(name)::text AS lowered FROM users;
            """);

        assertEquals(
            List.of(
                at("wrong-queries.sql", 1, "Read")
                    + "result column 'visits' is int4 in sqlcj, but int8 in PostgreSQL",
                at("wrong-queries.sql", 1, "Read")
                    + "result column 'scores' is text in sqlcj, but int4[] in PostgreSQL",
                at("wrong-queries.sql", 4, "Find")
                    + "parameter :visits is int4 in sqlcj, but int8 in PostgreSQL",
                at("wrong-queries.sql", 7, "Page")
                    + "parameter :visits is int4 in sqlcj, but int8 in PostgreSQL",
                at("wrong-queries.sql", 10, "Embedded")
                    + "result column 'u.scores' is text in sqlcj, but int4[] in PostgreSQL",
                at("wrong-queries.sql", 10, "Embedded")
                    + "result column 'u.visits' is int4 in sqlcj, but int8 in PostgreSQL",
                at("right-queries.sql", 1, "Broken")
                    + "PostgreSQL rejects it: function lowre(text) does not exist"
            ),
            verify(
                new SqlConfig("Wrong", path("wrong.sql"), path("wrong-queries.sql")),
                new SqlConfig("Right", path("right.sql"), path("right-queries.sql"))
            )
        );
    }

    @Test
    void shouldAcceptEveryTypeThatAgrees() throws Exception {
        assertEquals(
            List.of(),
            verify(
                SCHEMA,
                """
                    -- name: Everything :many
                    SELECT * FROM users ORDER BY id LIMIT $1 OFFSET $2;
                    -- name: Characters :many
                    SELECT id FROM users WHERE name = :name AND nick = :name AND code = :name AND nick = ANY(:nicks);
                    -- name: Domain :many
                    SELECT email, array_agg(email) AS emails FROM users WHERE email = :email GROUP BY email;
                    -- name: Enums :many
                    SELECT mood, role, moods FROM users WHERE mood = :mood AND role = :role AND moods = :moods;
                    -- name: Arrays :many
                    SELECT scores, labels FROM users WHERE scores = :scores AND id = ANY(:ids);
                    -- name: Embedded :many
                    SELECT u.*, o.* FROM users u JOIN orders o ON o.user_id = u.id;
                    -- name: Create :one
                    INSERT INTO users (name, email, mood, labels) VALUES ($1, $2, $3, $4) RETURNING *;
                    -- name: Rename :exec
                    UPDATE users SET name = $1, email = $2 WHERE id = $3;
                    """
            )
        );
    }

    /**
     * Each use of a parameter is compared as the type it has there, so a real
     * difference at the second use is still reported.
     */
    @Test
    void shouldCompareEachUseOfAParameter() throws Exception {
        String queries = """
            -- name: Clear :exec
            UPDATE remarks SET body = (CASE WHEN :body::text <> '' THEN :body::jsonb ELSE body END) WHERE id = :id;
            -- name: NoteFirst :many
            SELECT id FROM remarks WHERE note = :value OR body = :value;
            -- name: BodyFirst :many
            SELECT id FROM remarks WHERE body = :value OR note = :value;
            -- name: Lists :many
            SELECT id FROM remarks WHERE note = ANY(:values) OR address = ANY(:values);
            -- name: Assigned :exec
            UPDATE remarks SET hosts = :hosts, labels = :hosts WHERE id = :id;
            -- name: Networks :many
            SELECT id FROM remarks WHERE network = :network OR network = ANY(:networks);
            """;

        assertEquals(List.of(), verify(SCHEMA, queries));
        assertEquals(
            List.of(
                at("queries.sql", 3, "NoteFirst") + "parameter :value is text in sqlcj, but jsonb in PostgreSQL",
                at("queries.sql", 5, "BodyFirst") + "parameter :value is text in sqlcj, but jsonb in PostgreSQL"
            ),
            verify(SCHEMA.replace("body    JSONB", "body    TEXT"), queries.replace("ELSE body", "ELSE NULL"))
        );
    }

    /** The connection's own search_path stays in effect behind the namespace. */
    @Test
    void shouldLookUpANamespaceFirst() throws Exception {
        write("schema.sql", SCHEMA);
        write("queries.sql", """
            -- name: List :many
            SELECT id, email, mood FROM users;
            """);
        write("billing.sql", """
            CREATE TYPE mood AS ENUM ('paid');
            CREATE DOMAIN email AS BIGINT;
            CREATE TABLE users (id BIGSERIAL PRIMARY KEY, email email, mood mood);
            """);

        SqlConfig outside = new SqlConfig("Users", path("schema.sql"), path("queries.sql"));
        List<String> billing = List.of(path("billing.sql"));

        assertEquals(
            List.of(),
            verify(outside, new SqlConfig("Billing", billing, path("queries.sql"), "Billing App"), outside)
        );

        assertEquals(
            List.of(
                at("queries.sql", 1, "List") + "result column 'id' is int8 in sqlcj, but int4 in PostgreSQL",
                at("queries.sql", 1, "List") + "result column 'email' is int8 in sqlcj, but varchar in PostgreSQL"
            ),
            verify(new SqlConfig("Billing", billing, path("queries.sql")))
        );
    }

    /**
     * The second run's URL asks the driver for the simple protocol, in which it
     * would execute a statement instead of describing it.
     */
    @Test
    void shouldChangeNothing() throws Exception {
        write("schema.sql", SCHEMA);
        write("queries.sql", """
            -- name: Create :one
            INSERT INTO users (name) VALUES ($1) RETURNING id;
            -- name: Seeded :exec
            INSERT INTO users (name) VALUES ('c');
            -- name: Next :one
            SELECT nextval('users_id_seq') AS next;
            -- name: Clear :exec
            DELETE FROM users;
            """);

        String before = dump();
        SqlConfig entry = new SqlConfig("Users", path("schema.sql"), path("queries.sql"));

        assertEquals(List.of(), verify(entry));
        assertEquals(List.of(), verify(postgres.getJdbcUrl() + "&preferQueryMode=simple&readOnlyMode=ignore", entry));
        assertEquals(before, dump());
    }

    @Test
    void shouldReportARefusedConnection() throws Exception {
        write("schema.sql", SCHEMA);
        write("queries.sql", "-- name: List :many\nSELECT id FROM users;\n");

        List<String> diagnostics = verify(
            new ConnectionSettings(postgres.getJdbcUrl(), postgres.getUsername(), "wrong-password"),
            new SqlConfig("Users", path("schema.sql"), path("queries.sql"))
        );

        assertEquals(1, diagnostics.size());
        assertEquals(
            "The database connection failed: password authentication failed for user \"test\"",
            diagnostics.get(0)
        );
        assertFalse(diagnostics.get(0).contains("wrong-password"));
    }

    private List<String> verify(String schema, String queries) throws IOException {
        write("schema.sql", schema);
        write("queries.sql", queries);

        return verify(new SqlConfig("Users", path("schema.sql"), path("queries.sql")));
    }

    private List<String> verify(SqlConfig... entries) {
        return verify(postgres.getJdbcUrl(), entries);
    }

    private List<String> verify(String url, SqlConfig... entries) {
        return verify(new ConnectionSettings(url, postgres.getUsername(), postgres.getPassword()), entries);
    }

    /** The diagnostics of one run, and none for a clean one. */
    private List<String> verify(ConnectionSettings settings, SqlConfig... entries) {
        Config config = new Config(List.of(entries), new JavaConfig("com.x", path("generated")));

        try {
            new QueryVerifier().verify(
                new SqlcjCompiler().analyze(config, directory.resolve("sqlcj.yaml")),
                settings
            );

            return List.of();
        } catch (CompilationException e) {
            return e.diagnostics();
        } finally {
            assertFalse(Files.exists(directory.resolve("generated")));
        }
    }

    private String at(String file, int line, String query) {
        return "%s:%d: Invalid query '%s': ".formatted(path(file), line, query);
    }

    private String path(String name) {
        return directory.resolve(name).toString();
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(directory.resolve(name), content);
    }

    /** The schema, the rows, and the sequence values of the database. */
    private static String dump() throws IOException, InterruptedException {
        var result = postgres.execInContainer(
            "pg_dump",
            "--username",
            postgres.getUsername(),
            postgres.getDatabaseName()
        );

        assertEquals(0, result.getExitCode(), result.getStderr());

        // PostgreSQL's security releases write a random key into each dump.
        return result.getStdout().replaceAll("(?m)^\\\\(un)?restrict .*$", "");
    }

    private static void execute(String sql) throws SQLException {
        try (
            Connection connection = postgres.createConnection(""); Statement statement = connection.createStatement()
        ) {
            statement.execute(sql);
        }
    }
}
