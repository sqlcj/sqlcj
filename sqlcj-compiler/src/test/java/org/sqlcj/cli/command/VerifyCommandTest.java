package org.sqlcj.cli.command;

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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the options, the variables, and the exit codes of {@code verify}. */
class VerifyCommandTest {

    /** Turns an unavailable Docker into a failure, as in continuous integration. */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    private static final String SCHEMA = "CREATE TABLE users (id BIGINT NOT NULL, name TEXT);\n";

    /** A port that nothing listens on. */
    private static final String UNREACHABLE = "jdbc:postgresql://localhost:1/app";

    @TempDir
    Path workingDirectory;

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
              package: com.x.app
              out: generated
            """);
        write("schema.sql", SCHEMA);
        write("queries.sql", "-- name: ListUsers :many\nSELECT * FROM users;\n");
    }

    @Test
    void shouldRefuseAMissingUrlAsAWrongOption() throws Exception {
        Result result = verify(Map.of());

        assertEquals(2, result.exitCode());
        assertEquals("", result.output());
        assertTrue(result.error().contains("SQLCJ_DATABASE_URL"), result.error());
    }

    @Test
    void shouldRefuseAPasswordInTheUrlAsAWrongOption() throws Exception {
        Result result = verify(Map.of(), "--url", UNREACHABLE + "?password=hunter2");

        assertEquals(2, result.exitCode());
        assertTrue(result.error().contains("SQLCJ_DATABASE_PASSWORD"), result.error());
        assertFalse(result.error().contains("hunter2"), result.error());
        assertFalse(result.error().contains("localhost:1"), result.error());
    }

    @Test
    void shouldRefuseAUnreadableUrlWithoutShowingIt() throws Exception {
        Result result = verify(Map.of("SQLCJ_DATABASE_URL", "jdbc:postgresql://secret-host"));

        assertEquals(2, result.exitCode());
        assertFalse(result.error().contains("secret-host"), result.error());
    }

    /** The database is unreachable, so reporting the same as check proves no connection. */
    @Test
    void shouldReportWhatSqlcjRejectsWithoutConnecting() throws Exception {
        write("queries.sql", "-- name: ListUsers :many\nSELECT missing FROM users;\n");

        Result result = verify(Map.of(), "--url", UNREACHABLE);

        assertEquals(1, result.exitCode());
        assertEquals(run(Map.of(), "check"), result);
    }

    @Test
    void shouldReportAFailedConnection() throws Exception {
        Result result = verify(
            Map.of("SQLCJ_DATABASE_URL", UNREACHABLE, "SQLCJ_DATABASE_PASSWORD", "hunter2")
        );

        assertEquals(1, result.exitCode());
        assertEquals("", result.output());
        assertEquals(1, result.error().lines().count(), result.error());
        assertTrue(result.error().startsWith("sqlcj: The database connection failed: "), result.error());
        assertFalse(result.error().contains(UNREACHABLE), result.error());
        assertFalse(result.error().contains("hunter2"), result.error());
        assertFalse(Files.exists(workingDirectory.resolve("generated")));
    }

    @Test
    @EnabledIf("dockerAvailable")
    void shouldVerifyAMigratedDatabase() throws Exception {
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))) {
            postgres.start();

            try (
                Connection connection = postgres.createConnection("");
                Statement statement = connection.createStatement()
            ) {
                statement.execute(SCHEMA);
            }

            Map<String, String> environment = Map.of(
                "SQLCJ_DATABASE_URL",
                UNREACHABLE,
                "SQLCJ_DATABASE_USER",
                "nobody",
                "SQLCJ_DATABASE_PASSWORD",
                postgres.getPassword()
            );
            String[] options = { "--url", postgres.getJdbcUrl(), "--user", postgres.getUsername() };

            assertEquals(new Result(0, "", ""), verify(environment, options));

            write("queries.sql", "-- name: ListUsers :many\nSELECT * FROM users WHERE lowre(name) = 'x';\n");

            assertEquals(
                new Result(
                    1,
                    "",
                    "sqlcj: %s:1: Invalid query 'ListUsers': PostgreSQL rejects it: %s%n".formatted(
                        workingDirectory.resolve("queries.sql"),
                        "function lowre(text) does not exist"
                    )
                ),
                verify(environment, options)
            );
        }
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(workingDirectory.resolve(name), content);
    }

    private Result verify(Map<String, String> environment, String... options) throws Exception {
        List<String> arguments = new ArrayList<>(List.of("verify"));

        arguments.addAll(List.of(options));

        return run(environment, arguments.toArray(String[]::new));
    }

    private Result run(Map<String, String> environment, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-classpath",
                System.getProperty("java.class.path"),
                "org.sqlcj.Main"
            )
        );

        command.addAll(List.of(arguments));

        ProcessBuilder builder = new ProcessBuilder(command).directory(workingDirectory.toFile());

        builder.environment().keySet().removeIf(name -> name.startsWith("SQLCJ_"));
        builder.environment().putAll(environment);

        Process process = builder.start();

        String output = new String(process.getInputStream().readAllBytes());
        String error = new String(process.getErrorStream().readAllBytes());

        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "sqlcj did not terminate");

        return new Result(process.exitValue(), output, error);
    }

    private record Result(int exitCode, String output, String error) {
    }
}
