package org.sqlcj.languageserver;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.Registration;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.eclipse.lsp4j.TextDocumentSyncOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.config.YamlConfigLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an editor receives over the protocol from the server's streams. */
class LanguageServerProtocolTest {

    private static final String SCHEMA = "CREATE TABLE users (id bigint PRIMARY KEY, name text NOT NULL);\n";

    private static final String VALID = """
        -- name: GetUser :one
        SELECT id
        FROM users;
        """;

    private static final String UNKNOWN_COLUMN = """
        -- name: GetUser :one
        SELECT id, nickname
        FROM users;
        """;

    private static final String UNKNOWN_TABLE = """
        -- name: GetUser :one
        SELECT id
        FROM accounts;
        """;

    private static final Range FIRST_LINE = range(0, 0, Integer.MAX_VALUE);

    @TempDir
    Path tempDir;

    @Test
    void shouldAnnounceFullTextAndSaveWithoutRegisteringWatchersUnasked() throws Exception {
        try (Editor editor = Editor.start()) {
            TextDocumentSyncOptions sync = editor.initialized.getCapabilities().getTextDocumentSync().getRight();

            assertEquals(true, sync.getOpenClose());
            assertEquals(TextDocumentSyncKind.Full, sync.getChange());
            assertNotNull(sync.getSave());
            assertTrue(editor.registrations.isEmpty());
        }
    }

    @Test
    void shouldRegisterFileWatchersWhereTheEditorCan() throws Exception {
        try (Editor editor = Editor.startRegisteringWatchers()) {
            Registration registration = editor.registrations.poll(30, TimeUnit.SECONDS).getRegistrations().get(0);
            JsonElement options = new Gson().toJsonTree(registration.getRegisterOptions());

            assertEquals("workspace/didChangeWatchedFiles", registration.getMethod());
            assertEquals(
                "{\"watchers\":[{\"globPattern\":\"**/*.sql\"},{\"globPattern\":\"**/sqlcj.{yaml,yml}\"}]}",
                options.toString()
            );
        }
    }

