package org.sqlcj.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.OverrideConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Proves that values of overridden types round-trip through PostgreSQL 16 as an
 * application's own types: the fixture's repository is generated with an
 * override of {@code jsonb}, {@code uuid}, {@code text}, {@code timestamptz},
 * {@code interval}, an enum type, a domain, and an id column with its foreign
 * keys, compiled with the application's types and
 * converters, and used by the fixture's own {@code RoundTrip}, which is compiled
 * against the generated API and asserts every value it reads back.
 *
 * <p>The whole class is skipped when Docker is unavailable, unless
 * {@code -Dsqlcj.test.requireDocker=true} forbids it.
 */
@EnabledIf("dockerAvailable")
class TypeOverrideIntegrationTest {

    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    @TempDir
    Path tempDir;

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean(REQUIRE_DOCKER_PROPERTY)) {
            throw new IllegalStateException(
                "Docker is unavailable, but " + REQUIRE_DOCKER_PROPERTY + " requires these tests to run."
            );
        }

        return available;
    }

    @Test
    void shouldRoundTripTheApplicationsOwnTypes() throws Exception {
        Path generated = generate();
        Path classes = compile(
            List.of(generated, fixture("java"), fixture("round-trip"))
        );

        try (
            PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse("postgres:16-alpine")
            )
        ) {
            postgres.start();

            PGSimpleDataSource dataSource = new PGSimpleDataSource();

            dataSource.setUrl(postgres.getJdbcUrl());
            dataSource.setUser(postgres.getUsername());
            dataSource.setPassword(postgres.getPassword());

            try (
                Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()
            ) {
                statement.execute(Files.readString(fixture("schema.sql")));
            }

            try (
                URLClassLoader classLoader = new URLClassLoader(
                    new URL[] { classes.toUri().toURL() },
                    getClass().getClassLoader()
                )
            ) {
                classLoader.loadClass("com.example.app.RoundTrip")
                    .getMethod("run", QueryExecutor.class)
                    .invoke(null, new JdbcQueryExecutor(dataSource));
            }
        }
    }

    private Path generate() throws Exception {
        Path generated = tempDir.resolve("generated");

        new SqlcjCompiler().compile(
            new Config(
                List.of(
                    new SqlConfig("Notes", fixture("schema.sql").toString(), fixture("queries.sql").toString())
                ),
                new JavaConfig(
                    generated.toString(),
                    "generated",
                    List.of(
                        override("jsonb", "tools.jackson.databind.JsonNode", "JsonNodeConverter"),
                        override("uuid", "com.example.app.UserId", "UserIdConverter"),
                        override("text", "com.example.app.Title", "TitleConverter"),
                        override("timestamptz", "java.time.Instant", "InstantConverter"),
                        override("interval", "java.time.Duration", "DurationConverter"),
                        override("mood", "com.example.app.Feeling", "FeelingConverter"),
                        override("email", "com.example.app.Email", "EmailConverter"),
                        new OverrideConfig(
                            null,
                            List.of("customers.id", "customers.referrals", "orders.customer_id", "orders.referrer_id"),
                            "com.example.app.CustomerId",
                            "com.example.app.db.CustomerIdConverter"
                        )
                    )
                )
            ),
            tempDir.resolve("sqlcj.yaml")
        );

        return generated;
    }

    private OverrideConfig override(String type, String javaType, String converter) {
        return new OverrideConfig(type, javaType, "com.example.app.db." + converter);
    }

    /** Compiles every source below the given directories together. */
    private Path compile(List<Path> sourceDirectories) throws IOException {
        Path classes = Files.createDirectories(tempDir.resolve("classes"));

        List<String> arguments = new ArrayList<>(
            List.of("-classpath", System.getProperty("java.class.path"), "-d", classes.toString())
        );

        for (Path directory : sourceDirectories) {
            try (Stream<Path> paths = Files.walk(directory)) {
                paths.map(Path::toString)
                    .filter(path -> path.endsWith(".java"))
                    .sorted()
                    .forEach(arguments::add);
            }
        }

        assertEquals(
            0,
            ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(new String[0]))
        );

        return classes;
    }

    private Path fixture(String name) throws Exception {
        URL url = getClass().getResource("/type-overrides/" + name);

        assertNotNull(url, "missing type override fixture: " + name);

        return Paths.get(url.toURI());
    }
}
