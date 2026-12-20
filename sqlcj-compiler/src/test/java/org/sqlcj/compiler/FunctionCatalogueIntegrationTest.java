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
import org.sqlcj.runtime.type.SqlInterval;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Proves that every row and form of the function catalogue compiles without a
 * cast and carries the type and the nullness PostgreSQL 16 returns: the
 * fixture's queries generate a repository that compiles, each result's Java
 * type and nullness is asserted, the driver reports for each result column the
 * type sqlcj analyzed, every query runs against a migrated PostgreSQL 16
 * database, and each nullable form reads {@code null} for the one row whose
 * columns are {@code NULL}.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class FunctionCatalogueIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    /** The configured query-group name, which generates its repository. */
    private static final String GROUP = "FunctionCatalogue";

    /** The schema file inside the database container. */
    private static final String CONTAINER_SCHEMA = "/tmp/function-catalogue-schema.sql";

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
        postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

        postgres.start();

        PGSimpleDataSource catalogueDataSource = new PGSimpleDataSource();

        catalogueDataSource.setUrl(postgres.getJdbcUrl());
        catalogueDataSource.setUser(postgres.getUsername());
        catalogueDataSource.setPassword(postgres.getPassword());

        dataSource = catalogueDataSource;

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
                    INSERT INTO events
                        (id, label, nickname, code, score, visits, total, amount, weight,
                         at_day, at_local, at_zoned, span, avatar, labels)
                    VALUES (1, 'Alpha', 'Ally', 'AA  ', 1, 10, 100, 1.50, 2.5,
                            '2026-01-02', '2026-01-02 10:30', '2026-01-02 10:30+00', '25 hours',
                            '\\x0102', ARRAY['alpha', 'first']),
                           (2, 'Beta', NULL, NULL, NULL, 20, NULL, NULL, NULL,
                            NULL, NULL, '2026-01-03 10:30+00', NULL,
                            NULL, NULL),
                           (3, 'Gamma', 'Gam', 'CC  ', 3, 30, 300, 3.50, -3.5,
                            '2026-01-04', '2026-01-04 10:30', '2026-01-04 10:30+00', '2 hours',
                            '\\x030405', ARRAY['gamma'])"""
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
     * Every result column of the catalogue's queries carries the Java type and
     * the nullness the catalogue states, and a single non-null column is
     * returned as its own value rather than as a record.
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
     * analyzed, so the catalogue states no type the database does not return.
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
     * Every query of the catalogue runs through the generated repository, and
     * each nullable form reads {@code null} for the one row whose columns are
     * {@code NULL} while the non-null forms read a value for every row.
     */
    @Test
    void shouldExecuteEachCatalogueQuery() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Object repository = newRepository(classLoader);

            assertNotNull(invoke(repository, "selectNow"), "now() is never null");

            assertNotNull(
                invoke(repository, "selectGeneratedId"),
                "gen_random_uuid() is never null"
            );

            Long number = (Long) invoke(repository, "nextEventNumber");

            assertEquals(
                number + 1L,
                invoke(repository, "nextEventNumber"),
                "a second sequence read advances the sequence by one"
            );

            assertEquals(true, invoke(repository, "tryLockEvent", 11L));
            assertEquals(true, invoke(repository, "tryLockEventPair", 12, 13));

            assertEquals(
                true,
                invoke(repository, "tryLockEventKey", 14L),
                "an uncast one-argument lock key binds a bigint"
            );

            assertEquals(
                true,
                invoke(repository, "tryLockEventKeyPair", 15, 16),
                "two uncast lock keys bind integers"
            );

            assertEquals(
                List.of(1L),
                invoke(repository, "findEventByLabel", "ALPHA"),
                "an uncast lower() argument binds the text it is compared through"
            );

            assertEquals(
                List.of(
                    "Alpha padded",
                    "Beta padded",
                    "Gamma padded"
                ),
                rows(repository, "trimEventLabels", List.of("  padded  "), "trimmed", "trimmedInput"),
                "a trim written without characters trims a column and an uncast placeholder"
            );

            List<?> spans = (List<?>) invoke(repository, "listEventSpans", "hour");

            assertEquals(
                Duration.ofHours(25),
                ((SqlInterval) component(spans.get(0), "truncatedSpan")).toDuration(),
                "an uncast date_trunc unit truncates the interval it is written beside"
            );

            assertNull(component(spans.get(1), "truncatedSpan"));

            assertEquals(
                List.of("1 null", "2 null", "3 1"),
                rows(repository, "listEventOffsets", List.of(2), "id", "previousScore"),
                "an uncast lag offset shifts the window by the integer bound at it"
            );

            assertEquals(List.of(1L, 2L, 3L), invoke(repository, "numberEvents"));

            assertEquals(
                List.of("1 1", "2 2", "3 3"),
                rows(repository, "rankEvents", "ranked", "denselyRanked")
            );

            assertEquals(
                List.of(
                    "alpha ALPHA ally Alpha AA",
                    "beta BETA null Beta null",
                    "gamma GAMMA gam Gamma CC"
                ),
                rows(
                    repository,
                    "listEventNames",
                    "lowered",
                    "uppered",
                    "loweredNickname",
                    "trimmed",
                    "trimmedCode"
                )
            );

            assertEquals(
                List.of("2026-01-02T00:00", "null", "2026-01-04T00:00"),
                rows(repository, "listEventDays", "localDay"),
                "date_trunc of a timestamp without a time zone truncates it as written"
            );

            assertEquals(
                List.of("set set set", "set null null", "set set set"),
                presence(
                    repository,
                    "listEventDays",
                    "zonedDay",
                    "calendarDay",
                    "zonedLocalDay"
                ),
                "a date_trunc of a time-zoned value reads null exactly where its value is NULL"
            );

            List<?> days = (List<?>) invoke(repository, "listEventDays");

            assertEquals(
                Duration.ofHours(25),
                ((SqlInterval) component(days.get(0), "truncatedSpan")).toDuration(),
                "date_trunc of an interval truncates the interval itself"
            );

            assertNull(
                component(days.get(1), "truncatedSpan"),
                "a date_trunc of a NULL interval reads null"
            );

            assertEquals(
                List.of("1 1 10 1", "0 null 20 20", "3 3 30 3"),
                rows(
                    repository,
                    "listEventTotals",
                    "scoreOrZero",
                    "scoreOrTotal",
                    "highest",
                    "lowest"
                )
            );

            assertEquals(
                List.of("null null 0 1 1", "1 3 1 null null", "null null null 3 3"),
                rows(
                    repository,
                    "listEventTrends",
                    "previousScore",
                    "nextScore",
                    "previousOrZero",
                    "firstScore",
                    "lastScore"
                )
            );

            assertEquals(
                List.of(
                    "5 A Alpho Alpha-1 2",
                    "4 Beta Beto Beta- null",
                    "5 Gamma Gomma Gamma-3 3"
                ),
                rows(
                    repository,
                    "listEventTexts",
                    "labelLength",
                    "firstPart",
                    "replaced",
                    "joined",
                    "avatarLength"
                ),
                "a concat of a NULL argument reads the text around it rather than null"
            );

            assertEquals(
                List.of("set set", "null null", "set set"),
                presence(repository, "listEventTexts", "avatarHash", "avatarLength"),
                "md5 and length of a NULL bytea read null"
            );

            assertEquals(
                List.of(
                    "1 1.50 2.5 2 1.5 10.0 2.0",
                    "null null null null null 20.0 null",
                    "3 3.50 3.5 4 3.5 30.0 -4.0"
                ),
                rows(
                    repository,
                    "listEventNumbers",
                    "absoluteScore",
                    "absoluteAmount",
                    "absoluteWeight",
                    "roundedAmount",
                    "roundedTenth",
                    "roundedVisits",
                    "roundedWeight"
                )
            );

            assertEquals(
                List.of(
                    "1.50 2026-01-02 2026",
                    "null null null",
                    "3.50 2026-01-04 2026"
                ),
                rows(repository, "listEventFormats", "amountText", "dayText", "dayYear")
            );

            assertEquals(
                List.of("set", "set", "set"),
                presence(repository, "listEventFormats", "zonedEpoch"),
                "an extract of a NOT NULL timestamptz is non-null"
            );

            assertNotNull(invoke(repository, "selectToday"), "current_date is never null");

            assertEquals(
                List.of(
                    "\"Alpha\" {\"label\": \"Alpha\"}", "\"Beta\" {\"label\": \"Beta\"}",
                    "\"Gamma\" {\"label\": \"Gamma\"}"
                ),
                rows(repository, "listEventDocuments", "labelJson", "labelObject")
            );

            assertEquals(
                List.of("set", "set", "set"),
                presence(repository, "listEventDocuments", "rowJson"),
                "to_jsonb of a whole row reads the row itself"
            );

            assertEquals(
                "[\"Alpha\", \"Beta\", \"Gamma\"]",
                component(invoke(repository, "collectEventLabels"), "collectedLabels")
            );

            assertNull(
                component(invoke(repository, "collectNoEventLabels"), "collectedLabels"),
                "a jsonb_agg over no row reads null"
            );

            assertEquals(
                List.of("2 2", "null null", "1 1"),
                rows(repository, "listEventArrays", "labelCount", "labelSize"),
                "array_length and cardinality of a NULL array read null"
            );

            assertEquals(
                List.of(
                    "null null 10",
                    "null null 20",
                    "null Gam 30"
                ),
                rows(
                    repository,
                    "listEventAlternatives",
                    "blankedLabel",
                    "otherNickname",
                    "nonzeroVisits"
                ),
                "a nullif of two equal values reads null"
            );

            assertEquals(
                List.of("null", "null", "set"),
                presence(repository, "listEventAlternatives", "otherCode"),
                "a nullif of a char(n) reads the padded value it compares"
            );
        }
    }

    /**
     * Every parameter of the fixture carries the Java type the catalogue states
     * for the position it is written at, which an uncast placeholder takes from
     * that position alone.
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
            "SelectNow",
            List.of(new ExpectedColumn("readAt", "OffsetDateTime", false, "read_at", "timestamptz"))
        );

        results.put(
            "SelectGeneratedId",
            List.of(new ExpectedColumn("generatedId", "UUID", false, "generated_id", "uuid"))
        );

        results.put(
            "NextEventNumber",
            List.of(new ExpectedColumn("nextNumber", "Long", false, "next_number", "int8"))
        );

        results.put(
            "TryLockEvent",
            List.of(new ExpectedColumn("locked", "Boolean", false, "locked", "bool"))
        );

        results.put(
            "TryLockEventPair",
            List.of(new ExpectedColumn("locked", "Boolean", false, "locked", "bool"))
        );

        results.put(
            "TryLockEventKey",
            List.of(new ExpectedColumn("locked", "Boolean", false, "locked", "bool"))
        );

        results.put(
            "TryLockEventKeyPair",
            List.of(new ExpectedColumn("locked", "Boolean", false, "locked", "bool"))
        );

        results.put(
            "NumberEvents",
            List.of(new ExpectedColumn("rn", "Long", false, "rn", "int8"))
        );

        results.put(
            "RankEvents",
            List.of(
                new ExpectedColumn("ranked", "Long", false, "ranked", "int8"),
                new ExpectedColumn("denselyRanked", "Long", false, "densely_ranked", "int8")
            )
        );

        results.put(
            "ListEventNames",
            List.of(
                new ExpectedColumn("lowered", "String", false, "lowered", "text"),
                new ExpectedColumn("uppered", "String", false, "uppered", "text"),
                new ExpectedColumn("loweredNickname", "String", true, "lowered_nickname", "text"),
                new ExpectedColumn("trimmed", "String", false, "trimmed", "text"),
                new ExpectedColumn("trimmedCode", "String", true, "trimmed_code", "text")
            )
        );

        results.put(
            "FindEventByLabel",
            List.of(new ExpectedColumn("id", "Long", false, "id", "int8"))
        );

        results.put(
            "TrimEventLabels",
            List.of(
                new ExpectedColumn("trimmed", "String", false, "trimmed", "text"),
                new ExpectedColumn("trimmedInput", "String", false, "trimmed_input", "text")
            )
        );

        results.put(
            "ListEventSpans",
            List.of(
                new ExpectedColumn("id", "Long", false, "id", "int8"),
                new ExpectedColumn(
                    "truncatedSpan",
                    "SqlInterval",
                    true,
                    "truncated_span",
                    "interval"
                )
            )
        );

        results.put(
            "ListEventOffsets",
            List.of(
                new ExpectedColumn("id", "Long", false, "id", "int8"),
                new ExpectedColumn("previousScore", "Short", true, "previous_score", "int2")
            )
        );

        results.put(
            "ListEventDays",
            List.of(
                new ExpectedColumn("localDay", "LocalDateTime", true, "local_day", "timestamp"),
                new ExpectedColumn("zonedDay", "OffsetDateTime", false, "zoned_day", "timestamptz"),
                new ExpectedColumn(
                    "calendarDay",
                    "OffsetDateTime",
                    true,
                    "calendar_day",
                    "timestamptz"
                ),
                new ExpectedColumn("truncatedSpan", "SqlInterval", true, "truncated_span", "interval"),
                new ExpectedColumn(
                    "zonedLocalDay",
                    "OffsetDateTime",
                    true,
                    "zoned_local_day",
                    "timestamptz"
                )
            )
        );

        results.put(
            "ListEventTotals",
            List.of(
                new ExpectedColumn("scoreOrZero", "Integer", false, "score_or_zero", "int4"),
                new ExpectedColumn("scoreOrTotal", "Long", true, "score_or_total", "int8"),
                new ExpectedColumn("highest", "Integer", false, "highest", "int4"),
                new ExpectedColumn("lowest", "Integer", false, "lowest", "int4")
            )
        );

        results.put(
            "ListEventTrends",
            List.of(
                new ExpectedColumn("previousScore", "Short", true, "previous_score", "int2"),
                new ExpectedColumn("nextScore", "Short", true, "next_score", "int2"),
                new ExpectedColumn("previousOrZero", "Integer", true, "previous_or_zero", "int4"),
                new ExpectedColumn("firstScore", "Short", true, "first_score", "int2"),
                new ExpectedColumn("lastScore", "Short", true, "last_score", "int2")
            )
        );

        results.put(
            "ListEventTexts",
            List.of(
                new ExpectedColumn("labelLength", "Integer", false, "label_length", "int4"),
                new ExpectedColumn("labelHash", "String", false, "label_hash", "text"),
                new ExpectedColumn("avatarLength", "Integer", true, "avatar_length", "int4"),
                new ExpectedColumn("avatarHash", "String", true, "avatar_hash", "text"),
                new ExpectedColumn("firstPart", "String", false, "first_part", "text"),
                new ExpectedColumn("replaced", "String", false, "replaced", "text"),
                new ExpectedColumn("joined", "String", false, "joined", "text")
            )
        );

        results.put(
            "ListEventNumbers",
            List.of(
                new ExpectedColumn("absoluteScore", "Short", true, "absolute_score", "int2"),
                new ExpectedColumn(
                    "absoluteAmount",
                    "BigDecimal",
                    true,
                    "absolute_amount",
                    "numeric"
                ),
                new ExpectedColumn("absoluteWeight", "Double", true, "absolute_weight", "float8"),
                new ExpectedColumn("roundedAmount", "BigDecimal", true, "rounded_amount", "numeric"),
                new ExpectedColumn("roundedTenth", "BigDecimal", true, "rounded_tenth", "numeric"),
                new ExpectedColumn("roundedVisits", "Double", false, "rounded_visits", "float8"),
                new ExpectedColumn("roundedWeight", "Double", true, "rounded_weight", "float8")
            )
        );

        results.put(
            "ListEventFormats",
            List.of(
                new ExpectedColumn("amountText", "String", true, "amount_text", "text"),
                new ExpectedColumn("dayText", "String", true, "day_text", "text"),
                new ExpectedColumn("dayYear", "BigDecimal", true, "day_year", "numeric"),
                new ExpectedColumn("zonedEpoch", "BigDecimal", false, "zoned_epoch", "numeric")
            )
        );

        results.put(
            "SelectToday",
            List.of(new ExpectedColumn("today", "LocalDate", false, "today", "date"))
        );

        results.put(
            "ListEventDocuments",
            List.of(
                new ExpectedColumn("labelJson", "String", false, "label_json", "jsonb"),
                new ExpectedColumn("rowJson", "String", true, "row_json", "jsonb"),
                new ExpectedColumn("labelObject", "String", false, "label_object", "jsonb")
            )
        );

        results.put(
            "CollectEventLabels",
            List.of(
                new ExpectedColumn("collectedLabels", "String", true, "collected_labels", "jsonb")
            )
        );

        results.put(
            "CollectNoEventLabels",
            List.of(
                new ExpectedColumn("collectedLabels", "String", true, "collected_labels", "jsonb")
            )
        );

        results.put(
            "ListEventArrays",
            List.of(
                new ExpectedColumn("labelCount", "Integer", true, "label_count", "int4"),
                new ExpectedColumn("labelSize", "Integer", true, "label_size", "int4")
            )
        );

        results.put(
            "ListEventAlternatives",
            List.of(
                new ExpectedColumn("blankedLabel", "String", true, "blanked_label", "text"),
                new ExpectedColumn("otherNickname", "String", true, "other_nickname", "text"),
                new ExpectedColumn("otherCode", "String", true, "other_code", "bpchar"),
                new ExpectedColumn("nonzeroVisits", "Integer", true, "nonzero_visits", "int4")
            )
        );

        return results;
    }

    /**
     * The parameters of each query of the fixture that binds one, in logical
     * order: the Java type the generated method declares and the value every
     * test binds there, which is a value the position accepts.
     */
    private static Map<String, List<ExpectedParameter>> expectedParameters() {
        Map<String, List<ExpectedParameter>> parameters = new LinkedHashMap<>();

        parameters.put("TryLockEvent", List.of(new ExpectedParameter("Long", 11L)));

        parameters.put(
            "TryLockEventPair",
            List.of(new ExpectedParameter("Integer", 12), new ExpectedParameter("Integer", 13))
        );

        parameters.put("TryLockEventKey", List.of(new ExpectedParameter("Long", 14L)));

        parameters.put(
            "TryLockEventKeyPair",
            List.of(new ExpectedParameter("Integer", 15), new ExpectedParameter("Integer", 16))
        );

        parameters.put("FindEventByLabel", List.of(new ExpectedParameter("String", "ALPHA")));

        parameters.put("TrimEventLabels", List.of(new ExpectedParameter("String", "  padded  ")));

        parameters.put("ListEventSpans", List.of(new ExpectedParameter("String", "hour")));

        parameters.put("ListEventOffsets", List.of(new ExpectedParameter("Integer", 2)));

        return parameters;
    }

    /**
     * The statement of each query of the fixture, in query order, written with
     * the {@code ?} the executed statement binds in place of each placeholder.
     */
    private Map<String, String> queryStatements() throws Exception {
        Map<String, String> statements = new LinkedHashMap<>();

        for (Query query : new QueryParser().parse(Files.readString(queries())).queries()) {
            statements.put(
                query.name(),
                query.sql()
                    .replace("$1", "?")
                    .replace("$2", "?")
            );
        }

        return statements;
    }

    /**
     * The result columns PostgreSQL returns for one statement, each as its
     * label and the type name the driver reports, read by executing the
     * statement with the analyzed value of each of its parameters bound as the
     * runtime binds it, so that PostgreSQL reads each uncast marker exactly as
     * the generated repository leaves it.
     */
    private List<String> postgresColumns(
        Connection connection,
        String sql,
        List<ExpectedParameter> parameters
    ) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            assertEquals(parameters.size(), placeholders(sql), sql);

            for (int parameter = 1; parameter <= parameters.size(); parameter++) {
                statement.setObject(parameter, parameters.get(parameter - 1).value());
            }

            try (ResultSet rows = statement.executeQuery()) {
                ResultSetMetaData metaData = rows.getMetaData();
                List<String> columns = new ArrayList<>();

                for (int column = 1; column <= metaData.getColumnCount(); column++) {
                    columns.add(
                        metaData.getColumnLabel(column) + " " + metaData.getColumnTypeName(column)
                    );
                }

                return columns;
            }
        }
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
            List<String> values = new ArrayList<>();

            for (String componentName : componentNames) {
                values.add(String.valueOf(component(row, componentName)));
            }

            rows.add(String.join(" ", values));
        }

        return rows;
    }

    /**
     * Whether each named component of every row one generated read returns
     * holds a value, which reads a result whose value depends on the session's
     * own time zone.
     */
    private List<String> presence(
        Object repository,
        String methodName,
        String... componentNames
    ) throws Exception {
        List<String> rows = new ArrayList<>();

        for (Object row : (List<?>) invoke(repository, methodName)) {
            List<String> values = new ArrayList<>();

            for (String componentName : componentNames) {
                values.add(
                    component(row, componentName) == null
                        ? "null"
                        : "set"
                );
            }

            rows.add(String.join(" ", values));
        }

        return rows;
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

    /** One fixture of the function catalogue, resolved from the test classpath. */
    private static Path resource(String name) throws Exception {
        URL url = FunctionCatalogueIntegrationTest.class.getResource(
            "/function-catalogue/" + name
        );

        assertNotNull(url, "missing function catalogue fixture: " + name);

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
