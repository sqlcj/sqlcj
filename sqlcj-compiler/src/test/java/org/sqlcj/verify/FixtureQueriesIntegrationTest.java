package org.sqlcj.verify;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.sqlcj.TestPostgres;
import org.sqlcj.compiler.CompilationException;
import org.sqlcj.compiler.SchemaFile;
import org.sqlcj.compiler.Source;
import org.sqlcj.compiler.SourceLoader;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.config.YamlConfigLoader;
import org.sqlcj.schema.Schema;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves that every query file of sqlcj's own fixtures and example projects
 * agrees with a PostgreSQL 16 that the schema files of its configuration
 * migrated, and that verifying them changes nothing.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class FixtureQueriesIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    private static final Path REPOSITORY = Path.of("..").toAbsolutePath().normalize();

    private static final String RESOURCES = "sqlcj-compiler/src/test/resources/";

    private static final String GRADLE_RESOURCES = "sqlcj-gradle-plugin/src/test/resources/";

    private static final String GRADLE_FIXTURE = GRADLE_RESOURCES + "org/sqlcj/gradle/fixture/";

    private static final List<String> EXAMPLE_PROJECTS = List.of(
        "sqlcj-maven-plugin/src/it/",
        "sqlcj-gradle-plugin/src/it/"
    );

    /** The query files that sqlcj rejects on purpose, so that nothing is left to verify. */
    private static final Set<String> REJECTED = Set.of(
        RESOURCES + "reference-service/unsupported/queries/data_modifying_cte.sql",
        RESOURCES + "reference-service/unsupported/queries/subscripted_column.sql",
        RESOURCES + "reference-service/unsupported/queries/uncast_lower.sql",
        RESOURCES + "reference-service/unsupported/queries/unmapped_wildcard.sql",
        GRADLE_FIXTURE + "rejected-queries.sql"
    );

    /** The directories a build of an example project writes. */
    private static final Set<String> BUILD_OUTPUT = Set.of("target", "build");

    private static PostgreSQLContainer<?> postgres;

    /** The number of databases created so far, which names the next one. */
    private static int databases;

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

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtures")
    void shouldAgreeWithTheMigratedDatabase(Fixture fixture) throws Exception {
        String database = migrate(fixture);
        String before = dump(database);

        List<String> findings = verify(fixture, database);

        if (TestPostgres.VERSION < 16 && fixture.name().equals("select-expressions/schema.sql")) {
            assertEquals(1, findings.size(), "Findings of " + fixture);
            assertTrue(
                findings.get(0).contains("'SelectNewerLiterals': PostgreSQL rejects it"),
                findings.get(0)
            );
        } else {
            assertEquals("", String.join("\n", findings), "Findings of " + fixture);
        }

        assertEquals(before, dump(database), "The database of " + fixture);
    }

    /** A new query file belongs to a verified configuration, or to the rejected ones. */
    @Test
    void shouldCoverEveryQueryFile() throws IOException {
        Set<String> covered = new HashSet<>(REJECTED);

        for (Fixture fixture : fixtures()) {
            for (SqlConfig entry : fixture.config().sql()) {
                covered.add(name(Path.of(entry.queries())));
            }
        }

        Set<String> uncovered = new TreeSet<>();
        List<String> roots = new ArrayList<>(EXAMPLE_PROJECTS);

        roots.add(RESOURCES);
        roots.add(GRADLE_RESOURCES);

        for (String root : roots) {
            for (Path file : files(root)) {
                if (file.toString().endsWith(".sql") && holdsQueries(file)) {
                    uncovered.add(name(file));
                }
            }
        }

        uncovered.removeAll(covered);

        assertEquals(Set.of(), uncovered, "Query files no configuration of this test verifies");
    }

    /**
     * One configuration, and the extensions its schema files use without
     * creating them.
     */
    private record Fixture(String name, Config config, List<String> extensions) {

        @Override
        public String toString() {
            return name;
        }
    }

    private static List<Fixture> fixtures() throws IOException {
        List<Fixture> fixtures = new ArrayList<>();

        fixtures.add(fixture("type-overrides", "schema.sql"));
        fixtures.add(fixture("select-expressions", "schema.sql"));
        fixtures.add(fixture("function-catalogue", "schema.sql"));
        fixtures.add(fixture("function-sources", "schema.sql"));
        fixtures.add(new Fixture("null-checker", config("null-checker", "schema.sql", null), List.of("citext")));
        fixtures.add(fixture("shadowed-names", "schema.sql"));
        fixtures.add(fixture("view-sources", "migrations"));
        fixtures.add(fixture("cookbook", "migrations"));
        fixtures.add(new Fixture("billing-service", config("billing-service", "migrations", "billing"), List.of()));
        fixtures.add(fixture("liquibase", "formatted"));
        fixtures.add(fixture("liquibase", "offline-update.sql"));

        List<String> gradleSchema = List.of(
            path(GRADLE_FIXTURE + "V1__create_authors.sql"),
            path(GRADLE_FIXTURE + "V2__add_author_bio.sql")
        );

        for (String queries : List.of("queries.sql", "queries-with-count.sql")) {
            fixtures.add(
                new Fixture(
                    "Gradle plugin's " + queries,
                    config(new SqlConfig("Queries", gradleSchema, path(GRADLE_FIXTURE + queries))),
                    List.of()
                )
            );
        }

        for (String root : EXAMPLE_PROJECTS) {
            for (Path file : files(root)) {
                if (file.getFileName().toString().matches("sqlcj.*\\.yaml")) {
                    fixtures.add(new Fixture(name(file), new YamlConfigLoader().load(file), List.of()));
                }
            }
        }

        return fixtures;
    }

    private static Fixture fixture(String directory, String schema) {
        return new Fixture(directory + "/" + schema, config(directory, schema, null), List.of());
    }

    private static Config config(String directory, String schema, String namespace) {
        String resources = RESOURCES + directory + "/";

        return config(
            new SqlConfig("Queries", List.of(path(resources + schema)), path(resources + "queries.sql"), namespace)
        );
    }

    /** Analyzing neither reads nor writes the output directory. */
    private static Config config(SqlConfig entry) {
        return new Config(List.of(entry), new JavaConfig("unused", "com.example.db"));
    }

    /**
     * Creates the fixture's database and applies each schema file of its
     * configuration once, in the order sqlcj reads them, with a namespace of an
     * entry first in the {@code search_path} of its files alone.
     */
    private static String migrate(Fixture fixture) throws Exception {
        String database = "fixture_" + databases++;

        run("createdb", "-U", postgres.getUsername(), database);

        for (String extension : fixture.extensions()) {
            psql(database, "public", "-c", "CREATE EXTENSION " + extension);
        }

        Set<Path> applied = new HashSet<>();

        for (Source source : new SourceLoader().load(fixture.config())) {
            String searchPath = "public";

            if (!source.namespace().equals(Schema.PUBLIC_NAMESPACE)) {
                psql(database, searchPath, "-c", "CREATE SCHEMA " + source.namespace());

                searchPath = source.namespace() + ",public";
            }

            for (SchemaFile file : source.schemaFiles()) {
                if (applied.add(file.path())) {
                    String copy = "/tmp/%s-%d.sql".formatted(database, applied.size());

                    postgres.copyFileToContainer(MountableFile.forHostPath(file.path()), copy);
                    psql(database, searchPath, "-f", copy);
                }
            }
        }

        return database;
    }

    /** The findings of one configuration, and none when it agrees. */
    private static List<String> verify(Fixture fixture, String database) {
        String url = "jdbc:postgresql://%s:%d/%s".formatted(
            postgres.getHost(),
            postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT),
            database
        );

        try {
            new QueryVerifier().verify(
                new SqlcjCompiler().analyze(fixture.config(), REPOSITORY.resolve("sqlcj.yaml")),
                new ConnectionSettings(url, postgres.getUsername(), postgres.getPassword())
            );

            return List.of();
        } catch (CompilationException e) {
            return e.diagnostics();
        }
    }

    /** The schema, the rows, and the sequence values of a database. */
    private static String dump(String database) throws Exception {
        // PostgreSQL's security releases write a random key into each dump.
        return run("pg_dump", "-U", postgres.getUsername(), database)
            .replaceAll("(?m)^\\\\(un)?restrict .*$", "");
    }

    private static void psql(String database, String searchPath, String option, String value) throws Exception {
        run(
            "env",
            "PGOPTIONS=--search_path=" + searchPath,
            "psql",
            "-X",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            postgres.getUsername(),
            "-d",
            database,
            option,
            value
        );
    }

    /** Runs one command inside the database container and fails on its stderr. */
    private static String run(String... command) throws Exception {
        Container.ExecResult result = postgres.execInContainer(command);

        assertEquals(
            0,
            result.getExitCode(),
            String.join(" ", command) + System.lineSeparator() + result.getStderr()
        );

        return result.getStdout();
    }

    private static boolean holdsQueries(Path file) throws IOException {
        try (Stream<String> lines = Files.lines(file)) {
            return lines.anyMatch(line -> line.startsWith("-- name:"));
        }
    }

    /** Every file below a directory of the repository, without what a build wrote. */
    private static List<Path> files(String root) throws IOException {
        Path directory = REPOSITORY.resolve(root);

        try (Stream<Path> files = Files.walk(directory)) {
            return files
                .filter(Files::isRegularFile)
                .filter(file -> !isBuildOutput(directory.relativize(file)))
                .sorted()
                .toList();
        }
    }

    private static boolean isBuildOutput(Path file) {
        for (Path part : file) {
            if (BUILD_OUTPUT.contains(part.toString())) {
                return true;
            }
        }

        return false;
    }

    private static String path(String name) {
        return REPOSITORY.resolve(name).toString();
    }

    /** A file's path in the repository, with {@code /} between its parts. */
    private static String name(Path file) {
        return REPOSITORY.relativize(file).toString().replace('\\', '/');
    }
}
