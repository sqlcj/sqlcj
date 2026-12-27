package org.sqlcj.languageserver;

import com.google.gson.Gson;
import org.eclipse.lsp4j.CodeLens;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.Registration;
import org.eclipse.lsp4j.ShowDocumentParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.compiler.SqlcjCompiler;
import org.sqlcj.config.YamlConfigLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The way from a query's name to its generated method and back, over the protocol. */
class NavigationProtocolTest {

    private static final String SCHEMA = "CREATE TABLE users (id bigint PRIMARY KEY, name text NOT NULL);\n";

    /** The first query imitates the method of the second, and the builder of the third has its name. */
    private static final String QUERIES = """
        -- name: GetUser :one
        -- public Long countUsers() {
        SELECT id, 'public Long countUsers() {' AS imitation
        FROM users
        WHERE id = $1;

        -- name: CountUsers :one
        SELECT count(*) FROM users;

        -- name: Name :many params
        SELECT id FROM users WHERE name = :name AND id > :id;
        """;

    private static final String GET_USER = "    public GetUserResult getUser(";
    private static final String COUNT_USERS = "    public Long countUsers(";
    private static final String NAME = "    public List<Long> name(";

    private static final String REPOSITORY = "dev/example/generated/repositories/UsersRepository.java";

    @TempDir
    Path tempDir;

    @Test
    void shouldRegisterLinksOnlyWhereTheEditorCan() throws Exception {
        try (Editor editor = Editor.startRegisteringLinks()) {
            List<Registration> registrations = editor.registrations.poll(30, TimeUnit.SECONDS).getRegistrations();

            assertEquals(1, registrations.size());
            assertEquals("textDocument/codeLens", registrations.get(0).getMethod());
            assertEquals(
                "{\"documentSelector\":[{\"scheme\":\"file\",\"pattern\":\"**/repositories/*Repository.java\"}]}",
                new Gson().toJsonTree(registrations.get(0).getRegisterOptions()).toString()
            );
        }

        try (Editor editor = Editor.start()) {
            assertEquals(true, editor.initialized.getCapabilities().getDefinitionProvider().getLeft());
            assertEquals(
                List.of("sqlcj.openQuery"),
                editor.initialized.getCapabilities().getExecuteCommandProvider().getCommands()
            );
            assertTrue(editor.registrations.isEmpty());
        }
    }

