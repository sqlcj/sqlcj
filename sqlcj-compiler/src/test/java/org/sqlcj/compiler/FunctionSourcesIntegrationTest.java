package org.sqlcj.compiler;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryParser;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import javax.sql.DataSource;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Proves that an {@code unnest} of one or more arrays is a query source: the
 * fixture's queries generate a repository that compiles, each element column's
 * Java type and nullness is asserted, the driver reports for each result column
 * the type sqlcj analyzed, every query runs against a migrated PostgreSQL 16
 * database, and each element column reads {@code null} from a {@code NULL}
 * element of its array or from a row a join null-extends.
 *
 * <p>It covers the forms the source is written in: a cast placeholder and a
 * column argument, one array and several, an alias alone and an alias with a
 * full or a partial column list, the implicit and the explicit {@code LATERAL}
 * forms, a {@code CROSS JOIN LATERAL} and a {@code LEFT JOIN LATERAL}, the
 * {@code WITH}-body and subquery positions, a wildcard over a delimited column
 * list that keeps its upper-case letters, and the {@code INSERT ... SELECT},
 * {@code UPDATE ... FROM}, and {@code DELETE ... USING} positions of a write.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class FunctionSourcesIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    /** The configured query-group name, which generates its repository. */
    private static final String GROUP = "FunctionSources";

    /** The schema file inside the database container. */
    private static final String CONTAINER_SCHEMA = "/tmp/function-sources-schema.sql";

    /**
     * The tags every parameterized query of the fixture reads, the last of
     * them a {@code NULL} element.
     */
    private static final List<@Nullable String> TAGS = Arrays.asList("one", "three", null);

    /**
     * The ranks the two-array queries read beside those tags, with a
     * {@code NULL} element at the position of the {@code NULL} tag.
     */
    private static final List<@Nullable Integer> RANKS = Arrays.asList(1, 2, null);

    /** The identity every write of the fixture copies, renames, and deletes. */
    private static final List<Long> WRITTEN_IDS = List.of(3L);

    /** The writes of the fixture, which return no result, in query order. */
    private static final List<String> WRITES = List.of("CopyItems", "RenameItems", "DeleteItems");

    /**
     * The result of each query of the fixture: its component name in Java, the
     * generated Java type, whether it is nullable, the alias the statement
     * selects it under, and the type name the driver reports for it.
     */
    private static final Map<String, List<ExpectedColumn>> EXPECTED_RESULTS = expectedResults();

    /**
     * The parameters each query of the fixture binds, in logical order, with
     * the array every test binds at each of them.
     */
    private static final Map<String, List<ExpectedParameter>> EXPECTED_PARAMETERS = expectedParameters();

    private static PostgreSQLContainer<?> postgres;

    private static DataSource dataSource;

    @TempDir
    static Path tempDir;

    /** The compiled output of the fixture, generated once for every test. */
    private static Path classesDirectory;

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean(REQUIRE_DOCKER_PROPERTY)) {
            throw new IllegalStateException(
                "Docker is unavailable, but " + REQUIRE_DOCKER_PROPERTY + " requires these tests to run."
            );
        }

        return available;
    }

    /**
     * Applies the fixture's schema to a real PostgreSQL 16 server, writes the
     * two rows the queries read — one of full arrays, whose text, integer,
     * enum, varchar, and blank-padded arrays each end in a {@code NULL}
     * element, and one whose every nullable array is {@code NULL} — and
     * generates and compiles the repository of the fixture's
     * queries.
     */
    @BeforeAll
    static void migrateAndGenerate() throws Exception {
        postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

        postgres.start();

        PGSimpleDataSource sourceDataSource = new PGSimpleDataSource();

        sourceDataSource.setUrl(postgres.getJdbcUrl());
        sourceDataSource.setUser(postgres.getUsername());
        sourceDataSource.setPassword(postgres.getPassword());

        dataSource = sourceDataSource;

        postgres.copyFileToContainer(MountableFile.forHostPath(schema()), CONTAINER_SCHEMA);

        Container.ExecResult applied = postgres.execInContainer(
            "psql",
            "-X",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            postgres.getUsername(),
            "-d",
            postgres.getDatabaseName(),
            "-f",
            CONTAINER_SCHEMA
        );

        assertEquals(0, applied.getExitCode(), applied.getStderr());

        try (
            Connection connection = dataSource.getConnection();
            PreparedStatement insert = connection.prepareStatement(
                """
                    INSERT INTO items (id, label, tags, labels, ranks, states, codes, pads)
                    VALUES (1, 'Alpha', ARRAY['one', 'two', NULL], ARRAY['kept'], ARRAY[1, NULL],
                            ARRAY['happy', 'sad', NULL]::item_status[],
                            ARRAY['a1', 'b2', NULL], ARRAY['ab', 'cd', NULL]),
                           (2, 'Beta', ARRAY['three'], NULL, NULL, NULL, NULL, NULL)"""
            )
        ) {
            assertEquals(2, insert.executeUpdate());
        }

        Path generatedDirectory = tempDir.resolve("generated");

        generate(generatedDirectory);

        classesDirectory = compile(generatedDirectory, tempDir.resolve("classes"));
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    /**
     * Every element column carries the Java type of its array's element and is
     * nullable, because an element may be {@code NULL}, and a single non-null
     * column is returned as its own value rather than as a record.
     */
    @Test
    void shouldGenerateTheAnalyzedJavaTypeAndNullnessOfEachResult() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Object repository = newRepository(classLoader);

            for (Map.Entry<String, List<ExpectedColumn>> expected : EXPECTED_RESULTS.entrySet()) {
                String queryName = expected.getKey();
                Method method = method(repository, methodName(queryName));
                Class<?> result = resultType(method);
                List<ExpectedColumn> columns = expected.getValue();

                if (!result.isRecord()) {
                    assertEquals(1, columns.size(), queryName);

                    assertEquals(
                        columns.get(0).javaType(),
                        result.getSimpleName(),
                        queryName + " returns its single non-null column itself"
                    );

                    assertFalse(columns.get(0).nullable(), queryName);

                    continue;
                }

                assertEquals(
                    columns.stream()
                        .map(column -> column.name() + " " + column.javaType() + nullness(column))
                        .toList(),
                    components(result),
                    queryName + " result components"
                );
            }
        }
    }

    /**
     * PostgreSQL 16 reports for each result column of each query the type sqlcj
     * analyzed, so no element column states a type the database does not return.
     */
    @Test
    void shouldReadTheAnalyzedTypeFromPostgresForEachResultColumn() throws Exception {
        Map<String, String> statements = queryStatements();

        List<String> queryNames = new ArrayList<>(EXPECTED_RESULTS.keySet());

        queryNames.addAll(WRITES);

        assertEquals(
            queryNames,
            List.copyOf(statements.keySet()),
            "the fixture holds exactly the expected queries"
        );

        try (Connection connection = dataSource.getConnection()) {
            for (Map.Entry<String, List<ExpectedColumn>> expected : EXPECTED_RESULTS.entrySet()) {
                String queryName = expected.getKey();
                List<ExpectedColumn> columns = expected.getValue();

                assertEquals(
                    columns.stream()
                        .map(column -> column.alias() + " " + column.postgresType())
                        .toList(),
                    postgresColumns(
                        connection,
                        statements.get(queryName),
                        EXPECTED_PARAMETERS.getOrDefault(queryName, List.of())
                    ),
                    queryName + " result columns as PostgreSQL returns them"
                );
            }
        }
    }

    /**
     * Every query of the fixture runs through the generated repository: an
     * {@code unnest} source reads one row per element of every array, no row at
     * all for a {@code NULL} array, {@code null} for a {@code NULL} element, and
     * {@code null} for a row a {@code LEFT JOIN LATERAL} null-extends.
     */
    @Test
    void shouldExecuteEachQuery() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Object repository = newRepository(classLoader);

            assertEquals(
                List.of("one", "three", "null"),
                rows(repository, "listGivenTags", List.of(TAGS), "tag"),
                "a cast placeholder binds its list as one array to expand"
            );

            assertEquals(
                List.of("one", "three", "null"),
                rows(repository, "listAliasedTags", List.of(TAGS), "t"),
                "one array without a column list is read under the alias"
            );

            assertEquals(
                List.of("one 1", "three 2", "null null"),
                rows(repository, "listTagPairs", List.of(TAGS, RANKS), "tag", "rank"),
                "two arrays are read side by side, one column each"
            );

            assertEquals(
                List.of("one 1", "three 2", "null null"),
                rows(
                    repository,
                    "listPartlyNamedPairs",
                    List.of(TAGS, RANKS),
                    "tag",
                    "unnest"
                ),
                "a partial column list leaves the later column named after the function"
            );

            assertEquals(
                List.of("1 one", "1 two", "1 null", "2 three"),
                rows(repository, "listItemTags", "id", "tag"),
                "a column argument reads the array of every row"
            );

            assertEquals(
                List.of("1 1", "1 null"),
                rows(repository, "listItemRanks", "id", "rank"),
                "an element reads null where the array holds NULL, and a NULL array reads no row"
            );

            assertEquals(
                List.of("HAPPY", "SAD", "null"),
                rows(repository, "listItemStates", "state"),
                "an enum array expands its own declared enum type"
            );

            assertEquals(
                List.of("a1", "b2", "null"),
                rows(repository, "listItemCodes", "code"),
                "a varchar array expands a character varying element"
            );

            assertEquals(
                List.of("ab  ", "cd  ", "null"),
                rows(repository, "listItemPads", "pad"),
                "a blank-padded array expands a blank-padded element"
            );

            assertEquals(
                List.of("1 kept", "2 null"),
                rows(repository, "listOptionalLabels", "id", "label"),
                "a LEFT JOIN LATERAL reads null for the row whose array is NULL"
            );

            assertEquals(
                List.of("Alpha", "Beta"),
                invoke(repository, "listWantedLabels", TAGS),
                "a WITH body reads the source and joins its rows"
            );

            assertEquals(
                List.of("one", "three", "null"),
                rows(repository, "listSubqueryTags", List.of(TAGS), "tag"),
                "a subquery source reads the source"
            );

            assertEquals(
                List.of("one 1", "three 2", "null null"),
                rows(repository, "listQuotedPairs", List.of(TAGS, RANKS), "tag", "rank"),
                "a wildcard reads each column a delimited column list names as it is spelled"
            );
        }
    }

    /**
     * Every write of the fixture runs through the generated repository and
     * reads the rows its array expands: an {@code INSERT ... SELECT} inserts one
     * row per element, an {@code UPDATE ... FROM} changes the rows the elements
     * match, and a {@code DELETE ... USING} deletes them again, which leaves the
     * rows every other test reads as they were.
     */
    @Test
    void shouldExecuteEachWrite() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Object repository = newRepository(classLoader);

            invoke(repository, "copyItems", WRITTEN_IDS);

            assertEquals(
                List.of("Beta"),
                labels(WRITTEN_IDS),
                "an INSERT ... SELECT inserts one row per element"
            );

            invoke(repository, "renameItems", WRITTEN_IDS);

            assertEquals(
                List.of("Gamma"),
                labels(WRITTEN_IDS),
                "an UPDATE ... FROM changes the rows the elements match"
            );

            invoke(repository, "deleteItems", WRITTEN_IDS);

            assertEquals(
                List.of(),
                labels(WRITTEN_IDS),
                "a DELETE ... USING deletes the rows the elements match"
            );
        }
    }

    /** The labels of the items of the given identities, in identity order. */
    private List<String> labels(List<Long> ids) throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            PreparedStatement select = connection.prepareStatement(
                "SELECT label FROM items WHERE id = ANY (?) ORDER BY id"
            )
        ) {
            select.setArray(1, connection.createArrayOf("int8", ids.toArray()));

            List<String> labels = new ArrayList<>();

            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    labels.add(rows.getString(1));
                }
            }

            return labels;
        }
    }

    /**
     * Every parameter of the fixture is one whole list bound as one server
     * array, which is the Java type a cast array placeholder states wherever it
     * stands.
     */
    @Test
    void shouldGenerateTheAnalyzedJavaTypeOfEachParameter() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Object repository = newRepository(classLoader);
            List<String> queryNames = new ArrayList<>(EXPECTED_RESULTS.keySet());

            queryNames.addAll(WRITES);

            for (String queryName : queryNames) {
                Method method = method(repository, methodName(queryName));

                assertEquals(
                    EXPECTED_PARAMETERS.getOrDefault(queryName, List.of()).stream()
                        .map(ExpectedParameter::javaType)
                        .toList(),
                    Arrays.stream(method.getParameterTypes())
                        .map(Class::getSimpleName)
                        .toList(),
                    queryName + " method parameters"
                );
            }
        }
    }

    /**
     * The result each query of the fixture returns, in the order the fixture
     * writes its queries and its columns.
     */
    private static Map<String, List<ExpectedColumn>> expectedResults() {
        Map<String, List<ExpectedColumn>> results = new LinkedHashMap<>();

        results.put("ListGivenTags", List.of(textColumn("tag")));

        results.put("ListAliasedTags", List.of(textColumn("t")));

        results.put("ListTagPairs", List.of(textColumn("tag"), integerColumn("rank")));

        results.put(
            "ListPartlyNamedPairs",
            List.of(textColumn("tag"), integerColumn("unnest"))
        );

        results.put("ListItemTags", List.of(identityColumn(), textColumn("tag")));

        results.put("ListItemRanks", List.of(identityColumn(), integerColumn("rank")));

        results.put(
            "ListItemStates",
            List.of(new ExpectedColumn("state", "ItemStatus", true, "state", "item_status"))
        );

        results.put(
            "ListItemCodes",
            List.of(new ExpectedColumn("code", "String", true, "code", "varchar"))
        );

        results.put(
            "ListItemPads",
            List.of(new ExpectedColumn("pad", "String", true, "pad", "bpchar"))
        );

        results.put("ListOptionalLabels", List.of(identityColumn(), textColumn("label")));

        results.put(
            "ListWantedLabels",
            List.of(new ExpectedColumn("label", "String", false, "label", "text"))
        );

        results.put("ListSubqueryTags", List.of(textColumn("tag")));

        results.put(
            "ListQuotedPairs",
            List.of(
                new ExpectedColumn("tag", "String", true, "Tag", "text"),
                new ExpectedColumn("rank", "Integer", true, "Rank", "int4")
            )
        );

        return results;
    }

    /**
     * One expected element column of a {@code text} array, whose alias is its
     * own name and which is nullable as every element column is.
     */
    private static ExpectedColumn textColumn(String name) {
        return new ExpectedColumn(name, "String", true, name, "text");
    }

    /** One expected element column of an {@code integer} array. */
    private static ExpectedColumn integerColumn(String name) {
        return new ExpectedColumn(name, "Integer", true, name, "int4");
    }

    /** The expected {@code id} column of the row an unnest source reads with. */
    private static ExpectedColumn identityColumn() {
        return new ExpectedColumn("id", "Long", false, "id", "int8");
    }

    /**
     * The parameters of each query of the fixture that binds one, in logical
     * order: the Java type the generated method declares and the array every
     * test binds there.
     */
    private static Map<String, List<ExpectedParameter>> expectedParameters() {
        Map<String, List<ExpectedParameter>> parameters = new LinkedHashMap<>();

        ExpectedParameter tags = new ExpectedParameter("List", "text", TAGS.toArray());
        ExpectedParameter ranks = new ExpectedParameter("List", "int4", RANKS.toArray());
        ExpectedParameter ids = new ExpectedParameter("List", "int8", WRITTEN_IDS.toArray());

        parameters.put("ListGivenTags", List.of(tags));
        parameters.put("ListAliasedTags", List.of(tags));
        parameters.put("ListTagPairs", List.of(tags, ranks));
        parameters.put("ListPartlyNamedPairs", List.of(tags, ranks));
        parameters.put("ListWantedLabels", List.of(tags));
        parameters.put("ListSubqueryTags", List.of(tags));
        parameters.put("ListQuotedPairs", List.of(tags, ranks));
        parameters.put("CopyItems", List.of(ids));
        parameters.put("RenameItems", List.of(ids));
        parameters.put("DeleteItems", List.of(ids));

        return parameters;
    }

    /**
     * The statement of each query of the fixture, in query order, written with
     * the {@code ?} the executed statement binds in place of each placeholder.
     */
    private Map<String, String> queryStatements() throws Exception {
        Map<String, String> statements = new LinkedHashMap<>();

        for (Query query : new QueryParser().parse(Files.readString(queries())).queries()) {
            statements.put(query.name(), query.sql().replaceAll("\\$\\d+", "?"));
        }

        return statements;
    }

    /**
     * The result columns PostgreSQL returns for one statement, each as its
     * label and the type name the driver reports, read by executing the
     * statement with each of its parameters bound as the runtime binds it,
     * which is one server array per list.
     */
    private List<String> postgresColumns(
        Connection connection,
        String sql,
        List<ExpectedParameter> parameters
    ) throws Exception {
        if (parameters.isEmpty()) {
            try (
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)
            ) {
                return columnTypes(rows.getMetaData());
            }
        }

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            assertEquals(parameters.size(), placeholders(sql), sql);

            for (int parameter = 1; parameter <= parameters.size(); parameter++) {
                ExpectedParameter bound = parameters.get(parameter - 1);

                statement.setArray(
                    parameter,
                    connection.createArrayOf(bound.elementType(), bound.elements())
                );
            }

            try (ResultSet rows = statement.executeQuery()) {
                return columnTypes(rows.getMetaData());
            }
        }
    }

    /** Each result column of one statement, as its label and the driver's type. */
    private List<String> columnTypes(ResultSetMetaData metaData) throws Exception {
        List<String> columns = new ArrayList<>();

        for (int column = 1; column <= metaData.getColumnCount(); column++) {
            columns.add(metaData.getColumnLabel(column) + " " + metaData.getColumnTypeName(column));
        }

        return columns;
    }

    private int placeholders(String sql) {
        return (int) sql.chars()
            .filter(character -> character == '?')
            .count();
    }

    /** The components of one generated result record, each with its nullness. */
    private List<String> components(Class<?> recordClass) {
        return Arrays.stream(recordClass.getRecordComponents())
            .map(
                component -> component.getName()
                    + " "
                    + component.getType().getSimpleName()
                    + (nullable(component) ? " nullable" : " non-null")
            )
            .toList();
    }

    private boolean nullable(RecordComponent component) {
        AnnotatedType type = component.getAnnotatedType();

        return type.getAnnotation(Nullable.class) != null;
    }

    private String nullness(ExpectedColumn column) {
        return column.nullable()
            ? " nullable"
            : " non-null";
    }

    /**
     * The result type one generated method returns, which is the type argument
     * of a {@code List} or an {@code Optional} and the returned type itself
     * otherwise.
     */
    private Class<?> resultType(Method method) {
        Type returned = method.getGenericReturnType();

        return returned instanceof ParameterizedType parameterized
            ? (Class<?>) parameterized.getActualTypeArguments()[0]
            : method.getReturnType();
    }

    /** The generated method name of one query, which lowercases its first letter. */
    private String methodName(String queryName) {
        return Character.toLowerCase(queryName.charAt(0)) + queryName.substring(1);
    }

    /**
     * The named components of every row one generated read returns, each row
     * written as its component values separated by a space, so that a
     * {@code null} is read as such.
     */
    private List<String> rows(
        Object repository,
        String methodName,
        String... componentNames
    ) throws Exception {
        return rows(repository, methodName, List.of(), componentNames);
    }

    /** The named components of every row one generated read of arguments returns. */
    private List<String> rows(
        Object repository,
        String methodName,
        List<Object> arguments,
        String... componentNames
    ) throws Exception {
        List<String> rows = new ArrayList<>();

        for (Object row : (List<?>) invoke(repository, methodName, arguments.toArray())) {
            rows.add(values(row, componentNames));
        }

        return rows;
    }

    /**
     * The named components of one generated row, separated by a space, so that
     * a {@code null} is read as such.
     */
    private String values(Object row, String... componentNames) throws Exception {
        List<String> values = new ArrayList<>();

        for (String componentName : componentNames) {
            values.add(String.valueOf(component(row, componentName)));
        }

        return String.join(" ", values);
    }

    /** Generates the one repository of the fixture's query group. */
    private static void generate(Path generatedDirectory) throws Exception {
        Config config = new Config(
            List.of(
                new SqlConfig(
                    GROUP,
                    List.of(schema().toString()),
                    queries().toString()
                )
            ),
            new JavaConfig(generatedDirectory.toString(), "generated")
        );

        new SqlcjCompiler().compile(config, queries().resolveSibling("sqlcj.yaml"));

        assertTrue(
            Files.exists(
                generatedDirectory.resolve("generated/repositories/" + GROUP + "Repository.java")
            )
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

    private static Path schema() throws Exception {
        return resource("schema.sql");
    }

    private static Path queries() throws Exception {
        return resource("queries.sql");
    }

    /** One fixture of the function sources, from the test classpath. */
    private static Path resource(String name) throws Exception {
        URL url = FunctionSourcesIntegrationTest.class.getResource("/function-sources/" + name);

        assertNotNull(url, "missing function source fixture: " + name);

        return Paths.get(url.toURI());
    }

    private URLClassLoader classLoader() throws Exception {
        return new URLClassLoader(
            new URL[] { classesDirectory.toUri().toURL() },
            getClass().getClassLoader()
        );
    }

    private Object newRepository(URLClassLoader classLoader) throws Exception {
        Class<?> generatedClass = Class.forName(
            "generated.repositories." + GROUP + "Repository",
            true,
            classLoader
        );

        Constructor<?> constructor = generatedClass.getConstructors()[0];

        return constructor.newInstance(new JdbcQueryExecutor(dataSource));
    }

    /** One generated repository method, which has one name of its own. */
    private Method method(Object repository, String methodName) {
        for (Method method : repository.getClass().getMethods()) {
            if (method.getName().equals(methodName)) {
                return method;
            }
        }

        return fail("missing generated method: " + methodName);
    }

    private Object invoke(Object repository, String methodName, Object... arguments)
        throws Exception {
        return method(repository, methodName).invoke(repository, arguments);
    }

    private @Nullable Object component(Object record, String componentName) throws Exception {
        return record
            .getClass()
            .getMethod(componentName)
            .invoke(record);
    }

    /**
     * One expected result column: the generated component name, the generated
     * Java type, whether it is nullable, the alias the statement selects it
     * under, and the type name the driver reports for it.
     */
    private record ExpectedColumn(
        String name,
        String javaType,
        boolean nullable,
        String alias,
        String postgresType
    ) {
    }

    /**
     * One expected parameter: the Java type the generated method declares for
     * it, and the server array every test of this fixture binds at it, as its
     * PostgreSQL element type and its elements.
     */
    private record ExpectedParameter(String javaType, String elementType, Object[] elements) {
    }
}
