package org.sqlcj.gradle;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.BuildTask;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Builds isolated projects with the running Gradle release and the plugin
 * under test, over the sqlcj artifacts a reactor build staged.
 *
 * <p>Every project resolves {@code org.sqlcj} from the staged repository alone,
 * which the build passes as {@code maven.repo.local}, and runs with
 * {@code --warning-mode=fail}, so a deprecated Gradle API the plugin uses
 * fails the build it is used in.
 */
class SqlcjPluginFunctionalTest {

    /** This plugin's version, which its own build passes to these tests. */
    private static final String SQLCJ_VERSION = System.getProperty("sqlcj.version");

    private static final String FIXTURE = "/org/sqlcj/gradle/fixture/";

    private static final String TASK_PATH = ":generateSqlcj";

    private static final String VERIFY_TASK_PATH = ":verifySqlcj";

    private static final String USERS = "CREATE TABLE users (id BIGINT NOT NULL, name TEXT);\n";

    /** A password no build may show or store. */
    private static final String PASSWORD = "hunter2-verify";

    /** The configured {@code java.out} of every project below. */
    private static final String OUTPUT_DIRECTORY = "build/generated-sources/sqlcj";

    private static final String REPOSITORY = "com/example/app/db/repositories/AuthorRepository.java";

    private static final String MANIFEST = "com/example/app/db/sqlcj-manifest.txt";

    private static final String COMPILED_REPOSITORY = "build/classes/java/main/com/example/app/db/repositories/AuthorRepository.class";

    /**
     * The repositories of a project that generates: the staged repository owns
     * {@code org.sqlcj} and nothing else is resolved from it, while the
     * runtime's own dependencies come from Maven Central.
     */
    private static final String STAGED_REPOSITORIES = """
        repositories {
            exclusiveContent {
                forRepository { mavenLocal() }
                filter { includeGroup("org.sqlcj") }
            }
            mavenCentral()
        }
        """;

    private static final String CONFIGURATION = """
        version: "1"
        sql:
          - name: Author
            schema: sql/migrations
            queries: sql/queries.sql
        java:
          package: com.example.app.db
          out: build/generated-sources/sqlcj
        """;

    @TempDir
    Path project;

    /** Where the repository of a runtime of another version is written. */
    @TempDir
    Path repositories;

    /**
     * Gradle reports a project directory canonically, so the paths the
     * diagnostics below name are compared against the canonical one.
     */
    @BeforeEach
    void resolveProjectDirectory() throws IOException {
        project = project.toRealPath();
    }

    @Test
    void shouldGenerateCompileAndStayUpToDateWithTheKotlinDsl() throws Exception {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-kotlin-dsl\"\n");
        write(
            "build.gradle.kts",
            """
                plugins {
                    id("org.sqlcj")
                }

                %s
                dependencies {
                    implementation(platform("org.sqlcj:sqlcj-bom:%s"))
                    implementation("org.sqlcj:sqlcj-runtime")
                }
                """.formatted(STAGED_REPOSITORIES, SQLCJ_VERSION)
        );
        write("sqlcj.yaml", CONFIGURATION);
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("queries.sql", "sql/queries.sql");

        BuildResult generated = build("build", "--configuration-cache");

        assertEquals(TaskOutcome.SUCCESS, outcome(generated));
        assertTrue(
            Files.isRegularFile(project.resolve(OUTPUT_DIRECTORY).resolve(REPOSITORY)),
            generated.getOutput()
        );
        assertTrue(
            Files.isRegularFile(project.resolve(OUTPUT_DIRECTORY).resolve(MANIFEST)),
            generated.getOutput()
        );
        assertTrue(
            Files.isRegularFile(project.resolve(COMPILED_REPOSITORY)),
            generated.getOutput()
        );

        BuildResult unchanged = build("build", "--configuration-cache");

        assertEquals(TaskOutcome.UP_TO_DATE, outcome(unchanged));
        assertTrue(
            unchanged.getOutput().contains("Reusing configuration cache"),
            unchanged.getOutput()
        );

