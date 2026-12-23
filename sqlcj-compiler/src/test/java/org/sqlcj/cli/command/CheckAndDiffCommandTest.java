package org.sqlcj.cli.command;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the {@code check} and {@code diff} commands beside
 * {@code generate}, over a configuration of two packages: they report what it
 * reports, {@code diff} lists what it then changes on disk, and neither writes.
 */
class CheckAndDiffCommandTest {

    private static final String SCHEMA = """
        CREATE TABLE users
        (
            id   BIGINT NOT NULL,
            name VARCHAR(255)
        );
        """;

    private static final String GET_USER = """
        -- name: GetUser :one
        SELECT id, name
        FROM users
        WHERE id = $1;
        """;

    private static final String LIST_USERS = """

        -- name: ListUsers :many
        SELECT *
        FROM users;
        """;

    private static final String CONFIGURATION = """
        version: "1"
        sql:
          - name: Users
            schema: schema.sql
            queries: queries.sql
          - name: Admin
            schema: schema.sql
            queries: admin.sql
            java: { package: com.x.admin }
        java:
          package: com.x.app
          out: generated
        """;

    private static final String REPOSITORY = "com/x/app/repositories/UsersRepository.java";

    private static final String ROW = "com/x/app/rows/UsersRow.java";

    private static final String MANIFEST = "com/x/app/sqlcj-manifest.txt";

    @TempDir
    Path workingDirectory;

    @Test
    void shouldCheckWithoutCreatingTheOutputDirectory() throws Exception {
        writeProject();

        Map<String, String> before = files();

        assertEquals(new Result(0, "", ""), run("check"));
        assertEquals(before, files());
        assertFalse(Files.exists(output()));
    }

    @Test
    void shouldCheckWithoutTouchingStaleOutput() throws Exception {
        writeProject();
        generate();
        write("queries.sql", GET_USER);

        Map<String, String> before = files();

        assertEquals(new Result(0, "", ""), run("check"));
        assertEquals(before, files());
    }

    @Test
    void shouldReportAnInvalidConfigurationAsGenerateDoes() throws Exception {
        writeProject();
        write("sqlcj.yaml", CONFIGURATION.replace("out: generated", "output: generated"));

        assertSameDiagnostics(1);
    }

    @Test
    void shouldReportTheRejectedQueriesOfBothEntriesAsGenerateDoes() throws Exception {
        writeProject();
        write("queries.sql", GET_USER.replace("name\n", "missing\n"));
        write("admin.sql", GET_USER.replace("name\n", "absent\n"));

        assertSameDiagnostics(2);
    }

    @Test
    void shouldReportAnInvalidSchemaAsGenerateDoes() throws Exception {
        writeProject();
        write("schema.sql", "CREATE TABLE users (id BIGINT NOT NULL,, name TEXT);\n");

        assertSameDiagnostics(1);
    }

    @Test
    void shouldReportAnEditedManifestAsGenerateDoes() throws Exception {
        writeProject();
        generate();
        write("generated/" + MANIFEST, REPOSITORY + "\n");

        assertSameDiagnostics(1);
    }

    @Test
    void shouldReportAPackageOfAnotherConfigurationAsGenerateDoes() throws Exception {
        writeProject();
        generate();
        Files.move(workingDirectory.resolve("sqlcj.yaml"), workingDirectory.resolve("other.yaml"));

        assertSameDiagnostics(1, "--config", "other.yaml");
    }

    @Test
    void shouldReportAHandWrittenFileAsGenerateDoes() throws Exception {
        writeProject();
        write("generated/" + REPOSITORY, "// hand written\n");

        assertSameDiagnostics(1);
    }

    @Test
    void shouldListEveryFileBeforeTheFirstGeneration() throws Exception {
        writeProject();

        Map<String, String> before = files();

        run("diff");

        assertFalse(Files.exists(output()));
        assertEquals(before, files());

        assertStale(
            "added com/x/admin/repositories/AdminRepository.java",
            "added com/x/admin/rows/UsersRow.java",
            "added com/x/admin/sqlcj-manifest.txt",
            "added " + REPOSITORY,
            "added " + ROW,
            "added " + MANIFEST
        );
    }

    @Test
    void shouldListAnEditedAndADeletedFile() throws Exception {
        writeProject();
        generate();

        Path admin = output().resolve("com/x/admin/repositories/AdminRepository.java");

        Files.writeString(admin, Files.readString(admin) + "\n");
        Files.delete(output().resolve(ROW));

        assertStale(
            "changed com/x/admin/repositories/AdminRepository.java",
            "added " + ROW
        );
    }

    @Test
    void shouldListAChangedAndAMissingManifest() throws Exception {
        writeProject();
        generate();

        Path manifest = output().resolve(MANIFEST);

        Files.writeString(manifest, Files.readString(manifest) + "# note\n");
        Files.delete(output().resolve("com/x/admin/sqlcj-manifest.txt"));

        assertStale("added com/x/admin/sqlcj-manifest.txt", "changed " + MANIFEST);
    }

