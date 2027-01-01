package org.sqlcj.compiler;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.TestPostgres;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Proves that a statement with writes inside its {@code WITH} runs as one
 * generated method: the fixture's queries generate a repository that compiles,
 * and each call against a real PostgreSQL 16 server stores the rows every part
 * writes and returns the rows or the count of the main statement alone.
 *
 * <p>It covers each of the four main statements, a write without
 * {@code RETURNING}, several writes that read the items before them, an upsert,
 * a {@code WITH RECURSIVE} list, and a batch. One query reads a table that its
 * {@code WITH} changes, and sees it as it was before the statement.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class WritesInWithIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    /** The configured query-group name, which generates its repository. */
    private static final String GROUP = "WritesInWith";

    private static final String USERS = "SELECT id, name, active FROM users ORDER BY id";

    private static final String ARCHIVED_USERS = "SELECT id, name FROM archived_users ORDER BY id";

    private static final String EVENTS = "SELECT user_id, action FROM events ORDER BY user_id, action";

    private static PostgreSQLContainer<?> postgres;

    private static DataSource dataSource;

    @TempDir
    static Path tempDir;

    /** The loader of the compiled output of the fixture, generated once for every test. */
    private static URLClassLoader classLoader;

    /** The generated repository. */
    private static Object repository;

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
    static void migrateAndGenerate() throws Exception {
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();

        PGSimpleDataSource sourceDataSource = new PGSimpleDataSource();

        sourceDataSource.setUrl(postgres.getJdbcUrl());
        sourceDataSource.setUser(postgres.getUsername());
        sourceDataSource.setPassword(postgres.getPassword());

        dataSource = sourceDataSource;

        execute(Files.readString(resource("schema.sql")));

        Path generatedDirectory = tempDir.resolve("generated");

        generate(generatedDirectory);

        Path classesDirectory = compile(generatedDirectory, tempDir.resolve("classes"));

        classLoader = new URLClassLoader(
            new URL[] { classesDirectory.toUri().toURL() },
            WritesInWithIntegrationTest.class.getClassLoader()
        );
        repository = Class.forName("generated.repositories." + GROUP + "Repository", true, classLoader)
            .getConstructors()[0]
            .newInstance(new JdbcQueryExecutor(dataSource));
    }

    @AfterAll
    static void stop() throws Exception {
        if (classLoader != null) {
            classLoader.close();
        }

        if (postgres != null) {
            postgres.stop();
        }
    }

    /** Each test starts from the same three users, the last of them inactive. */
    @BeforeEach
    void insertUsers() throws Exception {
        execute(
            """
                INSERT INTO users (id, name, email, active)
                VALUES (1, 'Ada', 'ada@example.com', true),
                       (2, 'Grace', 'grace@example.com', true),
                       (3, 'Linus', 'linus@example.com', false)"""
        );
    }

    @AfterEach
    void deleteRows() throws Exception {
        execute("TRUNCATE users, archived_users, events RESTART IDENTITY");
    }

    @Test
    void shouldInsertTheRowsADeleteReturns() throws Exception {
        assertEquals(List.of("3 Linus"), rows(invoke("archiveInactiveUsers")));

        assertEquals(List.of("1 Ada t", "2 Grace t"), stored(USERS));
        assertEquals(List.of("3 Linus"), stored(ARCHIVED_USERS));
    }

    /**
     * The main {@code SELECT} reads the new name from {@code RETURNING} and the
     * old one from the table, which it sees as it was before the statement.
     */
    @Test
    void shouldReadTheTableAsItWasBeforeTheWrite() throws Exception {
        assertEquals("1 Lovelace Ada null", row(invoke("renameUser", "Lovelace", 1L)));

        assertEquals(List.of("1 Lovelace t", "2 Grace t", "3 Linus f"), stored(USERS));
    }

    /** One call inserts a user and the next one updates it, and each logs its event. */
    @Test
    void shouldReadTheRowAnUpsertReturns() throws Exception {
        execute("ALTER TABLE users ALTER COLUMN id RESTART WITH 4");

        assertEquals("4 Edsger", row(invoke("saveUser", "Edsger", "edsger@example.com")));
        assertEquals("4 Dijkstra", row(invoke("saveUser", "Dijkstra", "edsger@example.com")));

        assertEquals(List.of("1 Ada t", "2 Grace t", "3 Linus f", "4 Dijkstra t"), stored(USERS));
        assertEquals(List.of("4 saved", "4 saved"), stored(EVENTS));
    }

    /** The count is the main {@code DELETE}'s one row, and not the two inserted ones. */
    @Test
    void shouldCountTheRowsOfTheMainStatementOnly() throws Exception {
        assertEquals(1, invoke("deleteUser", 1L));
        assertEquals(0, invoke("deleteUser", 1L));

        assertEquals(List.of("2 Grace t", "3 Linus f"), stored(USERS));
        assertEquals(List.of("1 deleted", "1 deleted", "1 logged", "1 logged"), stored(EVENTS));
    }

    /** Three writes read the items before them, and the main {@code UPDATE} counts its own rows. */
    @Test
    void shouldRunSeveralWritesBesideARead() throws Exception {
        assertEquals(2, invoke("archiveAndDeactivate", "Ada", "archived"));

        assertEquals(List.of("2 Grace f", "3 Linus f"), stored(USERS));
        assertEquals(List.of("1 Ada"), stored(ARCHIVED_USERS));
        assertEquals(List.of("1 archived"), stored(EVENTS));
    }

    @Test
    void shouldWriteInARecursiveList() throws Exception {
        assertEquals(List.of("Ada", "Grace"), invoke("deleteFirstUsers", 2L));

        assertEquals(List.of("3 Linus f"), stored(USERS));
    }

    /**
     * Each element runs the whole statement, so the second one of the same user
     * finds it inactive already, and the array holds the main statement's counts.
     */
    @Test
    void shouldRunTheWholeStatementForEachElementOfABatch() throws Exception {
        Method method = method("deactivateUsers");
        Class<?> element = (Class<?>) ((ParameterizedType) method.getGenericParameterTypes()[0])
            .getActualTypeArguments()[0];
        List<Object> elements = new ArrayList<>();

        for (long id : new long[] { 1, 1, 2, 3 }) {
            elements.add(element.getConstructors()[0].newInstance(id, "deactivated"));
        }

        assertArrayEquals(new int[] { 1, 0, 1, 0 }, (int[]) method.invoke(repository, elements));

        assertEquals(List.of("1 Ada f", "2 Grace f", "3 Linus f"), stored(USERS));
        assertEquals(List.of("1 deactivated", "2 deactivated"), stored(EVENTS));
    }

    private static void execute(String sql) throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()
        ) {
            statement.execute(sql);
        }
    }

    /** The stored rows one query reads, each with its values separated by a space. */
    private List<String> stored(String sql) throws Exception {
        List<String> stored = new ArrayList<>();

        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement();
            ResultSet rows = statement.executeQuery(sql)
        ) {
            while (rows.next()) {
                List<String> values = new ArrayList<>();

                for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) {
                    values.add(rows.getString(column));
                }

                stored.add(String.join(" ", values));
            }
        }

        return stored;
    }

    private List<String> rows(@Nullable Object returned) throws Exception {
        List<String> rows = new ArrayList<>();

        for (Object row : (List<?>) returned) {
            rows.add(row(row));
        }

        return rows;
    }

    /** The components of one generated row, separated by a space, {@code null} included. */
    private String row(@Nullable Object row) throws Exception {
        List<String> values = new ArrayList<>();

        for (RecordComponent component : row.getClass().getRecordComponents()) {
            values.add(String.valueOf(component.getAccessor().invoke(row)));
        }

        return String.join(" ", values);
    }

    private @Nullable Object invoke(String name, Object... arguments) throws Exception {
        return method(name).invoke(repository, arguments);
    }

    /** One generated repository method, which has one name of its own. */
    private Method method(String name) {
        for (Method method : repository.getClass().getMethods()) {
            if (method.getName().equals(name)) {
                return method;
            }
        }

        return fail("missing generated method: " + name);
    }

    /** Generates the one repository of the fixture's query group. */
    private static void generate(Path generatedDirectory) throws Exception {
        Path queries = resource("queries.sql");

        new SqlcjCompiler().compile(
            new Config(
                List.of(new SqlConfig(GROUP, List.of(resource("schema.sql").toString()), queries.toString())),
                new JavaConfig(generatedDirectory.toString(), "generated")
            ),
            queries.resolveSibling("sqlcj.yaml")
        );
    }

    /** Compiles every generated source of the output directory together. */
    private static Path compile(Path generatedDirectory, Path classesDirectory) throws Exception {
        Files.createDirectories(classesDirectory);

        JavaCompiler compilerApi = ToolProvider.getSystemJavaCompiler();

        assertNotNull(compilerApi);

        List<String> arguments = new ArrayList<>(
            List.of(
                "-classpath",
                System.getProperty("java.class.path"),
                "-d",
                classesDirectory.toString()
            )
        );

        try (Stream<Path> generatedFiles = Files.walk(generatedDirectory)) {
            generatedFiles
                .map(Path::toString)
                .filter(path -> path.endsWith(".java"))
                .sorted()
                .forEach(arguments::add);
        }

        assertEquals(0, compilerApi.run(null, null, null, arguments.toArray(new String[0])));

        return classesDirectory;
    }

    /** One file of the fixture, from the test classpath. */
    private static Path resource(String name) throws Exception {
        URL url = WritesInWithIntegrationTest.class.getResource("/writes-in-with/" + name);

        assertNotNull(url, "missing fixture of the writes in WITH: " + name);

        return Paths.get(url.toURI());
    }
}