        copy("queries-with-count.sql", "sql/queries.sql");

        BuildResult afterQueryChange = build("build", "--configuration-cache");

        assertEquals(TaskOutcome.SUCCESS, outcome(afterQueryChange));

        copy("V2__add_author_bio.sql", "sql/migrations/V2__add_author_bio.sql");

        BuildResult afterMigration = build("build", "--configuration-cache");

        assertEquals(TaskOutcome.SUCCESS, outcome(afterMigration));
    }

    @Test
    void shouldGenerateAndCompileFromAConfiguredFileWithTheGroovyDsl() throws Exception {
        write("settings.gradle", "rootProject.name = 'sqlcj-groovy-dsl'\n");
        write(
            "build.gradle",
            """
                plugins {
                    id 'org.sqlcj'
                }

                repositories {
                    exclusiveContent {
                        forRepository { mavenLocal() }
                        filter { includeGroup 'org.sqlcj' }
                    }
                    mavenCentral()
                }

                dependencies {
                    implementation platform('org.sqlcj:sqlcj-bom:%s')
                    implementation 'org.sqlcj:sqlcj-runtime'
                }

                sqlcj {
                    configFile = file('config/sqlcj.yml')
                }
                """.formatted(SQLCJ_VERSION)
        );
        // Paths inside a configuration file are resolved against its own
        // directory, so a file beside the project's own settings states them
        // differently.
        write(
            "config/sqlcj.yml",
            """
                version: "1"
                sql:
                  - name: Author
                    schema: ../sql/migrations
                    queries: ../sql/queries.sql
                java:
                  package: com.example.app.db
                  out: ../build/generated-sources/sqlcj
                """
        );
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("queries.sql", "sql/queries.sql");

        BuildResult generated = build("build");

        assertEquals(TaskOutcome.SUCCESS, outcome(generated));
        assertTrue(
            Files.isRegularFile(project.resolve(OUTPUT_DIRECTORY).resolve(REPOSITORY)),
            generated.getOutput()
        );
        assertTrue(
            Files.isRegularFile(project.resolve(COMPILED_REPOSITORY)),
            generated.getOutput()
        );
    }

    /**
     * One configuration of three packages, two of which return the same
     * table's row, is one module's sources. An entry with a package of its own
     * is an input like any other, and removing it leaves nothing of it behind.
     */
    @Test
    void shouldGenerateCompileAndCleanUpSeveralPackages() throws Exception {
        String catalog = "com/example/app/catalog/adapter/persistence/";
        String reporting = "com/example/app/reporting/adapter/persistence/";
        String catalogEntry = """
              - name: Author
                schema: sql/migrations
                queries: sql/catalog.sql
                java:
                  package: com.example.app.catalog.adapter.persistence
            """;
        String configuration = """
            version: "1"
            sql:
              - name: Author
                schema: sql/migrations
                queries: sql/queries.sql
            %s  - name: AuthorCount
                schema: sql/migrations
                queries: sql/reporting.sql
                java:
                  package: com.example.app.reporting.adapter.persistence
            java:
              package: com.example.app.db
              out: build/generated-sources/sqlcj
            """;

        write("settings.gradle.kts", "rootProject.name = \"sqlcj-several-packages\"\n");
        write("build.gradle.kts", buildScript());
        write("sqlcj.yaml", configuration.formatted(catalogEntry));
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("queries.sql", "sql/queries.sql");
        copy("queries.sql", "sql/catalog.sql");
        write(
            "sql/reporting.sql",
            """
                -- name: CountAuthors :one
                SELECT COUNT(*) AS total
                FROM authors;
                """
        );

        BuildResult generated = build("build");

        assertEquals(TaskOutcome.SUCCESS, outcome(generated));
        assertPackage(true, "com/example/app/db/", "repositories/AuthorRepository", "rows/AuthorsRow");
        assertPackage(true, catalog, "repositories/AuthorRepository", "rows/AuthorsRow");
        assertPackage(true, reporting, "repositories/AuthorCountRepository");

        assertEquals(TaskOutcome.UP_TO_DATE, outcome(build("build")));

        copy("queries-with-count.sql", "sql/catalog.sql");

        assertEquals(TaskOutcome.SUCCESS, outcome(build("build")));
        assertTrue(
            Files.readString(
                project.resolve(OUTPUT_DIRECTORY).resolve(catalog + "repositories/AuthorRepository.java")
            ).contains("countAuthors(")
        );

        write("sqlcj.yaml", configuration.formatted(""));

        assertEquals(TaskOutcome.SUCCESS, outcome(build("build")));
        assertPackage(false, catalog, "repositories/AuthorRepository", "rows/AuthorsRow");
        assertPackage(true, "com/example/app/db/", "repositories/AuthorRepository", "rows/AuthorsRow");
        assertPackage(true, reporting, "repositories/AuthorCountRepository");
    }

    /**
     * A type override names classes of the project's own sources, which are
     * compiled together with the generated code that calls them. The project
     * runs its repository over an executor that prints the bound arguments and
     * maps one row, so the output shows both directions of the converter.
     */
    @Test
    void shouldRunAConverterOfTheProjectsOwnSources() throws Exception {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-type-override\"\n");
        write(
            "build.gradle.kts",
            buildScript() + """

                tasks.register<JavaExec>("runApp") {
                    classpath = sourceSets.main.get().runtimeClasspath
                    mainClass.set("com.example.app.App")
                }
                """
        );
        write("sqlcj.yaml", CONFIGURATION + """
              overrides:
                - column: authors.id
                  javaType: com.example.app.AuthorId
                  converter: com.example.app.AuthorIdConverter
            """);
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        write(
            "sql/queries.sql",
            """
                -- name: NextAuthorId :one
                SELECT id
                FROM authors
                WHERE id > :id
                ORDER BY id
                LIMIT 1;
                """
        );
        write(
            "src/main/java/com/example/app/AuthorId.java",
            """
                package com.example.app;

                public record AuthorId(long value) {
                }
                """
        );
        write(
            "src/main/java/com/example/app/AuthorIdConverter.java",
            """
                package com.example.app;

                import org.sqlcj.runtime.type.ValueConverter;

                public final class AuthorIdConverter implements ValueConverter<Long, AuthorId> {

                    @Override
                    public AuthorId fromDatabase(Long value) {
                        return new AuthorId(value);
                    }

                    @Override
                    public Long toDatabase(AuthorId value) {
                        return value.value();
                    }
                }
                """
        );
        write(
            "src/main/java/com/example/app/App.java",
            """
                package com.example.app;

                import com.example.app.db.repositories.AuthorRepository;

                public final class App {

                    public static void main(String[] args) {
                        AuthorRepository authors = new AuthorRepository(new OneRowExecutor(8L));

                        System.out.println("read " + authors.nextAuthorId(new AuthorId(7)));
                    }
                }
                """
        );
        write(
            "src/main/java/com/example/app/OneRowExecutor.java",
            """
                package com.example.app;

                import org.sqlcj.runtime.QueryExecutor;
                import org.sqlcj.runtime.RowMapper;

                import java.lang.reflect.Proxy;
                import java.sql.ResultSet;
                import java.sql.SQLException;
                import java.util.List;
                import java.util.Optional;

                /** Prints the arguments of a query and maps a row of one value. */
                final class OneRowExecutor implements QueryExecutor {

                    private final ResultSet row;

                    OneRowExecutor(Object value) {
                        this.row = (ResultSet) Proxy.newProxyInstance(
                            ResultSet.class.getClassLoader(),
                            new Class<?>[] {ResultSet.class},
                            (proxy, method, arguments) -> {
                                if (method.getName().equals("getObject")) {
                                    return value;
                                }

                                throw new UnsupportedOperationException(method.getName());
                            }
                        );
                    }

                    @Override
                    public <T> T queryOne(String repository, String query, String sql,
                            List<?> parameters, RowMapper<T> mapper) {
                        System.out.println("bound " + parameters);

                        try {
                            return mapper.map(row);
                        } catch (SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    }

                    @Override
                    public <T> Optional<T> queryOptional(String repository, String query,
                            String sql, List<?> parameters, RowMapper<T> mapper) {
                        throw new UnsupportedOperationException(query);
                    }

                    @Override
                    public <T> List<T> queryMany(String repository, String query, String sql,
                            List<?> parameters, RowMapper<T> mapper) {
                        throw new UnsupportedOperationException(query);
                    }

                    @Override
                    public int execute(String repository, String query, String sql,
                            List<?> parameters) {
                        throw new UnsupportedOperationException(query);
                    }

                    @Override
                    public int[] executeBatch(String repository, String query, String sql,
                            List<? extends List<?>> batch) {
                        throw new UnsupportedOperationException(query);
                    }
                }
                """
        );

        BuildResult result = build("runApp");

        assertEquals(TaskOutcome.SUCCESS, outcome(result));
        assertTrue(result.getOutput().contains("bound [7]"), result.getOutput());
        assertTrue(result.getOutput().contains("read AuthorId[value=8]"), result.getOutput());
    }

    @Test
    void shouldFailOnConflictingConfigurationFiles() throws Exception {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-conflicting-configuration\"\n");
        write("build.gradle.kts", buildScript());
        write("sqlcj.yaml", CONFIGURATION);
        write("sqlcj.yml", CONFIGURATION);
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("queries.sql", "sql/queries.sql");

        BuildResult failed = buildAndFail("build");

        assertTrue(
            failed.getOutput().contains(
                "sqlcj: Conflicting configuration files: %s and %s: remove one or "
                    .formatted(project.resolve("sqlcj.yaml"), project.resolve("sqlcj.yml"))
                    + "set sqlcj.configFile"
            ),
            failed.getOutput()
        );
    }

    @Test
    void shouldFailWithTheCommandLineDiagnosticsOfARejectedQuery() throws Exception {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-rejected-query\"\n");
        write("build.gradle.kts", buildScript());
        write("sqlcj.yaml", CONFIGURATION);
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("rejected-queries.sql", "sql/queries.sql");

        BuildResult failed = buildAndFail("build");

        assertEquals(TaskOutcome.FAILED, outcome(failed));
        assertTrue(
            failed.getOutput().contains(
                "sqlcj: %s:1: Invalid query 'GetAuthor': "
                    .formatted(project.resolve("sql/queries.sql"))
                    + "Column not found in sources authors: nickname"
            ),
            failed.getOutput()
        );
        assertTrue(
            failed.getOutput().contains("sqlcj generation failed; see the diagnostics above"),
            failed.getOutput()
        );
    }

    /**
     * Both tasks run only when a build asks for them, write nothing, and run
     * before {@code generateSqlcj}, which would otherwise make the output
     * fresh first.
     */
    @Test
    void shouldCheckAndDiffTheOutputWithoutGenerating() throws Exception {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-check-and-diff\"\n");
        write("build.gradle.kts", buildScript());
        write("sqlcj.yaml", CONFIGURATION);
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("queries.sql", "sql/queries.sql");

        BuildResult generated = build("build");

        assertNull(generated.task(":checkSqlcj"), generated.getOutput());
        assertNull(generated.task(":diffSqlcj"), generated.getOutput());
        assertNull(generated.task(":verifySqlcj"), generated.getOutput());

        for (int run = 0; run < 2; run++) {
            BuildResult fresh = build("checkSqlcj", "diffSqlcj", "--configuration-cache");

            assertEquals(TaskOutcome.SUCCESS, outcome(fresh, ":checkSqlcj"));
            assertEquals(TaskOutcome.SUCCESS, outcome(fresh, ":diffSqlcj"));
            assertNull(fresh.task(TASK_PATH), fresh.getOutput());
        }

        Path repository = project.resolve(OUTPUT_DIRECTORY).resolve(REPOSITORY);
        String before = Files.readString(repository);

        copy("queries-with-count.sql", "sql/queries.sql");

        assertEquals(TaskOutcome.SUCCESS, outcome(build("checkSqlcj"), ":checkSqlcj"));

        for (
            BuildResult stale : List.of(
                buildAndFail("diffSqlcj"),
                buildAndFail("generateSqlcj", "diffSqlcj")
            )
        ) {
            assertEquals(TaskOutcome.FAILED, outcome(stale, ":diffSqlcj"));
            assertNull(stale.task(TASK_PATH), stale.getOutput());
            assertTrue(stale.getOutput().contains("changed " + repository), stale.getOutput());
            assertTrue(
                stale.getOutput().contains("sqlcj output is stale; run generateSqlcj to update it"),
                stale.getOutput()
            );
        }

        assertEquals(before, Files.readString(repository));
    }

    @Test
    void shouldFailTheCheckWithTheCommandLineDiagnosticsOfARejectedQuery() throws Exception {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-check-rejected-query\"\n");
        write("build.gradle.kts", buildScript());
        write("sqlcj.yaml", CONFIGURATION);
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("rejected-queries.sql", "sql/queries.sql");

        for (String command : List.of("check", "diff")) {
            BuildResult failed = buildAndFail(command + "Sqlcj");

            assertTrue(
                failed.getOutput().contains(
                    "sqlcj: %s:1: Invalid query 'GetAuthor': "
                        .formatted(project.resolve("sql/queries.sql"))
                        + "Column not found in sources authors: nickname"
                ),
                failed.getOutput()
            );
            assertTrue(
                failed.getOutput().contains(
                    "sqlcj %s failed; see the diagnostics above".formatted(command)
                ),
                failed.getOutput()
            );
        }

        assertFalse(Files.exists(project.resolve(OUTPUT_DIRECTORY)));
    }

    /**
     * The variables are no input of the configuration, so a build that reuses
     * its cache entry reads their new values, and the entry holds no password.
     */
    @Test
    @EnabledIf("dockerAvailable")
    void shouldVerifyAMigratedDatabaseWithAConfigurationCache() throws Exception {
        writeVerifiedProject("");

        try (
            PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse("postgres:16-alpine")
            ).withPassword(PASSWORD)
        ) {
            postgres.start();

            migrate(postgres, "agreeing", USERS);
            migrate(postgres, "drifted", USERS.replace("BIGINT", "INTEGER"));

            String url = "jdbc:postgresql://%s:%d/".formatted(
                postgres.getHost(),
                postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
            );
            Map<String, String> agreeing = Map.of(
                "SQLCJ_DATABASE_URL",
                url + "agreeing",
                "SQLCJ_DATABASE_USER",
                postgres.getUsername(),
                "SQLCJ_DATABASE_PASSWORD",
                PASSWORD
            );
            Map<String, String> drifted = new HashMap<>(agreeing);
            Map<String, String> refused = new HashMap<>(agreeing);

            drifted.put("SQLCJ_DATABASE_URL", url + "drifted");
            refused.put("SQLCJ_DATABASE_PASSWORD", "wrong-" + PASSWORD);

            BuildResult clean = runner(agreeing, "verifySqlcj", "--configuration-cache").build();

            assertEquals(TaskOutcome.SUCCESS, outcome(clean, VERIFY_TASK_PATH));
            assertTrue(clean.getOutput().contains("Configuration cache entry stored"), clean.getOutput());

            assertVerificationFails(
                reuse(drifted),
                "sqlcj: %s:1: Invalid query 'ListUsers': result column 'id' is int8 in sqlcj, but int4 in PostgreSQL"
                    .formatted(project.resolve("sql/queries.sql"))
            );
            assertVerificationFails(reuse(refused), "sqlcj: The database connection failed: ");

            // Each option wins over its variable.
            Map<String, String> other = new HashMap<>(drifted);

            other.put("SQLCJ_DATABASE_USER", "nobody");

            BuildResult options = runner(
                other,
                "verifySqlcj",
                "--url",
                url + "agreeing",
                "--user",
                postgres.getUsername()
            ).build();

            assertEquals(TaskOutcome.SUCCESS, outcome(options, VERIFY_TASK_PATH));

            write("sql/queries.sql", "-- name: ListUsers :many\nSELECT * FROM users WHERE lowre(name) = 'x';\n");

            assertVerificationFails(
                runner(agreeing, "verifySqlcj").buildAndFail(),
                "sqlcj: %s:1: Invalid query 'ListUsers': PostgreSQL rejects it: function lowre(text) does not exist"
                    .formatted(project.resolve("sql/queries.sql"))
            );
        }

        for (String directory : List.of(".gradle", "build")) {
            assertHoldsNoPassword(project.resolve(directory));
        }

        assertFalse(Files.exists(project.resolve(OUTPUT_DIRECTORY)));
    }

    @Test
    void shouldFailTheVerificationWithoutAUrl() throws Exception {
        writeVerifiedProject("");

        assertVerificationFails(
            runner(Map.of(), "verifySqlcj").buildAndFail(),
            "No database URL is given; set SQLCJ_DATABASE_URL"
        );
    }

    @Test
    void shouldRefuseAPasswordInTheUrlOfAVerificationWithoutShowingIt() throws Exception {
        writeVerifiedProject("""
            tasks.verifySqlcj {
                url = "jdbc:postgresql://secret-host/app?password=%s"
            }
            """.formatted(PASSWORD));

        BuildResult failed = runner(Map.of(), "verifySqlcj").buildAndFail();

        assertVerificationFails(
            failed,
            "The database URL must not carry a password; set SQLCJ_DATABASE_PASSWORD instead"
        );
        assertFalse(failed.getOutput().contains("secret-host"), failed.getOutput());
    }

    @Test
    void shouldRefuseToGenerateForARuntimeOfAnotherVersion() throws Exception {
        Path repository = writeRuntimeRepository("0.0.1");

        write("settings.gradle.kts", "rootProject.name = \"sqlcj-runtime-mismatch\"\n");
        write(
            "build.gradle.kts",
            """
                plugins {
                    id("org.sqlcj")
                }

                repositories {
                    exclusiveContent {
                        forRepository { maven { setUrl("%s") } }
                        filter { includeModule("org.sqlcj", "sqlcj-runtime") }
                    }
                    exclusiveContent {
                        forRepository { mavenLocal() }
                        filter {
                            // The command line tool, the reactor POM it
                            // states as its parent, and the parser library
                            // it depends on.
                            includeModule("org.sqlcj", "sqlcj-compiler")
                            includeModule("org.sqlcj", "sqlcj")
                            includeModule("org.sqlcj", "pg-parser")
                        }
                    }
                    mavenCentral()
                }

                dependencies {
                    implementation("org.sqlcj:sqlcj-runtime:0.0.1")
                }
                """.formatted(repository.toUri())
        );
        write("sqlcj.yaml", CONFIGURATION);
        copy("V1__create_authors.sql", "sql/migrations/V1__create_authors.sql");
        copy("queries.sql", "sql/queries.sql");

        BuildResult failed = buildAndFail("build");

        assertEquals(TaskOutcome.FAILED, outcome(failed));
        assertTrue(
            failed.getOutput().contains(
                ("sqlcj: The project uses sqlcj-runtime 0.0.1, but the org.sqlcj Gradle plugin "
                    + "is %s; use one sqlcj version for both, for example by importing "
                    + "org.sqlcj:sqlcj-bom %s as a platform and applying the plugin at the same "
                    + "version").formatted(SQLCJ_VERSION, SQLCJ_VERSION)
            ),
            failed.getOutput()
        );
        assertTrue(
            failed.getOutput().contains("sqlcj generation failed; see the diagnostics above"),
            failed.getOutput()
        );
        assertFalse(
            Files.exists(project.resolve(OUTPUT_DIRECTORY).resolve(REPOSITORY)),
            failed.getOutput()
        );
    }

    /**
     * Gradle takes the highest version that anything asks for, and a platform
     * does not hold it down. The application is on the oldest Spring Boot
     * version the starter supports, so a starter that asks for any newer one
     * raises it.
     *
     * <p>
     * Gradle also takes a BOM that the starter imports over the dependency
     * management of its parent POM, so a library of sqlcj's own tests reaches
     * the application unless the parent POM gives it the test scope directly.
     */
    @Test
    void shouldKeepTheSpringBootVersionAndBringNoTestLibraryToAnApplicationWithTheStarter() throws Exception {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-spring-boot\"\n");
        write(
            "build.gradle.kts",
            """
                plugins {
                    java
                }

                %s
                dependencies {
                    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.0.0"))
                    implementation(platform("org.sqlcj:sqlcj-bom:%s"))
                    implementation("org.springframework.boot:spring-boot-starter-web")
                    implementation("org.sqlcj:sqlcj-spring-boot-starter")
                }

                tasks.register("printModules") {
                    val classPaths = listOf("compileClasspath", "runtimeClasspath")
                        .associateWith { configurations[it].incoming.artifacts.resolvedArtifacts }

                    doLast {
                        classPaths.forEach { (name, artifacts) ->
                            artifacts.get().forEach { println("$name ${it.id.componentIdentifier.displayName}") }
                        }
                    }
                }
                """.formatted(STAGED_REPOSITORIES, SQLCJ_VERSION)
        );
        write(
            "src/main/java/com/example/app/App.java",
            """
                package com.example.app;

                import org.springframework.boot.SpringApplication;
                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class App {

                    public static void main(String[] args) {
                        SpringApplication.run(App.class, args);
                    }
                }
                """
        );

        BuildResult result = build("build", "printModules");

        for (String classPath : List.of("compileClasspath", "runtimeClasspath")) {
            String prefix = classPath + " ";
            List<String> modules = result.getOutput()
                .lines()
                .filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length()))
                .toList();

            assertTrue(
                modules.contains("org.springframework.boot:spring-boot-starter-jdbc:4.0.0"),
                result.getOutput()
            );
            assertEquals(
                List.of(),
                modules.stream()
                    .filter(module -> module.startsWith("org.springframework.boot:"))
                    .filter(module -> !module.endsWith(":4.0.0"))
                    .toList(),
                classPath
            );
            assertEquals(
                List.of(),
                modules.stream()
                    .filter(module -> module.startsWith("org.junit") || module.startsWith("com.h2database:"))
                    .toList(),
                classPath
            );
        }
    }

    /**
     * Asserts that a package's manifest, and the source and the class of each
     * of its types, all exist or are all absent.
     */
    private void assertPackage(boolean exists, String directory, String... types) {
        Path sources = project.resolve(OUTPUT_DIRECTORY).resolve(directory);
        Path classes = project.resolve("build/classes/java/main").resolve(directory);
        List<Path> files = new ArrayList<>(List.of(sources.resolve("sqlcj-manifest.txt")));

        for (String type : types) {
            files.add(sources.resolve(type + ".java"));
            files.add(classes.resolve(type + ".class"));
        }

        for (Path file : files) {
            assertEquals(exists, Files.isRegularFile(file), file.toString());
        }
    }

    static boolean dockerAvailable() {
        return DockerClientFactory.instance().isDockerAvailable();
    }

    /** A project of one query over {@link #USERS}, which nothing generates. */
    private void writeVerifiedProject(String configuration) throws IOException {
        write("settings.gradle.kts", "rootProject.name = \"sqlcj-verify\"\n");
        write("build.gradle.kts", buildScript() + configuration);
        write("sqlcj.yaml", CONFIGURATION);
        write("sql/migrations/V1__create_users.sql", USERS);
        write("sql/queries.sql", "-- name: ListUsers :many\nSELECT * FROM users;\n");
    }

    private static void migrate(PostgreSQLContainer<?> postgres, String database, String sql) throws Exception {
        for (
            List<String> command : List.of(
                List.of("createdb", "-U", postgres.getUsername(), database),
                List.of("psql", "-U", postgres.getUsername(), "-d", database, "-c", sql)
            )
        ) {
            Container.ExecResult result = postgres.execInContainer(command.toArray(String[]::new));

            assertEquals(0, result.getExitCode(), result.getStderr());
        }
    }

    /** A failing verification that reuses the configuration cache entry. */
    private BuildResult reuse(Map<String, String> environment) {
        BuildResult result = runner(environment, "verifySqlcj", "--configuration-cache").buildAndFail();

        assertTrue(result.getOutput().contains("Reusing configuration cache"), result.getOutput());

        return result;
    }

    private void assertVerificationFails(BuildResult result, String diagnostic) {
        String output = result.getOutput();

        assertEquals(TaskOutcome.FAILED, outcome(result, VERIFY_TASK_PATH));
        assertTrue(output.contains(diagnostic), output);
        assertTrue(output.contains("sqlcj verify failed; see the diagnostics above"), output);
        assertFalse(output.contains(PASSWORD), output);
    }

    private static void assertHoldsNoPassword(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }

        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertFalse(
                    Files.readString(file, StandardCharsets.ISO_8859_1).contains(PASSWORD),
                    file.toString()
                );
            }
        }
    }

    /** A project that applies the plugin and resolves the matching runtime. */
    private String buildScript() {
        return """
            plugins {
                id("org.sqlcj")
            }

            %s
            dependencies {
                implementation(platform("org.sqlcj:sqlcj-bom:%s"))
                implementation("org.sqlcj:sqlcj-runtime")
            }
            """.formatted(STAGED_REPOSITORIES, SQLCJ_VERSION);
    }

    /**
     * A Maven repository holding one sqlcj runtime of {@code version}, whose
     * JAR is empty because the build fails before anything compiles against
     * it.
     */
    private Path writeRuntimeRepository(String version) throws IOException {
        Path repository = repositories.resolve("runtime");
        Path module = Files.createDirectories(
            repository.resolve("org/sqlcj/sqlcj-runtime").resolve(version)
        );

        Files.writeString(
            module.resolve("sqlcj-runtime-%s.pom".formatted(version)),
            """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.sqlcj</groupId>
                    <artifactId>sqlcj-runtime</artifactId>
                    <version>%s</version>
                </project>
                """.formatted(version),
            StandardCharsets.UTF_8
        );

        try (
            OutputStream jar = Files.newOutputStream(
                module.resolve("sqlcj-runtime-%s.jar".formatted(version))
            )
        ) {
            new ZipOutputStream(jar).finish();
        }

        return repository;
    }

    private BuildResult build(String... arguments) {
        return runner(arguments).build();
    }

    private BuildResult buildAndFail(String... arguments) {
        return runner(arguments).buildAndFail();
    }

    private GradleRunner runner(String... arguments) {
        List<String> all = new ArrayList<>(List.of(arguments));

        all.add("--warning-mode=fail");

        String mavenRepositoryLocal = System.getProperty("maven.repo.local");

        if (mavenRepositoryLocal != null) {
            all.add("-Dmaven.repo.local=" + mavenRepositoryLocal);
        }

        return GradleRunner.create()
            .withProjectDir(project.toFile())
            .withPluginClasspath()
            .withArguments(all)
            .forwardOutput();
    }

    /**
     * A runner whose build sees this process's environment, with exactly the
     * given sqlcj variables.
     */
    private GradleRunner runner(Map<String, String> variables, String... arguments) {
        Map<String, String> environment = new HashMap<>(System.getenv());

        environment.keySet().removeIf(name -> name.startsWith("SQLCJ_"));
        environment.putAll(variables);

        return runner(arguments).withEnvironment(environment);
    }

    private TaskOutcome outcome(BuildResult result) {
        return outcome(result, TASK_PATH);
    }

    private TaskOutcome outcome(BuildResult result, String taskPath) {
        BuildTask task = result.task(taskPath);

        assertNotNull(task, result.getOutput());

        return task.getOutcome();
    }

    private void write(String path, String content) throws IOException {
        Path file = project.resolve(path);

        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private void copy(String fixture, String path) throws IOException {
        Path file = project.resolve(path);

        Files.createDirectories(file.getParent());

        try (
            InputStream content = SqlcjPluginFunctionalTest.class
                .getResourceAsStream(FIXTURE + fixture)
        ) {
            assertNotNull(content, fixture);

            Files.copy(content, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
