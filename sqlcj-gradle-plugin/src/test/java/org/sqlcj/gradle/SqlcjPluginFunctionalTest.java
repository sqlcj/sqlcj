package org.sqlcj.gradle;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.BuildTask;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

    private TaskOutcome outcome(BuildResult result) {
        BuildTask task = result.task(TASK_PATH);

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
