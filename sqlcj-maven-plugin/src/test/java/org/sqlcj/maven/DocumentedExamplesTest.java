package org.sqlcj.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the code blocks of the documentation with the example projects that
 * the builds run, so that neither changes without the other. An HTML comment
 * above a block, {@code <!-- example: path -->}, names the block's example file
 * from the repository's root. Only blank lines may stand between the two. The
 * projects are the invoker's and the Gradle plugin's checks.
 */
class DocumentedExamplesTest {

    /** The last version on Maven Central. */
    private static final String PUBLISHED_VERSION = "0.2.0";

    private static final Path REPOSITORY = Path.of("..");

    private static final String INSTALLATION_PAGE = "docs/installation.md";

    private static final String QUICKSTART_PAGE = "docs/quickstart.md";

    private static final String QUICKSTART = "sqlcj-maven-plugin/src/it/quickstart/";

    private static final String GRADLE_CHECK = "sqlcj-gradle-plugin/src/it/gradle-check/";

    private static final String GROOVY_GRADLE_CHECK = "sqlcj-gradle-plugin/src/it/gradle-check-groovy/";

    /** What the Maven and the Gradle quickstart share. */
    private static final List<String> SHARED_FILES = List.of(
        "sql/schema.sql",
        "sql/queries.sql",
        "src/main/java/com/example/app/App.java"
    );

    private static final Pattern MARKER = Pattern.compile("<!-- example: (\\S+) -->");

    private static final Pattern TOKEN = Pattern.compile("@([a-z][a-z.-]*)@");

    @ParameterizedTest
    @ValueSource(
        strings = {
            "README.md",
            "docs/index.md",
            INSTALLATION_PAGE,
            QUICKSTART_PAGE,
            "docs/guides/reading-rows.md",
            "docs/guides/inserting-rows.md",
            "docs/guides/updating-and-deleting-rows.md",
            "docs/guides/joining-tables.md",
            "docs/guides/dynamic-queries.md",
            "docs/guides/writing-many-rows.md",
            "docs/guides/transactions.md",
            "docs/guides/spring-boot.md",
            "docs/guides/quarkus.md",
            "docs/guides/micronaut.md",
            "docs/guides/jakarta-ee.md",
            "docs/guides/type-overrides.md",
            "docs/guides/testing.md",
            "docs/guides/checking-in-ci.md",
            "docs/guides/application-architecture.md"
        }
    )
    void shouldShowWhatTheExampleFilesHold(String page) throws Exception {
        List<Block> blocks = blocks(page);

        assertFalse(blocks.isEmpty(), page + " has no code block");

        for (Block block : blocks) {
            if (block.example() == null) {
                assertFalse(block.needsExample(), page + " names no example file for:\n" + block.text());
            } else {
                assertTrue(
                    holds(example(block.example()), block.lines()),
                    page + " shows lines that " + block.example() + " does not hold:\n" + block.text()
                );
            }
        }

        // A marker without a block right after it would compare nothing.
        assertEquals(
            Files.readString(REPOSITORY.resolve(page)).split("<!-- example:", -1).length - 1,
            blocks.stream().filter(block -> block.example() != null).count(),
            "markers with a block right after them in " + page
        );
    }

    @Test
    void shouldShowTheQuickstartFilesCompletely() throws Exception {
        List<String> files = new ArrayList<>(SHARED_FILES);

        files.add("sqlcj.yaml");

        for (String file : files) {
            List<Block> shown = blocks(QUICKSTART_PAGE).stream()
                .filter(block -> (QUICKSTART + file).equals(block.example()))
                .toList();

            assertEquals(1, shown.size(), "blocks that show " + file);
            assertEquals(String.join("\n", example(QUICKSTART + file)), shown.get(0).text());
        }
    }

    @Test
    void shouldGiveBothBuildToolsTheSameFiles() throws Exception {
        for (String file : SHARED_FILES) {
            assertEquals(example(QUICKSTART + file), example(GRADLE_CHECK + file), file);
        }

        // The one difference the page states.
        assertEquals(
            example(QUICKSTART + "sqlcj.yaml").stream()
                .map(line -> line.replace("out: target/", "out: build/"))
                .toList(),
            example(GRADLE_CHECK + "sqlcj.yaml")
        );
    }

