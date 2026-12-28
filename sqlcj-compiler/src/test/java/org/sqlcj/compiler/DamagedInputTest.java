package org.sqlcj.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.YamlConfigLoader;
import org.sqlcj.diagnostic.Diagnostic;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Damages valid files in many ways and expects a clear message for each, never
 * a crash or an internal error. The seed is fixed, so a failure repeats.
 */
class DamagedInputTest {

    private static final long SEED = 20261228;

    private static final Pattern WORD = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*|[0-9]+|\\s+|.", Pattern.DOTALL);

    private static final List<String> ODD_TEXTS = List.of(
        "'", "\"", "/*", "*/", "--", "$$", "$x$", "E'", "U&\"", "(", ")", "[", "]", ";", ":", "::", "?", "$0",
        "$99999999999", "\\", "\0", "\uD800", "\uD83D\uDE00", "\u00A0", "\uFEFF", "\u2028", "\r", "\f",
        "99999999999999999999", "0x", "..", ",", "*", "NULL", "\"\"", ":a.b.c", " SELECT ", " FROM "
    );

    private static final String CONFIGURATION = """
        version: "1"
        sql:
          - name: Newsletter
            schema: schema.sql
            queries: queries.sql
            java:
              package: com.example.newsletter
        java:
          package: com.example.db
          out: out
          overrides:
            - type: uuid
              javaType: com.example.Id
              converter: com.example.IdConverter
        """;

    /** Many damaged queries share one file, because each is analyzed on its own. */
    private static final int QUERIES_PER_FILE = 50;

    @TempDir
    Path directory;

    private final Random random = new Random(SEED);

    @Test
    void shouldReportEachDamagedQueryAtItsHeader() throws Exception {
        String schema = resource("cookbook/migrations/V1__newsletter.sql");
        List<String> damaged = new ArrayList<>();

        for (String query : resource("cookbook/queries.sql").split("(?m)^(?=-- name:)")) {
            if (query.startsWith("-- name:")) {
                damaged.addAll(damaged(query.substring(query.indexOf('\n') + 1), 60));
            }
        }

        for (int from = 0; from < damaged.size(); from += QUERIES_PER_FILE) {
            List<String> queries = damaged.subList(from, Math.min(from + QUERIES_PER_FILE, damaged.size()));
            StringBuilder file = new StringBuilder();
            List<Integer> headers = new ArrayList<>();

            for (String query : queries) {
                headers.add((int) file.toString().lines().count() + 1);
                file.append("-- name: Query").append(headers.size()).append(" :many\n").append(query).append("\n\n");
            }

            Set<Integer> reported = new HashSet<>();

            for (Diagnostic diagnostic : analyze(schema, file.toString())) {
                assertClear(diagnostic, file.toString());
                assertTrue(headers.contains(diagnostic.line()), diagnostic + "\n" + file);
                assertTrue(reported.add(diagnostic.line()), diagnostic + "\n" + file);
            }
        }
    }

    @Test
    void shouldReportADamagedSchemaWithItsLine() throws Exception {
        for (String schema : damaged(resource("cookbook/migrations/V1__newsletter.sql"), 150)) {
            for (Diagnostic diagnostic : analyze(schema, "-- name: One :one\nSELECT 1 AS one;\n")) {
                assertClear(diagnostic, schema);
                assertEquals("schema.sql", diagnostic.file().getFileName().toString(), schema);
            }
        }
    }

    @Test
    void shouldReportADamagedConfigurationWithItsFile() throws Exception {
        writeProject("CREATE TABLE users (id uuid);\n", "-- name: One :one\nSELECT 1 AS one;\n");

        Path configFile = directory.resolve("sqlcj.yaml");

        for (String yaml : damaged(CONFIGURATION, 300)) {
            Files.write(configFile, yaml.getBytes(StandardCharsets.UTF_8));

            try {
                new SqlcjCompiler().check(new YamlConfigLoader().load(configFile), configFile);
            } catch (ConfigurationException e) {
                assertClear(e.getMessage(), yaml);
                assertTrue(e.getMessage().contains(configFile.toString()), e.getMessage());
            } catch (CompilationException e) {
                e.diagnostics().forEach(message -> assertClear(message, yaml));
            }
        }
    }

    /** One text cut at every word, with a word repeated, removed, or swapped, and with random changes. */
    private List<String> damaged(String text, int randomChanges) {
        List<String> words = WORD.matcher(text).results().map(MatchResult::group).toList();
        List<String> damaged = new ArrayList<>();

        for (int index = 0; index < words.size(); index++) {
            if (words.get(index).isBlank()) {
                continue;
            }

            damaged.add(String.join("", words.subList(0, index)));

            switch (index % 3) {
                case 0 -> damaged.add(repeated(words, index));
                case 1 -> damaged.add(without(words, index));
                default -> damaged.add(swapped(words, index, random.nextInt(words.size())));
            }
        }

        for (int change = 0; change < randomChanges; change++) {
            List<String> copy = new ArrayList<>(words);

            for (int count = random.nextInt(3); count >= 0; count--) {
                copy.add(random.nextInt(copy.size()), ODD_TEXTS.get(random.nextInt(ODD_TEXTS.size())));
                Collections.swap(copy, random.nextInt(copy.size()), random.nextInt(copy.size()));
            }

            damaged.add(String.join("", copy));
        }

        return damaged;
    }

    private static String repeated(List<String> words, int index) {
        List<String> copy = new ArrayList<>(words);

        copy.addAll(index, List.of(words.get(index), " "));

        return String.join("", copy);
    }

    private static String without(List<String> words, int index) {
        List<String> copy = new ArrayList<>(words);

        copy.remove(index);

        return String.join("", copy);
    }

    private static String swapped(List<String> words, int index, int other) {
        List<String> copy = new ArrayList<>(words);

        Collections.swap(copy, index, other);

        return String.join("", copy);
    }

    private List<Diagnostic> analyze(String schema, String queries) throws IOException {
        Path configFile = writeProject("", "");
        Map<Path, String> texts = Map.of(
            directory.resolve("schema.sql"),
            schema,
            directory.resolve("queries.sql"),
            queries
        );

        try {
            new SqlcjCompiler().analyze(new YamlConfigLoader().load(configFile), configFile, texts);

            return List.of();
        } catch (CompilationException e) {
            return e.details();
        }
    }

    private Path writeProject(String schema, String queries) throws IOException {
        Files.writeString(directory.resolve("schema.sql"), schema);
        Files.writeString(directory.resolve("queries.sql"), queries);

        return Files.writeString(
            directory.resolve("sqlcj.yaml"),
            CONFIGURATION.substring(0, CONFIGURATION.indexOf("  overrides:"))
        );
    }

    private static void assertClear(Diagnostic diagnostic, String text) {
        assertClear(diagnostic.message(), text);
        assertTrue(diagnostic.line() > 0, diagnostic + "\n" + text);
        assertTrue(diagnostic.line() <= text.lines().count() + 1, diagnostic + "\n" + text);
    }

    private static void assertClear(String message, String text) {
        assertFalse(message.isBlank(), text);
        assertFalse(message.contains("please report"), message + "\n" + text);
        assertFalse(message.contains("Exception"), message + "\n" + text);
        assertEquals(1, message.lines().count(), message + "\n" + text);
    }

    private static String resource(String name) throws IOException, URISyntaxException {
        return Files.readString(Path.of(DamagedInputTest.class.getResource("/" + name).toURI()));
    }
}
