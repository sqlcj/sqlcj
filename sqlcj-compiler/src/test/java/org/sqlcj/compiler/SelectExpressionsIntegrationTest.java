package org.sqlcj.compiler;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.TestPostgres;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryParser;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.PostgreSQLContainer;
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
 * Proves that every select-list literal, boolean expression, concatenation,
 * arithmetic expression, {@code CASE}, scalar subquery, {@code jsonb} element
 * access, aggregate with {@code OVER}, and {@code unnest} this subset types compiles without a cast, that an uncast
 * placeholder written as {@code = ANY} or {@code <> ALL} of an array column
 * binds that column's element type, and that each carries the type and the
 * nullness
 * PostgreSQL 16 returns: the fixture's queries generate a repository that
 * compiles, each result's Java type and nullness is asserted, the driver reports
 * for each result column the type sqlcj analyzed, every query runs against a
 * migrated PostgreSQL 16 database, and each nullable form reads {@code null} for
 * the one row whose columns are {@code NULL}.
 *
 * <p>It proves as well that a catalogue call and a whole-item {@code EXISTS}
 * written without an alias take the column label PostgreSQL 16 reports for
 * them, at the top level and read through a wildcard of a derived source alike,
 * and that each generated Java name follows that label.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class SelectExpressionsIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    /** The configured query-group name, which generates its repository. */
    private static final String GROUP = "SelectExpressions";

    /** The schema file inside the database container. */
    private static final String CONTAINER_SCHEMA = "/tmp/select-expressions-schema.sql";

    /**
     * The result of each query of the fixture: its component name in Java, the
     * generated Java type, whether it is nullable, the alias the statement
     * selects it under, and the type name the driver reports for it.
     */
    private static final Map<String, List<ExpectedColumn>> EXPECTED_RESULTS = expectedResults();

    /**
     * The parameters each query of the fixture binds, in logical order, with
     * the value every test binds at each of them.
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
     * three rows the queries read — one of full values, one whose every
     * nullable column is {@code NULL}, and one of full values again — and
     * generates and compiles the repository of the fixture's queries.
     */
    @BeforeAll
    static void migrateAndGenerate() throws Exception {
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();

        PGSimpleDataSource expressionDataSource = new PGSimpleDataSource();

        expressionDataSource.setUrl(postgres.getJdbcUrl());
        expressionDataSource.setUser(postgres.getUsername());
        expressionDataSource.setPassword(postgres.getPassword());

        dataSource = expressionDataSource;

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
                    INSERT INTO items
                        (id, label, note, name, code, pad, handle, nickname,
                         score, rating, active, flagged, document, extra,
                         tags, topics, labels, ranks)
                    VALUES (1, 'Alpha', 'Alpha note', 'Ann', 'AN', 'abcd', 'ann', 'annie',
                            1, 1, true, true,
                            '{"kind": "a"}', '{"kind": "a"}',
                            ARRAY['kind'], ARRAY['kind', 'other'], ARRAY['kind'],
                            ARRAY[1, NULL]),
                           (2, 'Beta', NULL, 'Bob', NULL, 'efgh', 'bob', NULL,
                            2, NULL, false, NULL,
                            '{"kind": "a"}', NULL,
                            ARRAY['kind'], ARRAY['kind'], NULL,
                            NULL),
                           (3, 'Gamma', 'Gamma note', 'Cat', 'CT', 'ijkl', 'cat', 'kitty',
                            3, 3, true, false,
                            '{"kind": "a"}', '{"other": "b"}',
                            ARRAY['kind'], ARRAY['kind'], ARRAY['other'],
                            ARRAY[3])"""
            )
        ) {
            assertEquals(3, insert.executeUpdate());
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
     * Every result column of the fixture's queries carries the Java type and
     * the nullness this subset states for its form, and a single non-null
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
     * analyzed, so no typed form states a type the database does not return.
     */
    @Test
    void shouldReadTheAnalyzedTypeFromPostgresForEachResultColumn() throws Exception {
        Map<String, String> statements = queryStatements();

        assertEquals(
            EXPECTED_RESULTS.keySet(),
            statements.keySet(),
            "the fixture holds exactly the expected queries"
        );

        try (Connection connection = dataSource.getConnection()) {
            for (Map.Entry<String, String> statement : statements.entrySet()) {
                String queryName = statement.getKey();

                if (queryName.equals("SelectNewerLiterals") && TestPostgres.VERSION < 16) {
                    continue;
                }

                List<ExpectedColumn> columns = EXPECTED_RESULTS.get(queryName);

                assertEquals(
                    columns.stream()
                        .map(column -> column.alias() + " " + column.postgresType())
                        .toList(),
                    postgresColumns(
                        connection,
                        statement.getValue(),
                        EXPECTED_PARAMETERS.getOrDefault(queryName, List.of())
                    ),
                    queryName + " result columns as PostgreSQL returns them"
                );
            }
        }
    }

    /**
     * Every query of the fixture runs through the generated repository: each
     * literal reads its own value, each non-null form reads a value for every
     * row, and each nullable form reads {@code null} for the one row whose
     * columns are {@code NULL}.
     */
    @Test
    void shouldExecuteEachQuery() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Object repository = newRepository(classLoader);

            Object literals = invoke(repository, "selectLiterals");

            assertEquals(
                "1 3000000000 100000000000000000000 1.5 1000"
                    + " -1 -2147483648 x true false",
                values(
                    literals,
                    "small",
                    "big",
                    "huge",
                    "fraction",
                    "exponent",
                    "negative",
                    "leastInteger",
                    "textValue",
                    "yes",
                    "no"
                ),
                "each literal reads the value PostgreSQL reads it as"
            );

            if (TestPostgres.VERSION >= 16) {
                assertEquals(
                    "2147483648 5000000000",
                    values(invoke(repository, "selectNewerLiterals"), "hexadecimal", "separated")
                );
            }

            assertEquals(
                List.of(
                    "true true true true true true true false true false true false true"
                        + " true true true true true",
                    "true true false false false true false true false true false true false"
                        + " true true true true true",
                    "true true false false false true true false true false true false true"
                        + " true true true true true"
                ),
                rows(
                    repository,
                    "checkItems",
                    "positive",
                    "numbered",
                    "matched",
                    "prefixed",
                    "looselyPrefixed",
                    "ranged",
                    "listed",
                    "unnoted",
                    "noted",
                    "differs",
                    "same",
                    "inactive",
                    "activeAndPositive",
                    "keyed",
                    "anyKeyed",
                    "covers",
                    "contained",
                    "overlaps"
                ),
                "a form over NOT NULL operands reads a value for every row"
            );

            assertEquals(
                List.of(
                    "true true true true true false true true true",
                    "null null null null null null null null null",
                    "true false false true true true false false false"
                ),
                rows(
                    repository,
                    "checkNullableItems",
                    "positive",
                    "prefixed",
                    "matched",
                    "listed",
                    "either",
                    "unflagged",
                    "keyed",
                    "covers",
                    "overlaps"
                ),
                "a form over a nullable operand reads null for the row of NULLs"
            );

            assertEquals(
                List.of(
                    "true true false true false",
                    "false null null null null",
                    "true true false true false"
                ),
                rows(
                    repository,
                    "checkQuantified",
                    "anyScore",
                    "anyRating",
                    "allRating",
                    "listedRating",
                    "highestRating"
                ),
                "a quantified form reads null where its own value is NULL"
            );

            assertEquals(
                List.of("true true", "true true", "true true"),
                rows(
                    repository,
                    "checkExistence",
                    List.of("Nothing"),
                    "present",
                    "absent"
                ),
                "an EXISTS reads true or false for every row"
            );

            assertEquals(
                List.of("1 false", "2 true", "3 true"),
                rows(repository, "checkAbove", List.of(1), "id", "above"),
                "a placeholder compared with a column binds that column's type"
            );

            assertEquals(
                List.of(true, true, true, false, false, false),
                ((List<?>) invoke(repository, "listFlags")).stream()
                    .sorted((left, right) -> Boolean.compare((Boolean) right, (Boolean) left))
                    .toList(),
                "a set operation reads one literal per branch"
            );

            assertEquals(
                List.of(true, true, true),
                invoke(repository, "listScored"),
                "a WITH body a column list names needs no alias of its own"
            );

            assertEquals(
                List.of("true", "null", "true"),
                rows(repository, "listDerived", "rated"),
                "a derived source exposes the column its own item named"
            );

            assertEquals(
                List.of(
                    "AlphaAnn abcdann Alphax AlphaAnnann 1Alpha alphax"
                        + " AlphaAlpha note AnnAN annannie null",
                    "BetaBob efghbob Betax BetaBobbob 2Beta betax null null null null",
                    "GammaCat ijklcat Gammax GammaCatcat 3Gamma gammax"
                        + " GammaGamma note CatCT catkitty null"
                ),
                rows(
                    repository,
                    "concatenateItems",
                    "labelled",
                    "padded",
                    "suffixed",
                    "joined",
                    "scored",
                    "cased",
                    "noted",
                    "coded",
                    "nicknamed",
                    "nulled"
                ),
                "a concatenation of a nullable operand reads null for the row of NULLs"
            );

            assertEquals(
                List.of(
                    "yes Alpha Ann abcd Ann ann 1 one Alpha Alpha",
                    "no Bob Beta Bob efgh other 2.5 other null null",
                    "yes Gamma Cat ijkl Cat cat 3 other Gamma Gamma note"
                ),
                rows(
                    repository,
                    "classifyItems",
                    List.of(1),
                    "verdict",
                    "named",
                    "texted",
                    "padded",
                    "blanked",
                    "handled",
                    "weighted",
                    "counted",
                    "matched",
                    "compared"
                ),
                "a CASE without an ELSE and one of a nullable result read null"
            );

            assertEquals(
                List.of(
                    "3 3 Alpha Alpha note abcd Alpha null",
                    "3 3 Beta null abcd Alpha null",
                    "3 3 Gamma Gamma note abcd Alpha null"
                ),
                rows(
                    repository,
                    "summariseItems",
                    List.of(2L),
                    "total",
                    "highest",
                    "ownLabel",
                    "ownNote",
                    "firstPad",
                    "anyLabel",
                    "pickedNote"
                ),
                "a scalar subquery reads null where its own row holds NULL"
            );

            assertEquals(
                List.of(
                    "\"a\" null \"a\" null \"a\"",
                    "\"a\" null \"a\" null null",
                    "\"a\" null \"a\" null null"
                ),
                rows(
                    repository,
                    "readDocuments",
                    "kind",
                    "element",
                    "kindPath",
                    "nested",
                    "extraKind"
                ),
                "a jsonb element access reads null for a key, an index, or a path it does not hold"
            );

            assertEquals(
                List.of("kind", "kind", "kind"),
                rows(repository, "unnestTags", "tag"),
                "unnest reads one row per element of every array"
            );

            assertEquals(
                List.of("1", "null", "3"),
                rows(repository, "unnestRanks", "ranked"),
                "unnest reads null for a NULL element and no row for a NULL array"
            );

            assertEquals(
                List.of(
                    "alpha Alpha lpha Alph Alpha note 1 1 Alpha 1 true",
                    "beta Beta Beta Bet Beta 2 2 null 2 true",
                    "gamma Gamma Gamma Gamm Gamma note 3 3 Gamma 3 true"
                ),
                rows(
                    repository,
                    "nameCatalogueCalls",
                    "lower",
                    "btrim",
                    "ltrim",
                    "rtrim",
                    "coalesce",
                    "greatest",
                    "least",
                    "nullif",
                    "rowNumber",
                    "exists"
                ),
                "a catalogue call and an EXISTS read their own value under PostgreSQL's name"
            );

            assertEquals(
                List.of("alpha true", "beta true", "gamma true"),
                rows(repository, "listNamedDerived", "lower", "exists"),
                "a wildcard of a derived source reads each item under PostgreSQL's name"
            );

            assertEquals(
                List.of(
                    "2 1 0 1 1.5 2 4 0 2 0",
                    "3 4 1 0 3.0 null null 2 0 0",
                    "4 9 1 1 4.5 6 12 0 4 0"
                ),
                rows(
                    repository,
                    "calculateItems",
                    "next",
                    "product",
                    "half",
                    "remainder",
                    "weighted",
                    "rated",
                    "doubled",
                    "rest",
                    "chosen",
                    "days"
                ),
                "arithmetic on a nullable operand reads null for the row of NULLs"
            );

            assertEquals(
                List.of("3 2 1 Alpha 1 2 -5", "3 2 3 Alpha null 2 -4", "3 2 6 Alpha 3 2 -3"),
                rows(
                    repository,
                    "totalItems",
                    "count",
                    "rated",
                    "running",
                    "firstLabel",
                    "ownRating",
                    "others",
                    "difference"
                ),
                "an aggregate with OVER reads one value for every row"
            );

            assertEquals("3", values(invoke(repository, "summariseScores"), "above"));

            assertEquals(
                List.of(1L, 2L, 3L),
                invoke(repository, "listTagged", "kind"),
                "a placeholder typed by = ANY binds the array's element type"
            );

            assertEquals(
                List.of("1 false", "2 null", "3 true"),
                rows(repository, "checkUnranked", List.of(1), "id", "unranked"),
                "a placeholder typed by <> ALL reads null where the array itself is NULL"
            );
        }
    }

    /**
     * Every parameter of the fixture carries the Java type the column it is
     * compared with states, which an uncast placeholder written inside a
     * boolean select item takes from that comparison alone.
     */
    @Test
    void shouldGenerateTheAnalyzedJavaTypeOfEachParameter() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Object repository = newRepository(classLoader);

            for (String queryName : EXPECTED_RESULTS.keySet()) {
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

        results.put(
            "SelectLiterals",
            List.of(
                new ExpectedColumn("small", "Integer", false, "small", "int4"),
                new ExpectedColumn("big", "Long", false, "big", "int8"),
                new ExpectedColumn("huge", "BigDecimal", false, "huge", "numeric"),
                new ExpectedColumn("fraction", "BigDecimal", false, "fraction", "numeric"),
                new ExpectedColumn("exponent", "BigDecimal", false, "exponent", "numeric"),
                new ExpectedColumn("negative", "Integer", false, "negative", "int4"),
                new ExpectedColumn("leastInteger", "Integer", false, "least_integer", "int4"),
                new ExpectedColumn("textValue", "String", false, "text_value", "text"),
                new ExpectedColumn("yes", "Boolean", false, "yes", "bool"),
                new ExpectedColumn("no", "Boolean", false, "no", "bool")
            )
        );

        results.put(
            "SelectNewerLiterals",
            List.of(
                new ExpectedColumn("hexadecimal", "Long", false, "hexadecimal", "int8"),
                new ExpectedColumn("separated", "Long", false, "separated", "int8")
            )
        );

        results.put(
            "CheckItems",
            List.of(
                booleanColumn("positive", false),
                booleanColumn("numbered", false),
                booleanColumn("matched", false),
                booleanColumn("prefixed", false),
                new ExpectedColumn("looselyPrefixed", "Boolean", false, "loosely_prefixed", "bool"),
                booleanColumn("ranged", false),
                booleanColumn("listed", false),
                booleanColumn("unnoted", false),
                booleanColumn("noted", false),
                booleanColumn("differs", false),
                booleanColumn("same", false),
                booleanColumn("inactive", false),
                new ExpectedColumn(
                    "activeAndPositive",
                    "Boolean",
                    false,
                    "active_and_positive",
                    "bool"
                ),
                booleanColumn("keyed", false),
                new ExpectedColumn("anyKeyed", "Boolean", false, "any_keyed", "bool"),
                booleanColumn("covers", false),
                booleanColumn("contained", false),
                booleanColumn("overlaps", false)
            )
        );

        results.put(
            "CheckNullableItems",
            List.of(
                booleanColumn("positive", true),
                booleanColumn("prefixed", true),
                booleanColumn("matched", true),
                booleanColumn("listed", true),
                booleanColumn("either", true),
                booleanColumn("unflagged", true),
                booleanColumn("keyed", true),
                booleanColumn("covers", true),
                booleanColumn("overlaps", true)
            )
        );

        results.put(
            "CheckQuantified",
            List.of(
                new ExpectedColumn("anyScore", "Boolean", true, "any_score", "bool"),
                new ExpectedColumn("anyRating", "Boolean", true, "any_rating", "bool"),
                new ExpectedColumn("allRating", "Boolean", true, "all_rating", "bool"),
                new ExpectedColumn("listedRating", "Boolean", true, "listed_rating", "bool"),
                new ExpectedColumn("highestRating", "Boolean", true, "highest_rating", "bool")
            )
        );

        results.put(
            "CheckExistence",
            List.of(booleanColumn("present", false), booleanColumn("absent", false))
        );

        results.put(
            "CheckAbove",
            List.of(
                new ExpectedColumn("id", "Long", false, "id", "int8"),
                booleanColumn("above", false)
            )
        );

        results.put("ListFlags", List.of(booleanColumn("flag", false)));

        results.put("ListScored", List.of(booleanColumn("positive", false)));

        results.put("ListDerived", List.of(booleanColumn("rated", true)));

        results.put(
            "ConcatenateItems",
            List.of(
                textColumn("labelled", false),
                textColumn("padded", false),
                textColumn("suffixed", false),
                textColumn("joined", false),
                textColumn("scored", false),
                textColumn("cased", false),
                textColumn("noted", true),
                textColumn("coded", true),
                textColumn("nicknamed", true),
                textColumn("nulled", true)
            )
        );

        results.put(
            "ClassifyItems",
            List.of(
                textColumn("verdict", false),
                new ExpectedColumn("named", "String", false, "named", "varchar"),
                textColumn("texted", false),
                new ExpectedColumn("padded", "String", false, "padded", "varchar"),
                new ExpectedColumn("blanked", "String", false, "blanked", "bpchar"),
                new ExpectedColumn("handled", "String", false, "handled", "citext"),
                new ExpectedColumn("weighted", "BigDecimal", false, "weighted", "numeric"),
                textColumn("counted", false),
                textColumn("matched", true),
                textColumn("compared", true)
            )
        );

        results.put(
            "SummariseItems",
            List.of(
                new ExpectedColumn("total", "Long", true, "total", "int8"),
                new ExpectedColumn("highest", "Integer", true, "highest", "int4"),
                new ExpectedColumn("ownLabel", "String", true, "own_label", "text"),
                new ExpectedColumn("ownNote", "String", true, "own_note", "text"),
                new ExpectedColumn("firstPad", "String", true, "first_pad", "bpchar"),
                new ExpectedColumn("anyLabel", "String", true, "any_label", "text"),
                new ExpectedColumn("pickedNote", "String", true, "picked_note", "text")
            )
        );

        results.put(
            "ReadDocuments",
            List.of(
                jsonbColumn("kind", "kind"),
                jsonbColumn("element", "element"),
                jsonbColumn("kindPath", "kind_path"),
                jsonbColumn("nested", "nested"),
                jsonbColumn("extraKind", "extra_kind")
            )
        );

        results.put("UnnestTags", List.of(textColumn("tag", true)));

        results.put(
            "UnnestRanks",
            List.of(new ExpectedColumn("ranked", "Integer", true, "ranked", "int4"))
        );

        results.put(
            "NameCatalogueCalls",
            List.of(
                textColumn("lower", false),
                textColumn("btrim", false),
                textColumn("ltrim", false),
                textColumn("rtrim", false),
                textColumn("md5", false),
                textColumn("coalesce", false),
                new ExpectedColumn("greatest", "Integer", false, "greatest", "int4"),
                new ExpectedColumn("least", "Integer", false, "least", "int4"),
                textColumn("nullif", true),
                new ExpectedColumn("extract", "BigDecimal", false, "extract", "numeric"),
                new ExpectedColumn("currentDate", "LocalDate", false, "current_date", "date"),
                new ExpectedColumn("rowNumber", "Long", false, "row_number", "int8"),
                booleanColumn("exists", false)
            )
        );

        results.put(
            "ListNamedDerived",
            List.of(textColumn("lower", false), booleanColumn("exists", false))
        );

        results.put(
            "CalculateItems",
            List.of(
                new ExpectedColumn("next", "Integer", false, "next", "int4"),
                new ExpectedColumn("product", "Long", false, "product", "int8"),
                new ExpectedColumn("half", "Integer", false, "half", "int4"),
                new ExpectedColumn("remainder", "Integer", false, "remainder", "int4"),
                new ExpectedColumn("weighted", "BigDecimal", false, "weighted", "numeric"),
                new ExpectedColumn("rated", "Integer", true, "rated", "int4"),
                new ExpectedColumn("doubled", "Integer", true, "doubled", "int4"),
                new ExpectedColumn("rest", "Integer", false, "rest", "int4"),
                new ExpectedColumn("chosen", "Integer", false, "chosen", "int4"),
                new ExpectedColumn("days", "Integer", false, "days", "int4"),
                new ExpectedColumn("due", "LocalDate", false, "due", "date"),
                new ExpectedColumn("elapsed", "SqlInterval", false, "elapsed", "interval")
            )
        );

        results.put(
            "TotalItems",
            List.of(
                new ExpectedColumn("count", "Long", false, "count", "int8"),
                new ExpectedColumn("rated", "Long", false, "rated", "int8"),
                new ExpectedColumn("running", "Long", true, "running", "int8"),
                new ExpectedColumn("average", "BigDecimal", true, "average", "numeric"),
                new ExpectedColumn("firstLabel", "String", true, "first_label", "text"),
                new ExpectedColumn("ownRating", "Integer", true, "own_rating", "int4"),
                new ExpectedColumn("others", "Long", false, "others", "int8"),
                new ExpectedColumn("difference", "Long", true, "difference", "int8")
            )
        );

        results.put(
            "SummariseScores",
            List.of(new ExpectedColumn("above", "Long", true, "above", "int8"))
        );

        results.put(
            "ListTagged",
            List.of(new ExpectedColumn("id", "Long", false, "id", "int8"))
        );

        results.put(
            "CheckUnranked",
            List.of(
                new ExpectedColumn("id", "Long", false, "id", "int8"),
                booleanColumn("unranked", true)
            )
        );

        return results;
    }

    /**
     * One expected {@code jsonb} result column, which every element access is,
     * and which is always nullable.
     */
    private static ExpectedColumn jsonbColumn(String name, String alias) {
        return new ExpectedColumn(name, "String", true, alias, "jsonb");
    }

    /** One expected {@code text} result column whose alias is its own name. */
    private static ExpectedColumn textColumn(String name, boolean nullable) {
        return new ExpectedColumn(name, "String", nullable, name, "text");
    }

    /** One expected {@code boolean} result column whose alias is its own name. */
    private static ExpectedColumn booleanColumn(String name, boolean nullable) {
        return new ExpectedColumn(name, "Boolean", nullable, name, "bool");
    }

    /**
     * The parameters of each query of the fixture that binds one, in logical
     * order: the Java type the generated method declares and the value every
     * test binds there, which is a value the position accepts.
     */
    private static Map<String, List<ExpectedParameter>> expectedParameters() {
        Map<String, List<ExpectedParameter>> parameters = new LinkedHashMap<>();

        parameters.put("CheckExistence", List.of(new ExpectedParameter("String", "Nothing")));
        parameters.put("CheckAbove", List.of(new ExpectedParameter("Integer", 1)));
        parameters.put("ClassifyItems", List.of(new ExpectedParameter("Integer", 1)));
        parameters.put("SummariseItems", List.of(new ExpectedParameter("Long", 2L)));
        parameters.put("ListTagged", List.of(new ExpectedParameter("String", "kind")));
        parameters.put("CheckUnranked", List.of(new ExpectedParameter("Integer", 1)));

        return parameters;
    }

    /**
     * The statement of each query of the fixture, in query order, written with
     * the {@code ?} the executed statement binds in place of each placeholder.
     */
    private Map<String, String> queryStatements() throws Exception {
        Map<String, String> statements = new LinkedHashMap<>();

        for (Query query : new QueryParser().parse(Files.readString(queries())).queries()) {
            statements.put(query.name(), query.sql().replace("$1", "?"));
        }

        return statements;
    }

    /**
     * The result columns PostgreSQL returns for one statement, each as its
     * label and the type name the driver reports, read by executing the
     * statement with the analyzed value of each of its parameters bound as the
     * runtime binds it.
     *
     * <p>A statement that binds no parameter runs as a plain statement, because
     * the JSONB key operators {@code ?}, {@code ?|}, and {@code ?&} are no
     * parameter marker; the generated repository escapes them for JDBC itself.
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
                statement.setObject(parameter, parameters.get(parameter - 1).value());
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

    /** One fixture of the select-list expressions, from the test classpath. */
    private static Path resource(String name) throws Exception {
        URL url = SelectExpressionsIntegrationTest.class.getResource(
            "/select-expressions/" + name
        );

        assertNotNull(url, "missing select expression fixture: " + name);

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
     * it, and the value every test of this fixture binds at it.
     */
    private record ExpectedParameter(String javaType, Object value) {
    }
}
