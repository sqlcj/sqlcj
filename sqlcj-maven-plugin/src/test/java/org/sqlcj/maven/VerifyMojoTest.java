package org.sqlcj.maven;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the {@code verify} goal in an isolated project directory, with the
 * mojo constructed directly over a project, an environment, and a capturing
 * log.
 */
class VerifyMojoTest {

    /** Turns an unavailable Docker into a failure, as in continuous integration. */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    /** The database image, which {@code -Dsqlcj.test.postgresVersion} moves to another version. */
    private static final DockerImageName POSTGRES = DockerImageName.parse(
        "postgres:" + Integer.getInteger("sqlcj.test.postgresVersion", 16) + "-alpine"
    );

    private static final String SCHEMA = "CREATE TABLE users (id BIGINT NOT NULL, name TEXT);\n";

    /** A port that nothing listens on. */
    private static final String UNREACHABLE = "jdbc:postgresql://localhost:1/app";

    @TempDir
    Path directory;

    private final CapturingLog log = new CapturingLog();

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean(REQUIRE_DOCKER_PROPERTY)) {
            throw new IllegalStateException(
                "Docker is unavailable, but " + REQUIRE_DOCKER_PROPERTY + " requires these tests to run."
            );
        }

        return available;
    }

    @BeforeEach
    void writeProject() throws IOException {
        write("sqlcj.yaml", """
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);
        write("schema.sql", SCHEMA);
        write("queries.sql", "-- name: ListUsers :many\nSELECT * FROM users;\n");
    }

    @Test
    void shouldNameTheVariableOfAMissingUrl() {
        List<String> errors = diagnostics(mojo(null, null, Map.of()));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).startsWith("sqlcj: No database URL is given; "), errors.toString());
        assertTrue(errors.get(0).contains("SQLCJ_DATABASE_URL"), errors.toString());
    }

    @Test
    void shouldRefuseAPasswordInTheUrlWithoutShowingIt() {
        List<String> errors = diagnostics(mojo(UNREACHABLE + "?password=hunter2", null, Map.of()));

        assertEquals(
            List.of("sqlcj: The database URL must not carry a password; set SQLCJ_DATABASE_PASSWORD instead"),
            errors
        );
        assertEquals(List.of(), log.messages);
    }

    @Test
    void shouldReadNothingWhenSkipped() throws Exception {
        Files.delete(directory.resolve("sqlcj.yaml"));

        VerifyMojo mojo = mojo(null, null, Map.of());

        mojo.skip = true;
        mojo.execute();

        assertEquals(List.of("Skipping sqlcj verify"), log.messages);
        assertEquals(List.of(), log.errors);
    }

    @Test
    @EnabledIf("dockerAvailable")
    void shouldVerifyAMigratedDatabase() throws Exception {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(POSTGRES)) {
            postgres.start();

            execute(postgres, SCHEMA);

            Set<Path> files = files();
            String url = postgres.getJdbcUrl();
            String user = postgres.getUsername();
            Map<String, String> environment = Map.of(
                "SQLCJ_DATABASE_URL",
                url,
                "SQLCJ_DATABASE_USER",
                user,
                "SQLCJ_DATABASE_PASSWORD",
                postgres.getPassword()
            );

            mojo(null, null, environment).execute();

            // Each parameter wins over its variable.
            mojo(
                url,
                user,
                Map.of(
                    "SQLCJ_DATABASE_URL",
                    UNREACHABLE,
                    "SQLCJ_DATABASE_USER",
                    "nobody",
                    "SQLCJ_DATABASE_PASSWORD",
                    postgres.getPassword()
                )
            ).execute();

            assertEquals(List.of(), log.errors);
            assertEquals(files, files());

            write("queries.sql", """
                -- name: ListUsers :many
                SELECT * FROM users WHERE lowre(name) = 'x';

                -- name: ListIds :many
                SELECT id FROM users;
                """);
            execute(postgres, "ALTER TABLE users ALTER COLUMN id TYPE INTEGER");

            Path queries = directory.resolve("queries.sql");

            assertEquals(
                List.of(
                    "sqlcj: " + queries + ":1: Invalid query 'ListUsers': "
                        + "PostgreSQL rejects it: function lowre(text) does not exist",
                    "sqlcj: " + queries + ":4: Invalid query 'ListIds': "
                        + "result column 'id' is int8 in sqlcj, but int4 in PostgreSQL"
                ),
                diagnostics(mojo(null, null, environment))
            );
            assertEquals(files, files());
        }
    }

    private VerifyMojo mojo(String url, String user, Map<String, String> environment) {
        VerifyMojo mojo = new VerifyMojo() {
            @Override
            Map<String, String> environment() {
                return environment;
            }
        };

        mojo.project = new MavenProject();
        mojo.project.setFile(directory.resolve("pom.xml").toFile());
        mojo.url = url;
        mojo.user = user;
        mojo.setLog(log);

        return mojo;
    }

    /** What the failing goal logs as errors. */
    private List<String> diagnostics(VerifyMojo mojo) {
        MojoFailureException failure = assertThrows(MojoFailureException.class, mojo::execute);

        assertEquals("sqlcj verify failed; see the diagnostics above", failure.getMessage());
        assertFalse(Files.exists(directory.resolve("generated")));

        return log.errors;
    }

    private static void execute(PostgreSQLContainer<?> postgres, String sql) throws Exception {
        try (
            Connection connection = postgres.createConnection("");
            Statement statement = connection.createStatement()
        ) {
            statement.execute(sql);
        }
    }

    private Set<Path> files() throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.collect(Collectors.toSet());
        }
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(directory.resolve(name), content);
    }

    /** A log that keeps the lines the goal writes to it. */
    private static final class CapturingLog extends SystemStreamLog {

        private final List<String> messages = new ArrayList<>();

        private final List<String> errors = new ArrayList<>();

        @Override
        public void info(CharSequence content) {
            messages.add(content.toString());
        }

        @Override
        public void error(CharSequence content) {
            errors.add(content.toString());
        }
    }
}
