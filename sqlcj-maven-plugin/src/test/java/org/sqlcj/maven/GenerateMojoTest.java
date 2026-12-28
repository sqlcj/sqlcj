package org.sqlcj.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.cli.command.GenerateCommand;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the {@code generate} goal in an isolated project directory, with
 * the mojo constructed directly over a project and a capturing log.
 */
class GenerateMojoTest {

    private static final String SCHEMA = """
        CREATE TABLE users
        (
            id   BIGINT NOT NULL,
            name VARCHAR(255)
        );
        """;

    private static final String QUERIES = """
        -- name: GetUser :one
        SELECT id, name
        FROM users
        WHERE id = $1;
        """;

    /** The generated repository of the fixture, inside its output directory. */
    private static final String REPOSITORY = "dev/example/generated/repositories/UsersRepository.java";

    /** The version the goal reads from its own descriptor at run time. */
    private static final String PLUGIN_VERSION = "0.1.0-SNAPSHOT";

    @TempDir
    Path workspace;

    private final CapturingLog log = new CapturingLog();

    @Test
    void shouldGenerateFromYamlConfigurationInProjectBaseDirectory() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "generated");

        mojo(project).execute();

        Path generated = project.resolve("generated").resolve(REPOSITORY);

        assertTrue(Files.exists(generated));

        String source = Files.readString(generated);

        assertTrue(source.contains("public final class UsersRepository {"));
        assertTrue(source.contains("public GetUserResult getUser(Long id)"));
        assertEquals(List.of(), log.errors());
    }

    @Test
    void shouldGenerateFromYmlConfigurationInProjectBaseDirectory() throws Exception {
        Path project = writeProject("project", "sqlcj.yml", "generated");

        mojo(project).execute();

        assertTrue(
            Files.readString(project.resolve("generated").resolve(REPOSITORY))
                .contains("public GetUserResult getUser(Long id)")
        );
        assertEquals(List.of(), log.errors());
    }

    /**
     * An explicit {@code configFile}, relative to the project's base
     * directory, names the configuration to generate from even where both
     * default names exist.
     */
    @Test
    void shouldGenerateFromExplicitConfigFileWhileBothDefaultNamesExist() throws Exception {
        Path project = writeBothDefaultConfigurations();

        GenerateMojo mojo = mojo(project);

        mojo.configFile = new File("sqlcj.yml");

        mojo.execute();

        assertTrue(Files.exists(project.resolve("generated-yml").resolve(REPOSITORY)));
        assertFalse(Files.exists(project.resolve("generated-yaml")));
        assertEquals(List.of(), log.errors());
    }

    /**
     * Both default names in one project are refused, and the advice names this
     * caller's own override rather than the command line tool's option.
     */
    @Test
    void shouldFailWhenBothDefaultConfigurationFilesExist() throws Exception {
        Path project = writeBothDefaultConfigurations();

        MojoFailureException failure = assertThrows(
            MojoFailureException.class,
            () -> mojo(project).execute()
        );

        assertEquals("sqlcj generation failed; see the diagnostics above", failure.getMessage());
        assertEquals(
            List.of(
                "sqlcj: Conflicting configuration files: %s and %s: "
                    .formatted(
                        project.resolve("sqlcj.yaml"),
                        project.resolve("sqlcj.yml")
                    )
                    + "remove one or set configFile (-Dsqlcj.config)"
            ),
            log.errors()
        );
        assertFalse(Files.exists(project.resolve("generated-yaml")));
        assertFalse(Files.exists(project.resolve("generated-yml")));
    }

    @Test
    void shouldFailWhenNoDefaultConfigurationFileExists() throws Exception {
        Path project = Files.createDirectory(workspace.resolve("project"));

        MojoFailureException failure = assertThrows(
            MojoFailureException.class,
            () -> mojo(project).execute()
        );

        assertEquals("sqlcj generation failed; see the diagnostics above", failure.getMessage());
        assertEquals(
            List.of(
                "sqlcj: Cannot find configuration file: %s: ".formatted(project)
                    + "neither sqlcj.yaml nor sqlcj.yml exists"
            ),
            log.errors()
        );
    }

    @Test
    void shouldRegisterGeneratedOutputAsCompileSourceRoot() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "target/generated-sources/sqlcj");

        GenerateMojo mojo = mojo(project);

        mojo.execute();

        assertEquals(
            List.of(project.resolve("target/generated-sources/sqlcj").toString()),
            mojo.project.getCompileSourceRoots()
        );
    }

    /**
     * The goal and the {@code generate} command generate the same bytes, the
     * output manifest included, from the same fixture.
     */
    @Test
    void shouldGenerateTheSameOutputAsTheGenerateCommand() throws Exception {
        Path byCommand = writeProject("by-command", "sqlcj.yaml", "generated");
        Path byGoal = writeProject("by-goal", "sqlcj.yaml", "generated");

        int exitCode = new CommandLine(new GenerateCommand())
            .execute("--config", byCommand.resolve("sqlcj.yaml").toString());

        assertEquals(0, exitCode);

        mojo(byGoal).execute();

        Path commandOutput = byCommand.resolve("generated");
        Path goalOutput = byGoal.resolve("generated");

        List<String> entries = generatedFiles(commandOutput);

        assertEquals(
            List.of(
                "dev/example/generated/repositories/UsersRepository.java",
                "dev/example/generated/sqlcj-manifest.txt"
            ),
            entries
        );
        assertEquals(entries, generatedFiles(goalOutput));

        for (String entry : entries) {
            assertArrayEquals(
                Files.readAllBytes(commandOutput.resolve(entry)),
                Files.readAllBytes(goalOutput.resolve(entry)),
                entry
            );
        }
    }

    /**
     * Every rejected query of one run is logged as the command line tool
     * prints it, in the source's own order, and nothing is written.
     */
    @Test
    void shouldReportEveryRejectedQueryAndFail() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "generated");

        Files.writeString(
            project.resolve("queries.sql"),
            """
                -- name: ListUsers :many
                SELECT id
                FROM users
                WHERE id = $2;

                -- name: GetUser :one
                SELECT id
                FROM users
                WHERE id = $3;
                """
        );

        MojoFailureException failure = assertThrows(
            MojoFailureException.class,
            () -> mojo(project).execute()
        );

        Path queries = project.resolve("queries.sql");

        assertEquals("sqlcj generation failed; see the diagnostics above", failure.getMessage());
        assertEquals(
            List.of(
                "sqlcj: %s:1: Invalid query 'ListUsers': ".formatted(queries)
                    + "Placeholder indexes must start at $1 without gaps, but were [2]",
                "sqlcj: %s:6: Invalid query 'GetUser': ".formatted(queries)
                    + "Placeholder indexes must start at $1 without gaps, but were [3]"
            ),
            log.errors()
        );
        assertFalse(Files.exists(project.resolve("generated")));
    }

    @Test
    void shouldFailOnConfigurationError() throws Exception {
        Path project = Files.createDirectory(workspace.resolve("project"));

        Files.writeString(
            project.resolve("sqlcj.yaml"),
            """
                version: "1"
                sql:
                  - name: Users
                    schema: schema.sql
                    queries: queries.sql
                java:
                  package: dev.example.generated
                  output: generated
                """
        );

        MojoFailureException failure = assertThrows(
            MojoFailureException.class,
            () -> mojo(project).execute()
        );

        assertEquals("sqlcj generation failed; see the diagnostics above", failure.getMessage());
        assertEquals(
            List.of(
                "sqlcj: Invalid configuration in %s: unknown field 'java.output' at line 8"
                    .formatted(project.resolve("sqlcj.yaml"))
            ),
            log.errors()
        );
        assertFalse(Files.exists(project.resolve("generated")));
    }

    /**
     * A skipped run reads no SQL and leaves every generated file of the
     * previous run as it stands, even where generating would replace it, and
     * still registers the output directory as a compile source root.
     */
    @Test
    void shouldSkipWithoutWritingOrDeletingWhileRegisteringOutput() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "generated");

        mojo(project).execute();

        Path output = project.resolve("generated");

        Map<String, byte[]> generated = generatedContents(output);

        // Renaming the group would generate another repository and delete the
        // one of the previous run.
        Files.writeString(
            project.resolve("sqlcj.yaml"),
            configuration("generated").replace("name: Users", "name: People")
        );

        GenerateMojo skipped = mojo(project);

        skipped.skip = true;

        skipped.execute();

        assertEquals(List.of("Skipping sqlcj generation"), log.messages());
        assertEquals(List.of(), log.errors());
        assertEquals(generated.keySet(), generatedContents(output).keySet());

        for (Map.Entry<String, byte[]> entry : generated.entrySet()) {
            assertArrayEquals(
                entry.getValue(),
                Files.readAllBytes(output.resolve(entry.getKey())),
                entry.getKey()
            );
        }

        assertEquals(
            List.of(output.toString()),
            skipped.project.getCompileSourceRoots()
        );
    }

    /**
     * A runtime of the plugin's own version generates, a timestamped snapshot
     * included, since Maven resolves such a snapshot to the base version the
     * project asked for.
     */
    @Test
    void shouldGenerateWhenTheResolvedRuntimeMatchesThePluginVersion() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "generated");

        GenerateMojo mojo = mojo(project);

        resolve(mojo, artifact("org.sqlcj", "sqlcj-runtime", "0.1.0-20261201.120000-1"));

        mojo.execute();

        assertTrue(Files.exists(project.resolve("generated").resolve(REPOSITORY)));
        assertEquals(List.of(), log.errors());
    }

    /**
     * A runtime of another version than the plugin's is refused with one
     * diagnostic, before anything is read or written.
     */
    @Test
    void shouldFailWhenTheResolvedRuntimeHasAnotherVersionThanThePlugin() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "generated");

        GenerateMojo mojo = mojo(project);

        resolve(mojo, artifact("org.sqlcj", "sqlcj-runtime", "0.1.0"));

        MojoFailureException failure = assertThrows(MojoFailureException.class, mojo::execute);

        assertEquals("sqlcj generation failed; see the diagnostics above", failure.getMessage());
        assertEquals(
            List.of(
                "sqlcj: The project uses sqlcj-runtime 0.1.0, "
                    + "but sqlcj-maven-plugin is 0.1.0-SNAPSHOT; "
                    + "use one sqlcj version for both, for example by importing "
                    + "org.sqlcj:sqlcj-bom 0.1.0-SNAPSHOT and setting the plugin "
                    + "to the same version"
            ),
            log.errors()
        );
        assertFalse(Files.exists(project.resolve("generated")));
        assertEquals(List.of(), mojo.project.getCompileSourceRoots());
    }

    /** A project that resolves no sqlcj runtime is not checked. */
    @Test
    void shouldGenerateWhenNoRuntimeIsResolved() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "generated");

        GenerateMojo mojo = mojo(project);

        resolve(mojo, artifact("org.postgresql", "postgresql", "42.7.14"));

        mojo.execute();

        assertTrue(Files.exists(project.resolve("generated").resolve(REPOSITORY)));
        assertEquals(List.of(), log.errors());
    }

    /** A skipped run checks no version, even where the runtime differs. */
    @Test
    void shouldSkipWithoutCheckingTheRuntimeVersion() throws Exception {
        Path project = writeProject("project", "sqlcj.yaml", "generated");

        GenerateMojo mojo = mojo(project);

        resolve(mojo, artifact("org.sqlcj", "sqlcj-runtime", "0.1.0"));

        mojo.skip = true;

        mojo.execute();

        assertEquals(List.of("Skipping sqlcj generation"), log.messages());
        assertEquals(List.of(), log.errors());
        assertEquals(
            List.of(project.resolve("generated").toString()),
            mojo.project.getCompileSourceRoots()
        );
        assertFalse(Files.exists(project.resolve("generated")));
    }

    /** The goal over one project directory, logging into {@link #log}. */
    private GenerateMojo mojo(Path baseDirectory) {
        MavenProject project = new MavenProject();

        project.setFile(baseDirectory.resolve("pom.xml").toFile());

        GenerateMojo mojo = new GenerateMojo();

        mojo.project = project;
        mojo.pluginVersion = PLUGIN_VERSION;
        mojo.setLog(log);

        return mojo;
    }

    /** The compile-scope artifacts Maven resolved for the goal's project. */
    private void resolve(GenerateMojo mojo, Artifact... artifacts) {
        mojo.project.setArtifacts(new LinkedHashSet<>(List.of(artifacts)));
    }

    private Artifact artifact(String groupId, String artifactId, String version) {
        return new DefaultArtifact(
            groupId,
            artifactId,
            version,
            "compile",
            "jar",
            null,
            new DefaultArtifactHandler("jar")
        );
    }

    /**
     * One project directory holding the schema, the queries, and a
     * configuration of the given name that generates into the given output
     * directory.
     */
    private Path writeProject(String name, String configName, String out) throws IOException {
        Path project = Files.createDirectory(workspace.resolve(name));

        Files.writeString(project.resolve("schema.sql"), SCHEMA);
        Files.writeString(project.resolve("queries.sql"), QUERIES);
        Files.writeString(project.resolve(configName), configuration(out));

        return project;
    }

    /**
     * One project directory holding both default configuration names,
     * generating into a different output directory each, so a run reveals
     * which of the two it read.
     */
    private Path writeBothDefaultConfigurations() throws IOException {
        Path project = writeProject("project", "sqlcj.yaml", "generated-yaml");

        Files.writeString(project.resolve("sqlcj.yml"), configuration("generated-yml"));

        return project;
    }

    private String configuration(String out) {
        return """
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: %s
            """.formatted(out);
    }

    /** Every file of one output directory, relative to it and sorted. */
    private List<String> generatedFiles(Path outputDirectory) throws IOException {
        try (Stream<Path> paths = Files.walk(outputDirectory)) {
            return paths.filter(Files::isRegularFile)
                .map(path -> outputDirectory.relativize(path).toString().replace('\\', '/'))
                .sorted()
                .toList();
        }
    }

    /** The bytes of every file of one output directory, by relative path. */
    private Map<String, byte[]> generatedContents(Path outputDirectory) throws IOException {
        Map<String, byte[]> contents = new LinkedHashMap<>();

        for (String entry : generatedFiles(outputDirectory)) {
            contents.put(entry, Files.readAllBytes(outputDirectory.resolve(entry)));
        }

        return contents;
    }

    /** A log that keeps the lines the goal writes to it. */
    private static final class CapturingLog extends SystemStreamLog {

        private final List<String> messages = new ArrayList<>();

        private final List<String> errors = new ArrayList<>();

        @Override
        public void info(CharSequence content) {
            messages.add(content.toString());
        }

        @Override
        public void error(CharSequence content) {
            errors.add(content.toString());
        }

        List<String> messages() {
            return List.copyOf(messages);
        }

        List<String> errors() {
            return List.copyOf(errors);
        }
    }
}
