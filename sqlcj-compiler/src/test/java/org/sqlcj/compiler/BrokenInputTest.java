package org.sqlcj.compiler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.YamlConfigLoader;
import org.sqlcj.diagnostic.Diagnostic;
import org.sqlcj.diagnostic.SourceRange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Input that is damaged or extreme gets a clear message at the right place. */
class BrokenInputTest {

    private static final String SCHEMA = "CREATE TABLE users (id bigint PRIMARY KEY, name text NOT NULL);\n";

    private static final String CONFIGURATION = """
        version: "1"
        sql:
          - name: User
            schema: schema.sql
            queries: queries.sql
        java:
          package: com.example.db
          out: out
        """;

    @TempDir
    Path directory;

    private Path configFile;

    @BeforeEach
    void writeProject() throws IOException {
        configFile = Files.writeString(directory.resolve("sqlcj.yaml"), CONFIGURATION);

        Files.writeString(directory.resolve("schema.sql"), SCHEMA);
        Files.writeString(directory.resolve("queries.sql"), "-- name: GetUser :one\nSELECT id FROM users;\n");
    }

    @Test
    void shouldRejectASecondStatementThatAMisspelledHeaderLeaves() {
        Diagnostic diagnostic = only(rejectedQueries("""
            -- name: ListUsers :many
            SELECT id FROM users;
            -- nmae: DeleteUsers :exec
            DELETE FROM users;
            """));

        assertEquals(1, diagnostic.line());
        assertEquals(new SourceRange(4, 1, 4, 7), diagnostic.range());
        assertTrue(diagnostic.message().contains("is one statement, but this one has 2"), diagnostic.message());
    }

    @Test
    void shouldRejectAQueryNestedTooDeeplyAndGoOnWithTheNext() throws InterruptedException {
        String queries = "-- name: Deep :one\nSELECT " + "(SELECT ".repeat(900) + "1" + ")".repeat(900)
            + " AS one;\n-- name: Unknown :many\nSELECT nmae FROM users;\n";
        AtomicReference<List<Diagnostic>> diagnostics = new AtomicReference<>();
        Thread thread = new Thread(null, () -> diagnostics.set(rejectedQueries(queries)), "small-stack", 512 * 1024);

        thread.start();
        thread.join();

        assertEquals(List.of(1, 3), diagnostics.get().stream().map(Diagnostic::line).toList());
        assertTrue(diagnostics.get().get(0).message().endsWith("is nested too deeply"));
    }

    @Test
    void shouldRejectAPathNoFileCanHave() {
        assertConfiguration(
            CONFIGURATION.replace("schema.sql", "\"\\0\""),
            0,
            "'sql[0].schema' value '\\u0000' is not a valid path"
        );
    }

    @Test
    void shouldRejectTheCharacterThatEndsTheTextForPostgresql() {
        Diagnostic query = only(rejectedQueries("-- name: GetUser :one\nSELECT id\nFROM users\0 WHERE nonsense;\n"));

        assertEquals(new SourceRange(3, 11, 3, 12), query.range());

        Diagnostic schema = only(rejected(SCHEMA + "\n\0CREATE TABLE broken (;\n", ""));

        assertEquals(3, schema.line());
    }

    /** Without one analysis for each view, every view here doubles the work. */
    @Test
    void shouldAnalyzeAViewThatIsReadTwiceOnce() {
        StringBuilder schema = new StringBuilder(SCHEMA).append("CREATE VIEW v0 AS SELECT id FROM users;\n");

        for (int view = 1; view <= 30; view++) {
            schema.append(
                "CREATE VIEW v%1$d AS SELECT a.id FROM v%2$d a JOIN v%2$d b ON a.id = b.id;\n"
                    .formatted(view, view - 1)
            );
        }

        assertTimeoutPreemptively(
            Duration.ofSeconds(30),
            () -> analyze(schema.toString(), "-- name: ListIds :many\nSELECT id FROM v30;\n")
        );
    }

    @Test
    void shouldNameTheLineOfAStatementTheSchemaCannotApply() {
        Diagnostic diagnostic = only(rejected(SCHEMA + "\nALTER TABLE users\n    DROP COLUMN nosuch;\n", ""));

        assertEquals(3, diagnostic.line());
        assertEquals("Invalid schema source: Column not found in table users: nosuch", diagnostic.message());
    }

