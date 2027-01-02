package org.sqlcj.analysis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.TestPostgres;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.verify.ConnectionSettings;
import org.sqlcj.verify.QueryVerifier;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves that the types {@link PlaceholderResolver} compares a parameter with
 * are exactly those PostgreSQL does, and that the casts its rejection names make
 * the rejected queries work.
 */
@EnabledIf("dockerAvailable")
class ComparedTypesIntegrationTest {

    private static final String SCHEMA = """
        CREATE TABLE docs (
            id     BIGINT PRIMARY KEY,
            addr   INET,
            note   VARCHAR(100),
            body   JSONB,
            tags   TEXT[],
            labels VARCHAR[]
        );
        """;

    private static final String QUERIES = """
        -- name: FindByHost :many
        SELECT id FROM docs WHERE host(addr) = :ip::text OR addr = :ip::inet ORDER BY id;
        -- name: FindBodies :many
        SELECT body FROM docs GROUP BY body HAVING max(note) = :v::text OR body = :v::jsonb ORDER BY body;
        -- name: FindByElement :many
        SELECT id FROM docs WHERE note = :v::varchar OR body -> 'a' = :v::jsonb ORDER BY id;
        -- name: FindByTags :many
        SELECT id FROM docs WHERE tags = :v::text[] OR labels = :v::varchar[] ORDER BY id;
        """;

    private static PostgreSQLContainer<?> postgres;

    @TempDir
    Path directory;

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean("sqlcj.test.requireDocker")) {
            throw new IllegalStateException("Docker is unavailable, but these tests are required to run.");
        }

        return available;
    }

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void shouldCompareTheTypesPostgresDoes() throws Exception {
        Map<String, Boolean> expected = new LinkedHashMap<>();
        Map<String, Boolean> actual = new LinkedHashMap<>();
        List<FunctionCatalogue.ResultType> types = types();

        try (
            Connection connection = postgres.createConnection(""); Statement statement = connection.createStatement()
        ) {
            statement.execute("CREATE EXTENSION citext");
            statement.execute("CREATE TYPE mood AS ENUM ('happy')");
            statement.execute("CREATE TYPE color AS ENUM ('red')");

            for (FunctionCatalogue.ResultType compared : types) {
                if (compared.type() == ColumnType.JSON) {
                    continue;
                }

                for (FunctionCatalogue.ResultType type : types) {
                    QueryParameter parameter = parameter(type);
                    String comparison = "NULL::%s = NULL::%s".formatted(name(parameter(compared)), name(parameter));

                    expected.put(comparison, compares(statement, comparison));
                    actual.put(comparison, PlaceholderResolver.isComparable(parameter, compared));
                }
            }
        }

        assertEquals(expected, actual);
    }

    /** Every type of a column as a scalar and as an array, with a second enum and {@code bpchar}. */
    private static List<FunctionCatalogue.ResultType> types() {
        List<FunctionCatalogue.ResultType> types = new ArrayList<>();

        for (boolean array : new boolean[] { false, true }) {
            for (ColumnType type : ColumnType.values()) {
                types.add(
                    new FunctionCatalogue.ResultType(type, type == ColumnType.ENUM ? "mood" : null, array, false)
                );
            }

            types.add(new FunctionCatalogue.ResultType(ColumnType.ENUM, "color", array, false));
            types.add(new FunctionCatalogue.ResultType(ColumnType.VARCHAR, null, array, true));
        }

        return types;
    }

    private static QueryParameter parameter(FunctionCatalogue.ResultType type) {
        return new QueryParameter(1, "v", type.type(), type.enumType(), type.array(), type.blankPadded());
    }

    private static String name(QueryParameter parameter) {
        return parameter.scalarTypeName() + (parameter.array() ? "[]" : "");
    }

    private static boolean compares(Statement statement, String comparison) throws SQLException {
        try {
            return statement.execute("SELECT " + comparison);
        } catch (SQLException e) {
            assertTrue(Set.of("42883", "42725").contains(e.getSQLState()), comparison + ": " + e.getMessage());

            return false;
        }
    }

    @Test
    void shouldRunTheQueriesWithBothCasts() throws Exception {
        try (
            Connection connection = postgres.createConnection(""); Statement statement = connection.createStatement()
        ) {
            statement.execute(SCHEMA);
            statement.execute("""
                INSERT INTO docs VALUES
                    (1, '10.0.0.1', '{"a": 1}', '{"b": 1}', '{x,y}', NULL),
                    (2, '10.0.0.1/24', '7', '{"a": 1}', NULL, '{x,y}'),
                    (3, '10.0.0.2', 'x', '{"a": 7}', '{x}', '{y}')
                """);
        }

        Config config = config();
        Path configFile = directory.resolve("sqlcj.yaml");

        new QueryVerifier().verify(
            new SqlcjCompiler().analyze(config, configFile),
            new ConnectionSettings(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        );
        new SqlcjCompiler().compile(config, configFile);

        PGSimpleDataSource dataSource = new PGSimpleDataSource();

        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());

        try (
            URLClassLoader classLoader = new URLClassLoader(
                new URL[] { compile().toUri().toURL() },
                getClass().getClassLoader()
            )
        ) {
            Object repository = classLoader.loadClass("generated.repositories.DocsRepository")
                .getConstructor(QueryExecutor.class)
                .newInstance(new JdbcQueryExecutor(dataSource));

            assertEquals(List.of(1L, 2L), call(repository, "findByHost", "10.0.0.1"));
            assertEquals(
                "[FindBodiesResult[body={\"a\": 1}], FindBodiesResult[body={\"b\": 1}]]",
                call(repository, "findBodies", "{\"a\": 1}").toString()
            );
            assertEquals(List.of(2L, 3L), call(repository, "findByElement", "7"));
            assertEquals(List.of(1L, 2L), call(repository, "findByTags", List.of("x", "y")));
        }
    }

    private Config config() throws Exception {
        Path schema = Files.writeString(directory.resolve("schema.sql"), SCHEMA);
        Path queries = Files.writeString(directory.resolve("queries.sql"), QUERIES);

        return new Config(
            List.of(new SqlConfig("Docs", schema.toString(), queries.toString())),
            new JavaConfig(directory.resolve("generated").toString(), "generated")
        );
    }

    /** Compiles every generated source together. */
    private Path compile() throws Exception {
        Path classes = Files.createDirectories(directory.resolve("classes"));
        List<String> arguments = new ArrayList<>(
            List.of("-classpath", System.getProperty("java.class.path"), "-d", classes.toString())
        );

        try (Stream<Path> files = Files.walk(directory.resolve("generated"))) {
            files.map(Path::toString).filter(file -> file.endsWith(".java")).forEach(arguments::add);
        }

        assertEquals(
            0,
            ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(new String[0]))
        );

        return classes;
    }

    private static Object call(Object repository, String name, Object argument) throws Exception {
        return Arrays.stream(repository.getClass().getMethods())
            .filter(method -> method.getName().equals(name))
            .findFirst()
            .orElseThrow()
            .invoke(repository, argument);
    }
}
