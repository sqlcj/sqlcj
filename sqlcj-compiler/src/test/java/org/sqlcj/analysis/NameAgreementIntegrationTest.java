package org.sqlcj.analysis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.sqlcj.TestPostgres;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.DdlSchemaParser;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.SqlParser;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Proves that the names check and PostgreSQL agree, over one schema and
 * three lists of statements in {@code name-agreement}: those both accept, those
 * both reject for a name, and those whose name PostgreSQL alone rejects,
 * because sqlcj cannot know better. Each of the last states the case it belongs
 * to. PostgreSQL only prepares a statement and never runs one.
 *
 * <p>A statement whose verdict depends on the server's version names the first
 * or the last version it is listed for, and is left out on the others.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class NameAgreementIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    /** Starts the line that names the case of the silent statements below it. */
    private static final String CASE_PREFIX = "-- silent: ";

    /** Starts the line that names the first version the next statement is listed for. */
    private static final String SINCE_PREFIX = "-- since: ";

    /** Starts the line that names the last version the next statement is listed for. */
    private static final String UNTIL_PREFIX = "-- until: ";

    /**
     * The states of an unknown column, an unknown table, an ambiguous column, a
     * repeated source name, and a source out of a {@code LATERAL} item's reach.
     */
    private static final Set<String> NAME_ERRORS = Set.of("42703", "42P01", "42702", "42712", "42P10");

    private static final SqlParser PARSER = new SqlParser();

    private static final QueryAnalyzer ANALYZER = new QueryAnalyzer(PARSER);

    private static Schema schema;

    private static PostgreSQLContainer<?> postgres;

    private static Connection connection;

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
    static void createSchema() throws Exception {
        String definition = Files.readString(resource("schema.sql"));

        schema = new DdlSchemaParser().parse(new Schema(Schema.PUBLIC_NAMESPACE), definition);
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();

        connection = postgres.createConnection("");

        try (Statement statement = connection.createStatement()) {
            statement.execute(definition);
        }
    }

    @AfterAll
    static void stopPostgres() throws SQLException {
        if (connection != null) {
            connection.close();
        }

        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void shouldAcceptEveryNamePostgresAccepts() throws Exception {
        assertVerdicts(
            "accepted.sql",
            (sqlcj, postgres) -> sqlcj == null && postgres == null
        );
    }

    @Test
    void shouldRejectEveryNamePostgresRejects() throws Exception {
        assertVerdicts(
            "rejected.sql",
            (sqlcj, postgres) -> sqlcj != null && isNameError(postgres)
        );
    }

    @Test
    void shouldAcceptAWrongNameOnlyInARecordedCase() throws Exception {
        assertVerdicts(
            "silent.sql",
            (sqlcj, postgres) -> sqlcj == null && isNameError(postgres)
        );

        assertEquals(
            List.of(),
            statements("silent.sql").stream().filter(listed -> listed.silentCase() == null).toList(),
            "Statements without the silent case they belong to"
        );
    }

    /** One statement of a list, and the silent case it states, or {@code null}. */
    private record ListedStatement(String silentCase, String sql) {
    }

    /** Checks the two rejections of every statement of a list, and reports each wrong pair. */
    private static void assertVerdicts(
        String list,
        BiFunction<RuntimeException, SQLException, Boolean> expected
    ) throws Exception {
        List<ListedStatement> statements = statements(list);
        List<String> disagreements = new ArrayList<>();

        assertFalse(statements.isEmpty());

        for (ListedStatement listed : statements) {
            ParsedSql parsed = PARSER.parse(listed.sql());
            RuntimeException sqlcj = sqlcjRejection(parsed);
            SQLException postgres = postgresRejection(parsed);

            if (!expected.apply(sqlcj, postgres)) {
                disagreements.add(
                    "%s%n    sqlcj: %s%n    PostgreSQL: %s".formatted(
                        listed.sql(),
                        sqlcj == null
                            ? "accepted"
                            : sqlcj.getMessage(),
                        postgres == null
                            ? "accepted"
                            : postgres.getSQLState() + " " + postgres.getMessage()
                    )
                );
            }
        }

        assertEquals("", String.join("\n", disagreements), "Unexpected verdicts in " + list);
    }

    private static RuntimeException sqlcjRejection(ParsedSql parsed) {
        try {
            new NameChecker(ANALYZER, parsed.scanned(), schema).check(parsed.statement());

            return null;
        } catch (IllegalArgumentException | UnsupportedOperationException rejection) {
            return rejection;
        }
    }

    /** Reading the metadata of a statement makes the driver prepare it on the server. */
    private static SQLException postgresRejection(ParsedSql parsed) {
        try (
            PreparedStatement statement = connection.prepareStatement(parsed.parameters().executableSql())
        ) {
            statement.getMetaData();

            return null;
        } catch (SQLException rejection) {
            return rejection;
        }
    }

    private static boolean isNameError(SQLException rejection) {
        return rejection != null && NAME_ERRORS.contains(rejection.getSQLState());
    }

    /**
     * Reads the statements of one list that are listed for the tested version.
     * Each ends with a semicolon at a line's end.
     */
    private static List<ListedStatement> statements(String list) throws Exception {
        List<ListedStatement> statements = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        String silentCase = null;
        boolean listed = true;

        for (String line : Files.readAllLines(resource(list))) {
            if (line.startsWith(CASE_PREFIX)) {
                silentCase = line.substring(CASE_PREFIX.length());
            } else if (line.startsWith(SINCE_PREFIX)) {
                listed = TestPostgres.VERSION >= Integer.parseInt(line.substring(SINCE_PREFIX.length()));
            } else if (line.startsWith(UNTIL_PREFIX)) {
                listed = TestPostgres.VERSION <= Integer.parseInt(line.substring(UNTIL_PREFIX.length()));
            }

            if (line.isBlank() || line.startsWith("--")) {
                continue;
            }

            sql.append(line).append('\n');

            if (line.endsWith(";")) {
                if (listed) {
                    statements.add(new ListedStatement(silentCase, sql.toString().strip()));
                }

                sql.setLength(0);
                listed = true;
            }
        }

        assertEquals("", sql.toString(), "A statement without its semicolon in " + list);

        return statements;
    }

    private static Path resource(String name) throws Exception {
        return Path.of(
            NameAgreementIntegrationTest.class.getResource("/name-agreement/" + name).toURI()
        );
    }
}
