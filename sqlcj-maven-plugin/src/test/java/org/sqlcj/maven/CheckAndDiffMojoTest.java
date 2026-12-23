package org.sqlcj.maven;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Exercises the {@code check} and {@code diff} goals in an isolated project
 * directory, with the mojos constructed directly over a project and a
 * capturing log.
 */
class CheckAndDiffMojoTest {

    private static final String CONFIGURATION = """
        version: "1"
        sql:
          - name: Users
            schema: schema.sql
            queries: queries.sql
        java:
          package: dev.example.generated
          out: generated
        """;

    @TempDir
    Path directory;

    private final CapturingLog log = new CapturingLog();

    @BeforeEach
    void writeProject() throws IOException {
        Files.writeString(directory.resolve("sqlcj.yaml"), CONFIGURATION);
        Files.writeString(
            directory.resolve("schema.sql"),
            "CREATE TABLE users (id BIGINT NOT NULL, name TEXT);"
        );
        Files.writeString(
            directory.resolve("queries.sql"),
            """
                -- name: GetUser :one
                SELECT id, name
                FROM users
                WHERE id = $1;
                """
        );
    }

    @Test
    void shouldSucceedOnFreshOutput() throws Exception {
        execute(new GenerateMojo());

        Map<String, String> generated = generatedContents();

        assertEquals(List.of(), execute(new CheckMojo()).getCompileSourceRoots());
        assertEquals(List.of(), execute(new DiffMojo()).getCompileSourceRoots());

        assertEquals(List.of(), log.errors);
        assertEquals(generated, generatedContents());
    }

    /**
     * Renaming the group makes the next generation add one repository, remove
     * the other, and change the manifest. Only {@code diff} compares the
     * output, and it lists the files in the command's order.
     */
    @Test
    void shouldListStaleFilesInDiffOnly() throws Exception {
        execute(new GenerateMojo());

        Map<String, String> generated = generatedContents();

        Files.writeString(
            directory.resolve("sqlcj.yaml"),
            CONFIGURATION.replace("name: Users", "name: People")
        );

        execute(new CheckMojo());

        assertEquals(List.of(), log.errors);

        MojoFailureException failure = assertThrows(
            MojoFailureException.class,
            () -> execute(new DiffMojo())
        );

        Path output = directory.resolve("generated/dev/example/generated");

        assertEquals(
            "sqlcj output is stale; run the generate goal (mvn sqlcj:generate) to update it",
            failure.getMessage()
        );
        assertEquals(
            List.of(
                "added " + output.resolve("repositories/PeopleRepository.java"),
                "removed " + output.resolve("repositories/UsersRepository.java"),
                "changed " + output.resolve("sqlcj-manifest.txt")
            ),
            log.errors
        );
        assertEquals(generated, generatedContents());
    }

    @Test
    void shouldReportTheDiagnosticsOfGenerate() throws Exception {
        Files.writeString(
            directory.resolve("queries.sql"),
            """
                -- name: GetUser :one
                SELECT nickname
                FROM users;

                -- name: ListUsers :many
                SELECT id
                FROM users
                WHERE id = $2;
                """
        );

        List<String> expected = diagnostics(
            new GenerateMojo(),
            "sqlcj generation failed; see the diagnostics above"
        );

        assertEquals(2, expected.size());
        assertEquals(
            expected,
            diagnostics(new CheckMojo(), "sqlcj check failed; see the diagnostics above")
        );
        assertEquals(
            expected,
            diagnostics(new DiffMojo(), "sqlcj diff failed; see the diagnostics above")
        );
        assertFalse(Files.exists(directory.resolve("generated")));
    }

    /** A skipped goal does not even look for the configuration file. */
    @Test
    void shouldReadNothingWhenSkipped() throws Exception {
        Files.delete(directory.resolve("sqlcj.yaml"));

        for (SqlcjMojo mojo : List.of(new CheckMojo(), new DiffMojo())) {
            mojo.skip = true;

            execute(mojo);
        }

        assertEquals(List.of("Skipping sqlcj check", "Skipping sqlcj diff"), log.messages);
        assertEquals(List.of(), log.errors);
        assertFalse(Files.exists(directory.resolve("generated")));
    }

    /** Runs one goal over the project and returns the project it ran in. */
    private MavenProject execute(SqlcjMojo mojo) throws MojoFailureException {
        MavenProject project = new MavenProject();

        project.setFile(directory.resolve("pom.xml").toFile());

        mojo.project = project;
        mojo.setLog(log);

        mojo.execute();

        return project;
    }

    /** What a goal that fails with {@code message} logs as errors. */
    private List<String> diagnostics(SqlcjMojo mojo, String message) {
        log.errors.clear();

        MojoFailureException failure = assertThrows(
            MojoFailureException.class,
            () -> execute(mojo)
        );

        assertEquals(message, failure.getMessage());

        return List.copyOf(log.errors);
    }

    /** The content of every file of the output directory, by path. */
    private Map<String, String> generatedContents() throws IOException {
        Map<String, String> contents = new TreeMap<>();

        try (Stream<Path> paths = Files.walk(directory.resolve("generated"))) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                contents.put(path.toString(), Files.readString(path));
            }
        }

        return contents;
    }

    /** A log that keeps the lines the goals write to it. */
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
    }
}