    @Test
    void shouldFollowTheUnsavedTextOfAQueryFile() throws Exception {
        String queries = uri(project(tempDir, VALID).resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, UNKNOWN_COLUMN);

            Diagnostic unknownColumn = only(editor.next(queries));

            assertEquals(range(1, 11, 19), unknownColumn.getRange());
            assertEquals(DiagnosticSeverity.Error, unknownColumn.getSeverity());
            assertEquals("sqlcj", unknownColumn.getSource());
            assertTrue(message(unknownColumn).contains("nickname"), message(unknownColumn));

            editor.change(queries, UNKNOWN_TABLE);

            assertEquals(FIRST_LINE, only(editor.next(queries)).getRange());

            editor.change(queries, VALID);

            assertEquals(List.of(), editor.next(queries));
        }
    }

    @Test
    void shouldReplaceAnOldErrorWhenAQueryIsNestedTooDeeply() throws Exception {
        String queries = uri(project(tempDir, VALID).resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, UNKNOWN_COLUMN);
            editor.next(queries);
            editor.change(
                queries,
                "-- name: GetUser :one\nSELECT " + "(SELECT ".repeat(1500) + "1" + ")".repeat(1500) + " AS one;\n"
            );

            String message = message(only(editor.next(queries)));

            assertTrue(message.endsWith("nested too deeply"), message);
        }
    }

    @Test
    void shouldMarkTheWordASyntaxErrorIsAt() throws Exception {
        String queries = uri(project(tempDir, VALID).resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, "-- name: GetUser :one\nSELECT id\nFORM users;\n");

            assertEquals(range(2, 5, 10), only(editor.next(queries)).getRange());
        }
    }

    @Test
    void shouldMarkAQueryFileThatIsNotOpenForAnUnsavedMigration() throws Exception {
        Path project = project(tempDir, VALID);
        String schema = uri(project.resolve("schema.sql"));
        String queries = uri(project.resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(schema, SCHEMA.replace("id bigint", "user_id bigint"));

            assertEquals(range(1, 7, 9), only(editor.next(queries)).getRange());

            editor.close(schema);

            assertEquals(List.of(), editor.next(queries));
        }
    }

    @Test
    void shouldMoveDiagnosticsToTheSpellingTheEditorOpensAFileUnder() throws Exception {
        Path project = project(tempDir, UNKNOWN_COLUMN);
        String queries = uri(project.resolve("queries.sql"));
        String spelled = queries.replace("queries.sql", "%71ueries.sql");

        try (Editor editor = Editor.start()) {
            editor.open(uri(project.resolve("schema.sql")), SCHEMA);

            assertEquals(1, editor.next(queries).size());

            editor.open(spelled, UNKNOWN_COLUMN);

            // An editor that takes both for one document keeps what comes last.
            assertEquals(List.of(), editor.next(queries));
            assertEquals(1, editor.next(spelled).size());
        }
    }

    @Test
    void shouldShowAConfigurationsFailuresOnItsFileUntilTheyAreCorrected() throws Exception {
        Path project = project(tempDir, VALID);
        Path configFile = project.resolve("sqlcj.yaml");
        String config = uri(configFile);
        String correct = Files.readString(configFile);

        try (Editor editor = Editor.start()) {
            Files.writeString(configFile, correct.replace("queries.sql", "missing.sql"));
            editor.open(uri(project.resolve("schema.sql")), SCHEMA);

            Diagnostic missing = only(editor.next(config));

            assertEquals(FIRST_LINE, missing.getRange());
            assertTrue(message(missing).contains("missing.sql"), message(missing));

            Files.writeString(configFile, "version: [");
            editor.filesChanged();

            Diagnostic invalid = only(editor.next(config));

            assertEquals(FIRST_LINE, invalid.getRange());
            assertTrue(message(invalid).startsWith("Invalid configuration in"), message(invalid));

            Files.writeString(configFile, correct);
            Files.writeString(project.resolve("sqlcj.yml"), correct);
            editor.filesChanged();

            Diagnostic conflict = only(editor.next(config));

            assertEquals(FIRST_LINE, conflict.getRange());
            assertTrue(message(conflict).endsWith("remove one or rename one"), message(conflict));

            Files.delete(project.resolve("sqlcj.yml"));
            editor.filesChanged();

            assertEquals(List.of(), editor.next(config));
        }
    }

    @Test
    void shouldReportAnUnforeseenFailureBesideTheOtherConfigurations() throws Exception {
        Path failing = project(tempDir.resolve("failing"), VALID);
        Path working = project(tempDir.resolve("working"), VALID);
        Path queries = working.resolve("queries.sql");

        DiagnosticsAnalysis analysis = new DiagnosticsAnalysis(new Configurations(configFile -> {
            if (configFile.startsWith(failing)) {
                throw new IllegalStateException("unforeseen");
            }

            return new YamlConfigLoader().load(configFile);
        }));

        Map<Path, Set<Diagnostic>> found = analysis.run(
            Map.of(failing.resolve("queries.sql"), VALID, queries, UNKNOWN_COLUMN)
        );
        Diagnostic internal = only(List.copyOf(found.get(failing.resolve("sqlcj.yaml"))));

        assertEquals(FIRST_LINE, internal.getRange());
        assertEquals(
            "Internal error while analyzing this configuration; please report this sqlcj defect",
            message(internal)
        );
        assertEquals(range(1, 11, 19), only(List.copyOf(found.get(queries))).getRange());
    }

    @Test
    void shouldMarkTheLineOfAnUnknownField() throws Exception {
        Path project = project(tempDir, VALID);
        Path configFile = project.resolve("sqlcj.yaml");

        Files.writeString(configFile, Files.readString(configFile) + "unknown: 1\n");

        int line = Files.readAllLines(configFile).size() - 1;

        try (Editor editor = Editor.start()) {
            editor.open(uri(project.resolve("queries.sql")), VALID);

            assertEquals(range(line, 0, Integer.MAX_VALUE), only(editor.next(uri(configFile))).getRange());
        }
    }

    @Test
    void shouldClearAFileItsConfigurationNoLongerNames() throws Exception {
        Path project = project(tempDir, UNKNOWN_COLUMN);
        String queries = uri(project.resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, UNKNOWN_COLUMN);

            assertEquals(1, editor.next(queries).size());

            Files.writeString(project.resolve("other.sql"), VALID);
            Files.writeString(project.resolve("sqlcj.yaml"), configuration("schema.sql", "other.sql"));
            editor.filesChanged();

            assertEquals(List.of(), editor.next(queries));
        }
    }

    @Test
    void shouldUseTheInnerOfTwoNestedConfigurations() throws Exception {
        project(tempDir, UNKNOWN_COLUMN);

        Path inner = project(tempDir.resolve("inner"), VALID);
        Path nested = Files.createDirectories(inner.resolve("db/queries")).resolve("queries.sql");
        String queries = uri(nested);

        Files.writeString(inner.resolve("sqlcj.yaml"), configuration("schema.sql", "db/queries/queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, UNKNOWN_COLUMN);

            // The outer configuration's own query file would be published too.
            assertEquals(range(1, 11, 19), only(editor.next(queries)).getRange());
        }
    }

    @Test
    void shouldMergeTheDiagnosticsOfTwoConfigurationsThatNameOneFile() throws Exception {
        Path shared = tempDir.resolve("queries.sql");
        Path first = project(tempDir.resolve("first"), VALID);
        Path second = project(tempDir.resolve("second"), VALID);
        String text = """
            -- name: InBoth :one
            SELECT zzzzzzzzzzzz FROM users;

            -- name: InSecond :one
            SELECT name FROM users;

            -- name: InFirst :one
            SELECT email FROM users;
            """;
        String secondSchema = SCHEMA.replace("name", "email");

        Files.writeString(shared, text);
        Files.writeString(first.resolve("sqlcj.yaml"), configuration("schema.sql", "../queries.sql"));
        Files.writeString(second.resolve("sqlcj.yaml"), configuration("schema.sql", "../queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(uri(first.resolve("schema.sql")), SCHEMA);
            editor.open(uri(second.resolve("schema.sql")), secondSchema);

            List<Range> ranges = editor.next(uri(shared)).stream().map(Diagnostic::getRange).toList();

            assertEquals(List.of(range(1, 7, 19), range(7, 7, 12), range(4, 7, 11)), ranges);
        }
    }

    @Test
    void shouldIgnoreDocumentsWithoutAFileOrAConfiguration() throws Exception {
        Path project = project(tempDir.resolve("project"), VALID);
        String queries = uri(project.resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open("untitled:Untitled-1", UNKNOWN_COLUMN);
            editor.change("untitled:Untitled-1", UNKNOWN_TABLE);
            editor.open("file:relative.sql", UNKNOWN_COLUMN);
            editor.open("not a uri", UNKNOWN_COLUMN);
            editor.open(uri(tempDir.resolve("alone.sql")), UNKNOWN_COLUMN);
            editor.close("untitled:Untitled-1");
            editor.open(queries, UNKNOWN_COLUMN);

            assertEquals(1, editor.next(queries).size());
        }
    }

    @Test
    void shouldPublishUnderTheUriTheEditorSpells() throws Exception {
        Path project = project(tempDir.resolve("a b/é#1/c:d"), VALID);
        String directory = tempDir.toUri().toString();
        String queries = directory + "a%20b/%C3%A9%231/c%3Ad/queries.sql";

        try (Editor editor = Editor.start()) {
            editor.open(queries, UNKNOWN_COLUMN);

            assertEquals(range(1, 11, 19), only(editor.next(queries)).getRange());

            // The file on disk is valid, so only the text under this URI can be wrong.
            assertEquals(VALID, Files.readString(project.resolve("queries.sql")));
            editor.close(queries);

            assertEquals(List.of(), editor.next(queries));
        }
    }

    /** Writes a project whose queries and schema are in one directory. */
    private static Path project(Path directory, String queries) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("sqlcj.yaml"), configuration("schema.sql", "queries.sql"));
        Files.writeString(directory.resolve("schema.sql"), SCHEMA);
        Files.writeString(directory.resolve("queries.sql"), queries);

        return directory;
    }

    private static String configuration(String schema, String queries) {
        return """
            version: "1"
            sql:
              - name: Users
                schema: %s
                queries: %s
            java:
              package: dev.example.generated
              out: generated
            """.formatted(schema, queries);
    }

    private static String uri(Path path) {
        return path.toUri().toString();
    }

    private static Range range(int line, int start, int end) {
        return new Range(new Position(line, start), new Position(line, end));
    }

    private static Diagnostic only(List<Diagnostic> diagnostics) {
        assertEquals(1, diagnostics.size(), diagnostics::toString);

        return diagnostics.get(0);
    }

    private static String message(Diagnostic diagnostic) {
        return diagnostic.getMessage().getLeft();
    }
}