    /** Whether the lines appear consecutively, ignoring common indentation. */
    private static boolean holds(List<String> file, List<String> lines) {
        String text = text(lines);

        for (int start = 0; start + lines.size() <= file.size(); start++) {
            if (text(file.subList(start, start + lines.size())).equals(text)) {
                return true;
            }
        }

        return false;
    }

    /**
     * The lines of an example file, with the versions that its build fills in:
     * the tokens of an invoker project, and the version the Gradle checks take
     * from a property.
     */
    private static List<String> example(String path) throws Exception {
        Path file = REPOSITORY.resolve(path);

        assertTrue(Files.isRegularFile(file), path + " does not exist");

        List<String> lines = new ArrayList<>();

        for (String line : Files.readAllLines(file)) {
            for (MatchResult token : TOKEN.matcher(line).results().toList()) {
                line = line.replace(token.group(), documentedValue(token.group(1)));
            }

            if (path.equals(GRADLE_CHECK + "build.gradle.kts")) {
                String version = documentedValue("project.version");

                line = line.replace("$sqlcjVersion", version)
                    .replace("id(\"org.sqlcj\")", "id(\"org.sqlcj\") version \"" + version + "\"");
            } else if (path.equals(GROOVY_GRADLE_CHECK + "build.gradle")) {
                String version = documentedValue("project.version");

                // The page needs no double quotes, because it writes the version out.
                line = line.replace(
                    "\"org.sqlcj:sqlcj-runtime:$sqlcjVersion\"",
                    "'org.sqlcj:sqlcj-runtime:" + version + "'"
                ).replace("id 'org.sqlcj'", "id 'org.sqlcj' version '" + version + "'");
            }

            lines.add(line);
        }

        return lines;
    }

    /**
     * What the pages state for a token. Between two releases, the version is the
     * last published one, because nobody can install the reactor's.
     */
    private static String documentedValue(String name) throws Exception {
        String value = reactorValue(name);

        return name.equals("project.version") && value.endsWith("-SNAPSHOT") ? PUBLISHED_VERSION : value;
    }

    /** A property of the reactor's POM, or its version. */
    private static String reactorValue(String name) throws Exception {
        Document reactor = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(REPOSITORY.resolve("pom.xml").toFile());
        String path = name.equals("project.version") ? "/project/version" : "/project/properties/" + name;
        String value = XPathFactory.newInstance().newXPath().evaluate(path, reactor);

        assertFalse(value.isBlank(), "pom.xml states no " + name);

        return value;
    }

    private static List<Block> blocks(String page) throws IOException {
        List<Block> blocks = new ArrayList<>();
        String previous = "";
        String language = null;
        String example = null;
        List<String> lines = new ArrayList<>();

        for (String line : Files.readAllLines(REPOSITORY.resolve(page))) {
            boolean fence = line.strip().startsWith("```");

            if (language == null && fence) {
                Matcher marker = MARKER.matcher(previous.strip());

                language = line.strip().substring(3);
                example = marker.matches() ? marker.group(1) : null;
                lines = new ArrayList<>();
            } else if (fence) {
                assertNotNull(language);
                blocks.add(new Block(language, example, List.copyOf(lines)));
                language = null;
            } else {
                lines.add(line);
            }

            if (!line.isBlank()) {
                previous = line;
            }
        }

        return blocks;
    }

    private static String text(List<String> lines) {
        return String.join("\n", lines).stripIndent();
    }

    /** A fenced code block of a page. */
    private record Block(String language, String example, List<String> lines) {

        /**
         * A Gradle block that declares repositories is the one exception,
         * because the Gradle checks restrict theirs on purpose.
         */
        boolean needsExample() {
            return List.of("sql", "yaml", "java", "xml").contains(language)
                || List.of("kotlin", "groovy").contains(language) && !text().contains("repositories {");
        }

        String text() {
            return DocumentedExamplesTest.text(lines);
        }
    }
}