    @Test
    void shouldLeadBothWaysFromUnsavedText() throws Exception {
        Path project = generated(tempDir, QUERIES);
        Path repository = project.resolve("generated").resolve(REPOSITORY);
        String queries = uri(project.resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, QUERIES);

            assertEquals(List.of(location(repository, GET_USER)), editor.definition(queries, 0, 9));
            assertEquals(List.of(location(repository, COUNT_USERS)), editor.definition(queries, 6, 12));
            assertEquals(List.of(location(repository, NAME)), editor.definition(queries, 9, 13));

            editor.change(queries, "\n\n" + QUERIES.replace("name: CountUsers", "name:   CountUsers"));

            assertEquals(List.of(location(repository, COUNT_USERS)), editor.definition(queries, 8, 11));

            List<? extends CodeLens> links = editor.links(uri(repository));

            assertEquals(
                List.of(
                    methodRange(repository, GET_USER),
                    methodRange(repository, COUNT_USERS),
                    methodRange(repository, NAME)
                ),
                links.stream().map(CodeLens::getRange).toList()
            );
            assertEquals("Go to SQL Query", links.get(0).getCommand().getTitle());
            assertEquals("sqlcj.openQuery", links.get(0).getCommand().getCommand());
            assertEquals(
                "[\"" + uri(repository) + "\",\"getUser\"]",
                new Gson().toJson(links.get(0).getCommand().getArguments())
            );

            editor.click(links.get(0));
            editor.click(links.get(1));
            editor.click(links.get(2));

            assertShown(editor, queries, range(2, 9, 16));
            assertShown(editor, queries, range(8, 11, 21));
            assertShown(editor, queries, range(11, 9, 13));
            assertNothingMore(editor);
        }
    }

    @Test
    void shouldLeadBothWaysWithAnErrorInAnotherQueryAndInTheSchema() throws Exception {
        Path project = generated(tempDir, QUERIES);
        Path repository = project.resolve("generated").resolve(REPOSITORY);
        String queries = uri(project.resolve("queries.sql"));
        String schema = uri(project.resolve("schema.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, QUERIES.replace("GetUser :one", "GetUser :unknown"));

            assertEquals(1, editor.next(queries).size());
            assertLeadsBothWays(editor, queries, repository);

            editor.open(schema, "CREATE TABLE users (");

            assertEquals(2, editor.nextOfFiles(2).size());
            assertLeadsBothWays(editor, queries, repository);
        }
    }

    private static void assertLeadsBothWays(Editor editor, String queries, Path repository) throws Exception {
        assertEquals(List.of(location(repository, COUNT_USERS)), editor.definition(queries, 6, 9));

        editor.click(editor.links(uri(repository)).get(1));

        assertShown(editor, queries, range(6, 9, 19));
        assertNothingMore(editor);
    }

    /** A formatter may have indented the repository with tabs. */
    @Test
    void shouldCountATabAsOneCharacter() throws Exception {
        Path project = generated(tempDir, QUERIES);
        Path repository = project.resolve("generated").resolve(REPOSITORY);
        String queries = uri(project.resolve("queries.sql"));

        Files.writeString(repository, Files.readString(repository).replace(COUNT_USERS, "\tpublic Long countUsers("));

        try (Editor editor = Editor.start()) {
            editor.open(queries, QUERIES);

            assertEquals(
                List.of(location(repository, "\tpublic Long countUsers(")),
                editor.definition(queries, 6, 9)
            );
        }
    }

    @Test
    void shouldGiveTheMethodOfEveryEntryAndConfigurationThatNamesTheFile() throws Exception {
        Path project = project(tempDir.resolve("project"), QUERIES, """
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
              - name: Members
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);
        Path broken = project(tempDir.resolve("broken"), QUERIES, "version: [");
        Path users = project.resolve("generated").resolve(REPOSITORY);
        String queries = uri(project.resolve("queries.sql"));

        generate(project.resolve("sqlcj.yaml"));

        try (Editor editor = Editor.start()) {
            editor.open(uri(broken.resolve("schema.sql")), SCHEMA);
            editor.open(queries, QUERIES);

            assertEquals(
                List.of(
                    location(users, COUNT_USERS),
                    location(users.resolveSibling("MembersRepository.java"), COUNT_USERS)
                ),
                editor.definition(queries, 6, 9)
            );
            assertEquals(1, editor.next(uri(broken.resolve("sqlcj.yaml"))).size());
        }
    }

    @Test
    void shouldGiveNoMethodOutsideANameOrWithoutOne() throws Exception {
        Path project = generated(tempDir, QUERIES);
        Path repository = project.resolve("generated").resolve(REPOSITORY);
        String queries = uri(project.resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, QUERIES);

            // The name takes the characters 9 to 16 of its line, its end included.
            assertEquals(1, editor.definition(queries, 0, 16).size());
            assertEquals(List.of(), editor.definition(queries, 0, 8));
            assertEquals(List.of(), editor.definition(queries, 0, 17));
            assertEquals(List.of(), editor.definition(queries, 1, 10));

            editor.change(queries, QUERIES.replace("GetUser", "FindUser"));

            assertEquals(List.of(), editor.definition(queries, 0, 10));
            assertEquals(1, editor.definition(queries, 6, 10).size());

            Files.delete(repository);

            assertEquals(List.of(), editor.definition(queries, 6, 10));
        }
    }

    @Test
    void shouldTellThatTheQueryOfALinkWasRenamed() throws Exception {
        Path project = generated(tempDir, QUERIES);
        String queries = uri(project.resolve("queries.sql"));

        try (Editor editor = Editor.start()) {
            editor.open(queries, QUERIES);

            CodeLens link = editor.links(uri(project.resolve("generated").resolve(REPOSITORY))).get(0);

            editor.change(queries, QUERIES.replace("GetUser", "FindUser"));
            editor.click(link);

            assertEquals(
                new MessageParams(
                    MessageType.Warning,
                    "No SQL query found for the method 'getUser'; generate again or correct the configuration"
                ),
                editor.messages.poll()
            );
            assertNothingMore(editor);
        }
    }

    /** No document is open, and no search from the repository's directory finds this configuration. */
    @Test
    void shouldOpenTheQueryOfAConfigurationOfAnotherNameAndPlace() throws Exception {
        Path project = project(tempDir.resolve("app"), QUERIES, configuration("../build/generated"));
        Path configFile = Files.move(project.resolve("sqlcj.yaml"), project.resolve("database.yaml"));

        generate(configFile);

        try (Editor editor = Editor.start()) {
            editor.click(editor.links(uri(tempDir.resolve("build/generated").resolve(REPOSITORY))).get(1));

            assertShown(editor, uri(project.resolve("queries.sql")), range(6, 9, 19));
            assertNothingMore(editor);
        }
    }

    @Test
    void shouldGiveNoLinkInAHandWrittenRepository() throws Exception {
        Path project = generated(tempDir, QUERIES);
        Path generated = project.resolve("generated").resolve(REPOSITORY);
        Path beside = generated.resolveSibling("OrdersRepository.java");
        Path elsewhere = Files.createDirectories(project.resolve("src/repositories")).resolve("UsersRepository.java");

        Files.copy(generated, beside);
        Files.copy(generated, elsewhere);

        try (Editor editor = Editor.start()) {
            assertEquals(List.of(), editor.links(uri(beside)));
            assertEquals(List.of(), editor.links(uri(elsewhere)));
        }
    }

    /** Writes a project and generates its repository. */
    private static Path generated(Path directory, String queries) throws IOException {
        Path project = project(directory, queries, configuration("generated"));

        generate(project.resolve("sqlcj.yaml"));

        return project;
    }

    private static Path project(Path directory, String queries, String configuration) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("sqlcj.yaml"), configuration);
        Files.writeString(directory.resolve("schema.sql"), SCHEMA);
        Files.writeString(directory.resolve("queries.sql"), queries);

        return directory;
    }

    private static void generate(Path configFile) {
        new SqlcjCompiler().compile(new YamlConfigLoader().load(configFile), configFile);
    }

    private static String configuration(String out) {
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

    private static void assertShown(Editor editor, String uri, Range selection) {
        ShowDocumentParams expected = new ShowDocumentParams(uri);

        expected.setTakeFocus(true);
        expected.setSelection(selection);

        assertEquals(expected, editor.shown.poll());
    }

    private static void assertNothingMore(Editor editor) {
        assertTrue(editor.shown.isEmpty(), editor.shown::toString);
        assertTrue(editor.messages.isEmpty(), editor.messages::toString);
    }

    private static Location location(Path repository, String declaration) throws IOException {
        return new Location(uri(repository), methodRange(repository, declaration));
    }

    /** The range of the name at the end of the one line that begins with a declaration. */
    private static Range methodRange(Path repository, String declaration) throws IOException {
        List<String> lines = Files.readAllLines(repository);
        int[] found = IntStream.range(0, lines.size())
            .filter(line -> lines.get(line).startsWith(declaration))
            .toArray();

        assertEquals(1, found.length, declaration);

        return range(found[0], declaration.lastIndexOf(' ') + 1, declaration.length() - 1);
    }

    private static Range range(int line, int start, int end) {
        return new Range(new Position(line, start), new Position(line, end));
    }

    private static String uri(Path path) {
        return path.toUri().toString();
    }
}