    @Test
    void shouldMarkTheTextASyntaxErrorIsAt() {
        Diagnostic diagnostic = only(rejectedQueries("""
            -- name: GetUser :one
            SELECT id
            FROM users
            WHERE id = = :id;
            """));

        assertEquals(1, diagnostic.line());
        assertEquals(new SourceRange(4, 12, 4, 13), diagnostic.range());

        Diagnostic atTheEnd = only(rejectedQueries("-- name: GetUser :one\nSELECT id\nFROM"));

        assertEquals(new SourceRange(3, 1, 3, 5), atTheEnd.range());
    }

    @Test
    void shouldNameTheLineOfAConfigurationError() {
        assertConfiguration(CONFIGURATION.replace("queries:", "querys:"), 5, "unknown field 'sql[0].querys' at line 5");
        assertConfiguration(
            CONFIGURATION.replace("schema.sql", "42"),
            4,
            "invalid 'sql[0].schema' value '42' of type number, expected a string at line 4"
        );
    }

    @Test
    void shouldSayThatAFileIsNotUtf8() throws IOException {
        byte[] latin1 = "-- name: GetUser :one\n-- caf\u00e9\nSELECT id FROM users;\n"
            .getBytes(StandardCharsets.ISO_8859_1);

        Files.write(directory.resolve("queries.sql"), latin1);

        Diagnostic diagnostic = only(
            assertThrows(CompilationException.class, () -> analyze(Map.of())).details()
        );

        assertTrue(diagnostic.message().endsWith("queries.sql: The file is not valid UTF-8"), diagnostic.message());

        Files.write(configFile, (CONFIGURATION + "# caf\u00e9\n").getBytes(StandardCharsets.ISO_8859_1));

        assertTrue(
            assertThrows(ConfigurationException.class, () -> new YamlConfigLoader().load(configFile)).getMessage()
                .endsWith("sqlcj.yaml: The file is not valid UTF-8")
        );
    }

    /** Only an editor can hold half of a surrogate pair, which Java encodes as one byte. */
    @Test
    void shouldKeepThePositionsAfterHalfASurrogatePair() {
        analyze("/* \uD800 */ " + SCHEMA, "-- name: GetUser :one\nSELECT id /* \uD800 */ FROM users WHERE id = :id;\n");
    }

    @Test
    void shouldKeepAMessageShortAndOnOneLine() {
        Diagnostic diagnostic = only(rejected(SCHEMA + "SELECT '\f" + "x\n".repeat(2000), ""));

        assertTrue(diagnostic.message().length() < 400, diagnostic.message());
        assertTrue(diagnostic.message().contains("\\u000cx\\nx"), diagnostic.message());

        assertConfiguration(
            CONFIGURATION.replace("name: User", "name: \"a\\nb\""),
            0,
            "'sql[0].name' value 'a\\nb' is not a valid Java identifier for a generated repository name"
        );
    }

    @Test
    void shouldNameTheLineOfAQueryThatHasNoJavaNameOfItsOwn() throws IOException {
        Files.writeString(
            directory.resolve("queries.sql"),
            "-- name: getUser :one\nSELECT id FROM users;\n-- name: GetUser :one\nSELECT id FROM users;\n"
        );

        Diagnostic diagnostic = only(
            assertThrows(
                CompilationException.class,
                () -> new SqlcjCompiler().check(new YamlConfigLoader().load(configFile), configFile)
            ).details()
        );

        assertEquals(3, diagnostic.line());
        assertEquals(directory.resolve("queries.sql"), diagnostic.file());
    }

    private void assertConfiguration(String yaml, int line, String reason) {
        ConfigurationException exception = assertThrows(ConfigurationException.class, () -> {
            Files.writeString(configFile, yaml);

            new YamlConfigLoader().load(configFile);
        });

        assertEquals("Invalid configuration in %s: %s".formatted(configFile, reason), exception.getMessage());
        assertEquals(line, exception.line());
    }

    private static Diagnostic only(List<Diagnostic> diagnostics) {
        assertEquals(1, diagnostics.size(), diagnostics.toString());

        return diagnostics.get(0);
    }

    private List<Diagnostic> rejectedQueries(String queries) {
        return rejected(SCHEMA, queries);
    }

    private List<Diagnostic> rejected(String schema, String queries) {
        return assertThrows(CompilationException.class, () -> analyze(schema, queries)).details();
    }

    private void analyze(String schema, String queries) {
        analyze(Map.of(directory.resolve("schema.sql"), schema, directory.resolve("queries.sql"), queries));
    }

    private void analyze(Map<Path, String> texts) {
        new SqlcjCompiler().analyze(new YamlConfigLoader().load(configFile), configFile, texts);
    }
}