    @Test
    void shouldListTheFileARemovedQueryLeavesBehind() throws Exception {
        writeProject();
        generate();
        write("queries.sql", GET_USER);

        assertStale("changed " + REPOSITORY, "removed " + ROW, "changed " + MANIFEST);
    }

    /** A renamed entry leaves its old file while its new file does not exist yet. */
    @Test
    void shouldListTheFileARenamedEntryLeavesBehind() throws Exception {
        writeProject();
        generate();
        write("sqlcj.yaml", CONFIGURATION.replace("name: Users", "name: People"));

        assertStale(
            "added com/x/app/repositories/PeopleRepository.java",
            "removed " + REPOSITORY,
            "changed " + MANIFEST
        );
    }

    @Test
    void shouldListEveryFileOfAPackageNoLongerGenerated() throws Exception {
        writeProject();
        generate();

        int admin = CONFIGURATION.indexOf("  - name: Admin");

        write(
            "sqlcj.yaml",
            CONFIGURATION.substring(0, admin) + CONFIGURATION.substring(CONFIGURATION.indexOf("java:\n"))
        );

        assertStale(
            "removed com/x/admin/repositories/AdminRepository.java",
            "removed com/x/admin/rows/UsersRow.java",
            "removed com/x/admin/sqlcj-manifest.txt"
        );
    }

    /** {@code generate} keeps a listed file a reader took over, so it is not stale. */
    @Test
    void shouldNotListAListedFileWithoutTheGeneratedNotice() throws Exception {
        writeProject();
        generate();
        write("queries.sql", GET_USER);
        write("generated/" + ROW, "// hand written now\n");

        assertStale("changed " + REPOSITORY, "changed " + MANIFEST);
    }

    private void writeProject() throws IOException {
        write("schema.sql", SCHEMA);
        write("queries.sql", GET_USER + LIST_USERS);
        write("admin.sql", GET_USER + LIST_USERS);
        write("sqlcj.yaml", CONFIGURATION);
    }

    private void write(String name, String content) throws IOException {
        Path file = workingDirectory.resolve(name);

        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private Path output() {
        return workingDirectory.resolve("generated");
    }

    private void generate() throws IOException, InterruptedException {
        assertEquals(new Result(0, "", ""), run("generate"));
    }

    /** All three commands fail with the same diagnostics and write nothing. */
    private void assertSameDiagnostics(int count, String... arguments) throws Exception {
        Map<String, String> before = files();

        Result generate = run("generate", arguments);

        assertEquals(1, generate.exitCode(), generate.error());
        assertEquals("", generate.output());
        assertEquals(count, generate.error().lines().count(), generate.error());

        assertEquals(generate, run("check", arguments));
        assertEquals(generate, run("diff", arguments));
        assertEquals(before, files());
    }

    /**
     * {@code diff} lists exactly these files and writes nothing,
     * {@code generate} then changes exactly them, and {@code diff} is clean.
     */
    private void assertStale(String... changes) throws Exception {
        Map<String, String> before = files();

        Result diff = run("diff");

        assertEquals(before, files());
        assertEquals(3, diff.exitCode(), diff.error());
        assertEquals(
            Stream.of(changes)
                .map(change -> change.replace(" ", " " + output() + "/"))
                .toList(),
            diff.output().lines().toList()
        );
        assertEquals(
            List.of("sqlcj: Stale output: %s; run 'sqlcj generate' to update it".formatted(output())),
            diff.error().lines().toList()
        );

        generate();

        assertEquals(List.of(changes), changes(before, files()));
        assertEquals(new Result(0, "", ""), run("diff"));
    }

    /** What differs between two states of the output directory, by path. */
    private List<String> changes(Map<String, String> before, Map<String, String> after) {
        TreeSet<String> paths = new TreeSet<>(before.keySet());

        paths.addAll(after.keySet());

        List<String> changes = new ArrayList<>();

        for (String path : paths) {
            String change = !before.containsKey(path)
                ? "added "
                : !after.containsKey(path)
                    ? "removed "
                    : "changed ";

            if (!before.getOrDefault(path, "").equals(after.getOrDefault(path, ""))) {
                changes.add(change + path.substring("generated/".length()));
            }
        }

        return changes;
    }

    /** The content of every file of the working directory, by relative path. */
    private Map<String, String> files() throws IOException {
        Map<String, String> files = new TreeMap<>();

        try (Stream<Path> paths = Files.walk(workingDirectory)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                files.put(workingDirectory.relativize(path).toString(), Files.readString(path));
            }
        }

        return files;
    }

    private Result run(String name, String... arguments) throws IOException, InterruptedException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");

        List<String> command = new ArrayList<>(
            List.of(
                java.toString(),
                "-classpath",
                System.getProperty("java.class.path"),
                "org.sqlcj.Main",
                name
            )
        );

        command.addAll(List.of(arguments));

        Process process = new ProcessBuilder(command)
            .directory(workingDirectory.toFile())
            .start();

        String output = new String(process.getInputStream().readAllBytes());
        String error = new String(process.getErrorStream().readAllBytes());

        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "sqlcj did not terminate");

        return new Result(process.exitValue(), output, error);
    }

    private record Result(
        int exitCode,
        String output,
        String error
    ) {
    }
}
