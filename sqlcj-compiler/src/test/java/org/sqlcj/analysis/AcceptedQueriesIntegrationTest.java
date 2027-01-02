package org.sqlcj.analysis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.TestPostgres;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryType;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.DdlSchemaParser;
import org.sqlcj.sql.SqlParser;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Proves against PostgreSQL that the queries sqlcj rejects for a repeated
 * placeholder fail or return a wrong row through JDBC, that the SQL their
 * messages advise works, that the merged column of a {@code FULL JOIN} can be
 * {@code null}, and that the advised cast of an array of a domain can be read.
 */
@EnabledIf("dockerAvailable")
class AcceptedQueriesIntegrationTest {

    private static final String SCHEMA = """
        CREATE DOMAIN score AS INTEGER;
        CREATE TABLE users (
            id    BIGINT PRIMARY KEY,
            name  TEXT NOT NULL,
            level score
        );
        CREATE TABLE invitations (name TEXT, sent_by BIGINT NOT NULL);
        CREATE VIEW levels AS SELECT array_agg(level ORDER BY id) AS all_levels, count(*) AS n FROM users;
        """;

    private static final String QUERIES = """
        -- name: CountByPosition :many
        SELECT lower(name || :suffix::text) AS v, count(*) AS n FROM users GROUP BY 1 ORDER BY 1;
        -- name: CountBySubquery :many
        SELECT t.v, count(*) AS n
        FROM (SELECT lower(name || :suffix::text) AS v FROM users) AS t
        GROUP BY t.v
        HAVING t.v <> 'x'
        ORDER BY t.v;
        -- name: DistinctByPosition :many
        SELECT DISTINCT lower(name || :suffix::text) AS v FROM users ORDER BY 1;
        -- name: DistinctOnPosition :many
        SELECT DISTINCT ON (1) lower(name || :suffix::text) AS v FROM users ORDER BY 1, id;
        -- name: JoinDistinct :one
        SELECT string_agg(DISTINCT t.v, ',' ORDER BY t.v) AS v
        FROM (SELECT lower(name || :suffix::text) AS v FROM users) AS t;
        -- name: LabelTotal :many
        SELECT :label::text AS v, count(*) AS n FROM users GROUP BY ROLLUP (1) ORDER BY 1;
        -- name: SortTotalsBySubquery :many
        SELECT t.value AS v, t.level, count(*) AS n
        FROM (SELECT :label::text AS value, level FROM users) AS t
        GROUP BY ROLLUP (t.value), t.level
        ORDER BY t.value, t.level;
        -- name: RankTotalsBySubquery :many
        SELECT t.level, rank() OVER (ORDER BY t.value) AS r
        FROM (SELECT :label::text AS value, level FROM users) AS t
        GROUP BY ROLLUP (t.value), t.level
        ORDER BY r, t.level;
        -- name: ListNames :many
        SELECT name FROM users FULL JOIN invitations USING (name) ORDER BY name;
        -- name: ListLevels :one
        SELECT array_agg(level ORDER BY id)::integer[] AS levels FROM users;
        -- name: CountLevels :one
        SELECT cardinality(t.a) AS n FROM (SELECT array_agg(level) AS a FROM users) t;
        -- name: ListUsersByLevels :many
        WITH s AS (SELECT array_agg(level) AS a FROM users) SELECT u.id FROM users u, s WHERE u.level = ANY (s.a) ORDER BY u.id;
        -- name: CountOfView :one
        SELECT n FROM levels;
        -- name: LevelsOfView :one
        SELECT all_levels::integer[] AS all_levels FROM levels;
        -- name: MatchLevels :many
        SELECT n FROM levels WHERE all_levels::integer[] = :levels::integer[];
        -- name: CountSets :many
        SELECT name || :suffix::text AS v, count(*) AS n FROM users WHERE id < 2 GROUP BY GROUPING SETS ((1), (1, level));
        -- name: ListBehindAWildcard :many
        SELECT u.*, u.name || :suffix::text AS v FROM users u GROUP BY 1, u.name || :suffix::text ORDER BY 1;
        -- name: ListByJoinAlias :many
        SELECT u.name || :suffix::text AS v, max(u.id) AS n
        FROM users u JOIN (SELECT id FROM users) o USING (id) AS j
        GROUP BY j.id, u.name || :suffix::text
        ORDER BY 2;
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
    static void start() throws Exception {
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();

        try (
            Connection connection = postgres.createConnection(""); Statement statement = connection.createStatement()
        ) {
            statement.execute(SCHEMA);
            statement.execute("INSERT INTO users VALUES (1, 'Ada', 3), (2, 'ADA', NULL), (3, 'Alan', 5)");
            statement.execute("INSERT INTO invitations VALUES ('Ada', 1), (NULL, 1)");
        }
    }

    @AfterAll
    static void stop() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    /** Each query is rejected, and PostgreSQL rejects it with one parameter for each use. */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT lower(name || :s::text) AS v FROM users GROUP BY lower(name || :s::text); 42803",
            "SELECT count(*) FROM users GROUP BY name || :s::text HAVING name || :s::text <> 'a'; 42803",
            "SELECT count(*) FROM users GROUP BY name || :s::text ORDER BY name || :s::text; 42803",
            "SELECT rank() OVER (ORDER BY name || :s::text) AS v FROM users GROUP BY name || :s::text; 42803",
            "SELECT grouping(:s::text)::int AS v FROM users GROUP BY ROLLUP (:s::text); 42803",
            "SELECT grouping(name || :s::text)::int AS v FROM users GROUP BY name, name || :s::text; 42803",
            "SELECT u.name || :s::text AS v FROM (SELECT id FROM users) a JOIN users u USING (id)"
                + " GROUP BY id, u.name || :s::text; 42803",
            "SELECT DISTINCT name || :s::text AS v FROM users ORDER BY name || :s::text; 42P10",
            "SELECT DISTINCT ON (name || :s::text) id FROM users ORDER BY name || :s::text; 42P10",
            "SELECT string_agg(DISTINCT name || :s::text, ',' ORDER BY name || :s::text) AS v FROM users; 42P10"
        }
    )
    void shouldRejectWhatPostgresRejectsThroughJdbc(String sql, String state) throws Exception {
        assertRejected(sql);

        try (Connection connection = postgres.createConnection("")) {
            assertEquals(
                state,
                assertThrows(SQLException.class, () -> firstColumn(connection, sql)).getSQLState()
            );
        }
    }

    /** The total of a {@code ROLLUP} reads the parameter instead of {@code NULL}. */
    @Test
    void shouldRejectAWrongRowOfARollup() throws Exception {
        String sql = "SELECT :s::text AS v, count(*) AS n FROM users GROUP BY ROLLUP (:s::text)";

        assertRejected(sql);

        try (Connection connection = postgres.createConnection("")) {
            assertEquals(List.of("-x", "-x"), firstColumn(connection, sql));
        }
    }

    /** A set reads the value that another set writes as {@code NULL}. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT name || :s::text AS v FROM users WHERE id < 2"
                + " GROUP BY GROUPING SETS ((1), (name || :s::text, level)) ORDER BY 1",
            "SELECT name || :s::text AS v FROM users WHERE id < 2"
                + " GROUP BY GROUPING SETS ((name, name || :s::text), (name, name || :s::text, level)) ORDER BY 1",
            "SELECT :s::text AS v FROM users WHERE id < 2 GROUP BY GROUPING SETS ((1), (:s::text, level)) ORDER BY 1"
        }
    )
    void shouldRejectAWrongRowOfSetsThatWriteTheValueAgain(String sql) throws Exception {
        assertRejected(sql);

        try (Connection connection = postgres.createConnection("")) {
            List<String> values = firstColumn(connection, sql);

            assertEquals(2, values.size());
            assertNull(values.get(1));
        }
    }

    @Test
    void shouldRejectAParameterComparedWithAnArrayOfADomain() throws Exception {
        assertRejected("SELECT n FROM levels WHERE all_levels = :s");

        try (
            Connection connection = postgres.createConnection("");
            PreparedStatement statement = connection.prepareStatement("SELECT n FROM levels WHERE all_levels = ?")
        ) {
            statement.setArray(1, connection.createArrayOf("int4", new Object[] { 3, null, 5 }));

            assertEquals("42883", assertThrows(SQLException.class, statement::executeQuery).getSQLState());
        }
    }

    /** The total rows of a {@code ROLLUP} stand last, and the next key alone sorts them through JDBC. */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        value = {
            "SELECT level, :s::text AS v FROM users WHERE level IS NOT NULL GROUP BY ROLLUP (2), level"
                + " ORDER BY :s::text, level; 3,3,5,5",
            "SELECT rank() OVER (ORDER BY :s::text) AS r FROM users WHERE level IS NOT NULL"
                + " GROUP BY ROLLUP (:s::text), level ORDER BY r; 1,1,1,1",
            "SELECT count(*) OVER (PARTITION BY :s::text) AS n FROM users WHERE level IS NOT NULL"
                + " GROUP BY ROLLUP (:s::text), level; 4,4,4,4"
        }
    )
    void shouldRejectAWrongOrderOfARollup(String sql, String values) throws Exception {
        assertRejected(sql);

        try (Connection connection = postgres.createConnection("")) {
            assertEquals(List.of(values.split(",")), firstColumn(connection, sql));
        }
    }

    @Test
    void shouldRunTheAdvisedQueries() throws Exception {
        Path schema = Files.writeString(directory.resolve("schema.sql"), SCHEMA);
        Path queries = Files.writeString(directory.resolve("queries.sql"), QUERIES);

        new SqlcjCompiler().compile(
            new Config(
                List.of(new SqlConfig("Users", schema.toString(), queries.toString())),
                new JavaConfig(directory.resolve("generated").toString(), "generated")
            ),
            directory.resolve("sqlcj.yaml")
        );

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
            Object repository = classLoader.loadClass("generated.repositories.UsersRepository")
                .getConstructor(QueryExecutor.class)
                .newInstance(new JdbcQueryExecutor(dataSource));

            String counted = "Result[v=ada-x, n=2], %1$sResult[v=alan-x, n=1]]";

            assertEquals(
                ("[CountByPosition" + counted).formatted("CountByPosition"),
                call(repository, "countByPosition", "-X").toString()
            );
            assertEquals(
                ("[CountBySubquery" + counted).formatted("CountBySubquery"),
                call(repository, "countBySubquery", "-X").toString()
            );
            assertEquals(
                "[DistinctByPositionResult[v=ada-x], DistinctByPositionResult[v=alan-x]]",
                call(repository, "distinctByPosition", "-X").toString()
            );
            assertEquals(
                "[DistinctOnPositionResult[v=ada-x], DistinctOnPositionResult[v=alan-x]]",
                call(repository, "distinctOnPosition", "-X").toString()
            );
            assertEquals("JoinDistinctResult[v=ada-x,alan-x]", call(repository, "joinDistinct", "-X").toString());
            assertEquals(
                "[LabelTotalResult[v=all, n=3], LabelTotalResult[v=null, n=3]]",
                call(repository, "labelTotal", "all").toString()
            );
            assertEquals(
                "[all 3 1, all 5 1, all null 1, null 3 1, null 5 1, null null 1]",
                rows(call(repository, "sortTotalsBySubquery", "all"))
            );
            assertEquals(
                "[3 1, 5 1, null 1, 3 4, 5 4, null 4]",
                rows(call(repository, "rankTotalsBySubquery", "all"))
            );
            assertEquals(
                "[ListNamesResult[name=ADA], ListNamesResult[name=Ada], ListNamesResult[name=Alan],"
                    + " ListNamesResult[name=null]]",
                call(repository, "listNames").toString()
            );
            assertEquals("ListLevelsResult[levels=[3, null, 5]]", call(repository, "listLevels").toString());
            assertEquals("CountLevelsResult[n=3]", call(repository, "countLevels").toString());
            assertEquals(List.of(1L, 3L), call(repository, "listUsersByLevels"));
            assertEquals(3L, call(repository, "countOfView"));
            assertEquals(List.of(3L), call(repository, "matchLevels", Arrays.asList(3, null, 5)));
            assertEquals(List.of(), call(repository, "matchLevels", List.of(3, 5)));
            assertEquals(
                "LevelsOfViewResult[allLevels=[3, null, 5]]",
                call(repository, "levelsOfView").toString()
            );
            assertEquals(
                "[ListBehindAWildcardResult[u=UsersRow[id=1, name=Ada, level=3], v=Ada-x],"
                    + " ListBehindAWildcardResult[u=UsersRow[id=2, name=ADA, level=null], v=ADA-x],"
                    + " ListBehindAWildcardResult[u=UsersRow[id=3, name=Alan, level=5], v=Alan-x]]",
                call(repository, "listBehindAWildcard", "-x").toString()
            );
            assertEquals(
                "[ListByJoinAliasResult[v=Ada-x, n=1], ListByJoinAliasResult[v=ADA-x, n=2],"
                    + " ListByJoinAliasResult[v=Alan-x, n=3]]",
                call(repository, "listByJoinAlias", "-x").toString()
            );
            assertEquals(
                "[CountSetsResult[v=Ada-x, n=1], CountSetsResult[v=Ada-x, n=1]]",
                call(repository, "countSets", "-x").toString()
            );
        }
    }

    /** The values of each returned record, without the names of the record and its components. */
    private static String rows(Object result) {
        return result.toString().replaceAll("\\w+\\[v?\\w*=", "").replaceAll(", \\w+=", " ").replaceAll("](?=.)", "");
    }

    private static void assertRejected(String sql) {
        try (SqlParser parser = new SqlParser()) {
            assertThrows(
                UnsupportedOperationException.class,
                () -> new QueryAnalyzer(parser).analyze(
                    new Query("Read", QueryType.MANY, sql),
                    parser.parse(sql),
                    new DdlSchemaParser().parse(new Schema(Schema.PUBLIC_NAMESPACE), SCHEMA)
                )
            );
        }
    }

    /** Runs one query with {@code -x} bound at each use of its placeholder. */
    private static List<String> firstColumn(Connection connection, String sql) throws SQLException {
        List<String> values = new ArrayList<>();

        try (PreparedStatement statement = connection.prepareStatement(sql.replace(":s:", "?:"))) {
            for (int index = 1; index <= statement.getParameterMetaData().getParameterCount(); index++) {
                statement.setString(index, "-x");
            }

            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    values.add(rows.getString(1));
                }
            }
        }

        return values;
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

    private static Object call(Object repository, String name, Object... arguments) throws Exception {
        return Arrays.stream(repository.getClass().getMethods())
            .filter(method -> method.getName().equals(name))
            .findFirst()
            .orElseThrow()
            .invoke(repository, arguments);
    }
}
