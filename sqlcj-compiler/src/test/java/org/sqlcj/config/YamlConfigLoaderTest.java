package org.sqlcj.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class YamlConfigLoaderTest {

    private final ConfigLoader configLoader = new YamlConfigLoader();

    @TempDir
    Path tempDir;

    @Test
    void shouldMapVersionOneFields() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        Config config = configLoader.load(configFile);

        assertEquals("1", config.version());
        assertEquals(1, config.sql().size());
        assertEquals("Users", config.sql().get(0).name());
        assertEquals(
            List.of(tempDir.resolve("schema.sql").toString()),
            config.sql().get(0).schema()
        );
        assertEquals(
            tempDir.resolve("queries.sql").toString(),
            config.sql().get(0).queries()
        );
        assertEquals(
            "dev.example.generated",
            config.java().packageName()
        );
        assertEquals(
            tempDir.resolve("generated").toString(),
            config.java().out()
        );
    }

    @Test
    void shouldResolveEveryListedSchemaPath() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema:
                  - sql/baseline.sql
                  - sql/migrations
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        Config config = configLoader.load(configFile);

        assertEquals(
            List.of(
                tempDir.resolve("sql/baseline.sql").toString(),
                tempDir.resolve("sql/migrations").toString()
            ),
            config.sql().get(0).schema()
        );
    }

    @Test
    void shouldRejectBlankSchemaValue() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: "  "
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[0].schema' must not be blank");
    }

    @Test
    void shouldRejectEmptySchemaList() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: []
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[0].schema' must contain at least one path");
    }

    @Test
    void shouldRejectBlankListedSchemaPath() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema:
                  - schema.sql
                  - "  "
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[0].schema[1]' must not be blank");
    }

    @Test
    void shouldRejectWrongTypedListedSchemaPath() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema:
                  - schema.sql
                  - 42
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(
            configFile,
            "invalid 'sql[0].schema[1]' value '42' of type number, "
                + "expected a string at line 6"
        );
    }

    @Test
    void shouldPreserveSqlEntryOrder() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: users.sql
                queries: user-queries.sql
              - name: Orders
                schema: orders.sql
                queries: order-queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        Config config = configLoader.load(configFile);

        assertEquals(
            List.of(
                tempDir.resolve("users.sql").toString(),
                tempDir.resolve("orders.sql").toString()
            ),
            config.sql().stream().flatMap(entry -> entry.schema().stream()).toList()
        );

        assertEquals(
            List.of(
                tempDir.resolve("user-queries.sql").toString(),
                tempDir.resolve("order-queries.sql").toString()
            ),
            config.sql().stream().map(SqlConfig::queries).toList()
        );
    }

    @Test
    void shouldResolveRelativePathsAgainstConfigurationDirectory() throws IOException {
        Path configDirectory = Files.createDirectories(
            tempDir.resolve("project").resolve("config")
        );

        Path configFile = configDirectory.resolve("sqlcj.yaml");

        Files.writeString(configFile, """
            version: "1"
            sql:
              - name: Users
                schema: ../sql/schema.sql
                queries: ./queries.sql
            java:
              package: dev.example.generated
              out: ../target/generated
            """);

        Config config = configLoader.load(
            Path.of(configFile.toString())
        );

        assertEquals(
            List.of(tempDir.resolve("project/sql/schema.sql").toString()),
            config.sql().get(0).schema()
        );

        assertEquals(
            configDirectory.resolve("queries.sql").toString(),
            config.sql().get(0).queries()
        );

        assertEquals(
            tempDir.resolve("project/target/generated").toString(),
            config.java().out()
        );
    }

    @Test
    void shouldKeepAbsolutePathsAbsolute() throws IOException {
        Path schemaFile = tempDir.resolve("absolute").resolve("schema.sql");
        Path queriesFile = tempDir.resolve("absolute").resolve("queries.sql");
        Path outputDirectory = tempDir.resolve("absolute").resolve("out");

        Path configFile = write(
            """
                version: "1"
                sql:
                  - name: Users
                    schema: %s
                    queries: %s
                java:
                  package: dev.example.generated
                  out: %s
                """
                .formatted(schemaFile, queriesFile, outputDirectory)
        );

        Config config = configLoader.load(configFile);

        assertEquals(
            List.of(schemaFile.toString()),
            config.sql().get(0).schema()
        );

        assertEquals(
            queriesFile.toString(),
            config.sql().get(0).queries()
        );

        assertEquals(
            outputDirectory.toString(),
            config.java().out()
        );
    }

    @Test
    void shouldRejectMissingConfigurationFile() {
        Path configFile = tempDir.resolve("sqlcj.yaml");

        ConfigurationException exception = assertThrows(
            ConfigurationException.class,
            () -> configLoader.load(configFile)
        );

        assertEquals(
            "Cannot read configuration file: %s: No such file or directory"
                .formatted(configFile),
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectConfigurationFileThatIsADirectory() throws IOException {
        Path configFile = Files.createDirectory(tempDir.resolve("sqlcj.yaml"));

        ConfigurationException exception = assertThrows(
            ConfigurationException.class,
            () -> configLoader.load(configFile)
        );

        assertEquals(
            "Cannot read configuration file: %s: Is a directory"
                .formatted(configFile),
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectMalformedYaml() throws IOException {
        Path configFile = write("""
            version: "1"
              sql: [
            """);

        ConfigurationException exception = assertThrows(
            ConfigurationException.class,
            () -> configLoader.load(configFile)
        );

        assertEquals(
            "Malformed configuration file: %s: expected <block end>, but found "
                .formatted(configFile)
                + "'<block mapping start>' at line 2, column 3",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectUnknownField() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
              indent: 2
            """);

        assertInvalid(configFile, "unknown field 'java.indent' at line 9");
    }

    @Test
    void shouldRejectWrongTypedField() throws IOException {
        Path configFile = write("""
            version: "1"
            sql: schema.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(
            configFile,
            "invalid 'sql' value of type string, expected a list at line 2"
        );
    }

    @Test
    void shouldRejectWrongTypedNestedField() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: 42
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(
            configFile,
            "invalid 'sql[0].schema' value '42' of type number, "
                + "expected a string at line 4"
        );
    }

    @Test
    void shouldRejectWrongTypedJavaOut() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out:
                - generated
            """);

        assertInvalid(
            configFile,
            "invalid 'java.out' value of type list, expected a string at line 9"
        );
    }

    @Test
    void shouldRejectNumericVersion() throws IOException {
        Path configFile = write("""
            version: 1
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(
            configFile,
            "invalid 'version' value '1' of type number, "
                + "expected a string at line 1"
        );
    }

    @Test
    void shouldRejectMissingVersion() throws IOException {
        Path configFile = write("""
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'version' is required");
    }

    @Test
    void shouldRejectUnsupportedVersion() throws IOException {
        Path configFile = write("""
            version: "2"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(
            configFile,
            "unsupported 'version' value '2', expected '1'"
        );
    }

    @Test
    void shouldRejectMissingSqlSection() throws IOException {
        Path configFile = write("""
            version: "1"
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql' is required");
    }

    @Test
    void shouldRejectEmptySqlList() throws IOException {
        Path configFile = write("""
            version: "1"
            sql: []
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql' must contain at least one entry");
    }

    @Test
    void shouldRejectNullSqlEntry() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
              -
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[1]' must not be null");
    }

    @Test
    void shouldRejectBlankQueriesValue() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: "  "
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[0].queries' must not be blank");
    }

    /**
     * An entry that names the schema it models carries that name, and an entry
     * that names none carries no name, which models {@code public}.
     */
    @Test
    void shouldMapTheNamespaceOfEachEntry() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Billing
                schema: billing/schema.sql
                queries: billing/queries.sql
                namespace: billing
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        Config config = configLoader.load(configFile);

        assertEquals("billing", config.sql().get(0).namespace());
        assertNull(config.sql().get(1).namespace());
    }

    @Test
    void shouldRejectBlankNamespaceValue() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
                namespace: "  "
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[0].namespace' must not be blank");
    }

    @Test
    void shouldRejectMissingSqlEntryName() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[0].name' is required");
    }

    @Test
    void shouldRejectBlankSqlEntryName() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: "  "
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        assertInvalid(configFile, "'sql[0].name' must not be blank");
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "Author Repository",
            "1Author",
            "Author.Repository",
            "class",
            "true",
            "null",
            "_",
            "var",
            "record"
        }
    )
    void shouldRejectSqlEntryNameThatIsNotAJavaIdentifier(String name) throws IOException {
        Path configFile = write(
            """
                version: "1"
                sql:
                  - name: "%s"
                    schema: schema.sql
                    queries: queries.sql
                java:
                  package: dev.example.generated
                  out: generated
                """
                .formatted(name)
        );

        assertInvalid(
            configFile,
            "'sql[0].name' value '%s' is not a valid Java identifier for a generated repository name"
                .formatted(name)
        );
    }

    @Test
    void shouldPreserveSqlEntryNameWhileResolvingPaths() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Author
                schema: sql/schema.sql
                queries: sql/queries.sql
            java:
              package: dev.example.generated
              out: generated
            """);

        Config config = configLoader.load(configFile);

        assertEquals("Author", config.sql().get(0).name());

        assertEquals(
            List.of(tempDir.resolve("sql/schema.sql").toString()),
            config.sql().get(0).schema()
        );
    }

    @Test
    void shouldRejectMissingJavaSection() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            """);

        assertInvalid(configFile, "'java' is required");
    }

    @Test
    void shouldRejectMissingJavaOut() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.example.generated
            """);

        assertInvalid(configFile, "'java.out' is required");
    }

    @Test
    void shouldRejectInvalidJavaPackage() throws IOException {
        Path configFile = write("""
            version: "1"
            sql:
              - name: Users
                schema: schema.sql
                queries: queries.sql
            java:
              package: dev.class.generated
              out: generated
            """);

        assertInvalid(
            configFile,
            "'java.package' value 'dev.class.generated' "
                + "is not a valid Java package name"
        );
    }

    /**
     * An entry generates into the package it states, and into
     * {@code java.package} when it states none, an empty {@code java} block
     * included.
     */
    @Test
    void shouldResolveThePackageOfEachEntry() throws IOException {
        Config config = configLoader.load(
            writePackages("com.x", "package: com.x.orders", null, "")
        );

        assertEquals(
            List.of("com.x.orders", "com.x", "com.x"),
            config.sql().stream().map(config::packageName).toList()
        );
        assertNull(config.sql().get(1).java());
        assertNull(config.sql().get(2).java());
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "{}|'sql[1].java.package' is required",
            "com.x.y|invalid 'sql[1].java' value of type string, expected a mapping at line 9",
            "{ package: }|'sql[1].java.package' is required",
            "{ package: \" \" }|'sql[1].java.package' must not be blank",
            "{ package: com.class.x }|'sql[1].java.package' value 'com.class.x' is not a valid Java package name",
            "{ package: com.y, out: gen }|unknown field 'sql[1].java.out' at line 9"
        },
        quoteCharacter = '`'
    )
    void shouldRejectAnInvalidJavaBlockOfAnEntry(String java, String detail) throws IOException {
        assertInvalid(writePackages("com.x", null, java), detail);
    }

    @ParameterizedTest
    @CsvSource(
        {
            "indent, indent, 2",
            "sql, sql[0].indent, 6"
        }
    )
    void shouldNameAnUnknownFieldByItsFullPathAndLine(String block, String path, int line) throws IOException {
        Path configFile = write(
            """
                version: "1"
                %ssql:
                  - name: Users
                    schema: schema.sql
                    queries: queries.sql
                %sjava:
                  package: dev.example.generated
                  out: generated
                """.formatted(
                block.equals("indent") ? "indent: 2\n" : "",
                block.equals("sql") ? "    indent: 2\n" : ""
            )
        );

        assertInvalid(configFile, "unknown field '%s' at line %d".formatted(path, line));
    }

    /** The configuration's own package is required though no entry uses it. */
    @Test
    void shouldRequireTheJavaPackageEveryEntryReplaces() throws IOException {
        assertInvalid(
            writePackages("", "package: com.x", "package: com.y"),
            "'java.package' is required"
        );
    }

    /**
     * Two packages are compared ignoring case, whichever of the two entries
     * comes first and whether each states its package or takes the default.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        nullValues = "none",
        quoteCharacter = '`',
        value = {
            "none|com.X|'sql[1].java.package' value 'com.X' and 'java.package' value 'com.x' differ only by case",
            "com.a|com.A|'sql[1].java.package' value 'com.A' and 'sql[0].java.package' value 'com.a' differ only by case",
            "none|com.x.repositories|'sql[1].java.package' value 'com.x.repositories' must not equal or lie inside the generated subpackage 'repositories' of 'java.package' value 'com.x'",
            "none|com.X.Rows.a|'sql[1].java.package' value 'com.X.Rows.a' must not equal or lie inside the generated subpackage 'rows' of 'java.package' value 'com.x'",
            "com.x.enums.a|none|'sql[0].java.package' value 'com.x.enums.a' must not equal or lie inside the generated subpackage 'enums' of 'java.package' value 'com.x'",
            "com.a.enums|com.a|'sql[0].java.package' value 'com.a.enums' must not equal or lie inside the generated subpackage 'enums' of 'sql[1].java.package' value 'com.a'"
        }
    )
    void shouldRejectOverlappingPackages(String first, String second, String detail)
        throws IOException {
        assertInvalid(writePackages("com.x", stated(first), stated(second)), detail);
    }

    @ParameterizedTest
    @CsvSource(
        nullValues = "none",
        value = {
            "none, com.x",
            "none, com.x.orders",
            "none, com.x.rowsets",
            "com.y, com.y"
        }
    )
    void shouldAcceptPackagesThatDoNotOverlap(String first, String second) throws IOException {
        Path configFile = writePackages("com.x", stated(first), stated(second));

        assertEquals(2, configLoader.load(configFile).sql().size());
    }

    /** A {@code java.package} no entry generates into overlaps nothing. */
    @Test
    void shouldNotCompareTheJavaPackageEveryEntryReplaces() throws IOException {
        Path configFile = writePackages("com.x.rows", "package: com.x", "package: com.X.orders");

        assertEquals(2, configLoader.load(configFile).sql().size());
    }

    private String stated(String packageName) {
        return packageName == null ? null : "package: " + packageName;
    }

    /**
     * One entry per given {@code java} block, {@code null} for an entry without
     * one, beside the configuration's own package.
     */
    private Path writePackages(String packageName, String... javaBlocks) throws IOException {
        StringBuilder content = new StringBuilder("version: \"1\"\nsql:\n");

        for (String java : javaBlocks) {
            content.append("  - name: Users\n")
                .append("    schema: schema.sql\n")
                .append("    queries: queries.sql\n");

            if (java != null) {
                content.append("    java: ")
                    .append(java.startsWith("package") ? "{ " + java + " }" : java)
                    .append('\n');
            }
        }

        content.append("java:\n  package: ").append(packageName).append("\n  out: generated\n");

        return write(content.toString());
    }

    private void assertInvalid(Path configFile, String detail) {
        ConfigurationException exception = assertThrows(
            ConfigurationException.class,
            () -> configLoader.load(configFile)
        );

        assertEquals(
            "Invalid configuration in %s: %s".formatted(configFile, detail),
            exception.getMessage()
        );
    }

    private Path write(String content) throws IOException {
        Path configFile = tempDir.resolve("sqlcj.yaml");

        Files.writeString(configFile, content);

        return configFile;
    }

    @Test
    void shouldMapTheOverridesOfTheConfigurationAndOfAnEntry() throws IOException {
        Config config = configLoader.load(
            writeOverrides(
                "[{ type: uuid, javaType: com.x.Id, converter: com.x.IdConverter }]",
                "[{ type: jsonb, javaType: com.x.Json.Node, converter: com.x.NodeConverter }]"
            )
        );

        assertEquals(
            List.of(new OverrideConfig("jsonb", "com.x.Json.Node", "com.x.NodeConverter")),
            config.java().overrides()
        );
        assertEquals(
            List.of(new OverrideConfig("uuid", "com.x.Id", "com.x.IdConverter")),
            config.sql().get(0).java().overrides()
        );
    }

    /** A column is one value or a list of them, as an entry's schema is. */
    @Test
    void shouldMapTheColumnsOfAnOverride() throws IOException {
        Config config = configLoader.load(
            writeOverrides(
                "[{ column: customers.id, javaType: com.x.Id, converter: com.x.IdConverter }]",
                "[{ column: [customers.id, orders.customer_id], javaType: com.x.Id, converter: com.x.IdConverter }]"
            )
        );

        assertEquals(
            List.of(
                new OverrideConfig(
                    null,
                    List.of("customers.id", "orders.customer_id"),
                    "com.x.Id",
                    "com.x.IdConverter"
                )
            ),
            config.java().overrides()
        );
        assertEquals(
            List.of(new OverrideConfig(null, List.of("customers.id"), "com.x.Id", "com.x.IdConverter")),
            config.sql().get(0).java().overrides()
        );
    }

    @Test
    void shouldReadAConfigurationWithoutOverridesAsOverridingNothing() throws IOException {
        Config config = configLoader.load(writeOverrides("", ""));

        assertEquals(List.of(), config.java().overrides());
        assertEquals(List.of(), config.sql().get(0).java().overrides());
        assertEquals(
            List.of(),
            configLoader.load(writePackages("com.x", "package: com.y")).java().overrides()
        );
    }

    /** Every rejection holds for an entry's list as for the configuration's. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "[null]|'%s[0]' must not be null",
            "[{ javaType: a.B, converter: a.C }]|'%s[0]' must state either 'type' or 'column'",
            "[{ type: \" \", javaType: a.B, converter: a.C }]|'%s[0].type' must not be blank",
            "[{ type: uuid, converter: a.C }]|'%s[0].javaType' is required",
            "[{ type: uuid, javaType: \"\", converter: a.C }]|'%s[0].javaType' must not be blank",
            "[{ type: uuid, javaType: a.B }]|'%s[0].converter' is required",
            "[{ type: uuid, javaType: a.B, converter: \" \" }]|'%s[0].converter' must not be blank",
            "[{ type: uuid, javaType: B, converter: a.C }]|'%s[0].javaType' value 'B' is not a qualified Java class name",
            "[{ type: uuid, javaType: 'a.B<C>', converter: a.C }]|'%s[0].javaType' value 'a.B<C>' is not a qualified Java class name",
            "[{ type: uuid, javaType: 'a.B[]', converter: a.C }]|'%s[0].javaType' value 'a.B[]' is not a qualified Java class name",
            "[{ type: uuid, javaType: a.B, converter: a.class.C }]|'%s[0].converter' value 'a.class.C' is not a qualified Java class name",
            "[{ type: uuid, column: a.b, javaType: a.B, converter: a.C }]|'%s[0]' must state either 'type' or 'column', not both",
            "[{ column: null, javaType: a.B, converter: a.C }]|'%s[0]' must state either 'type' or 'column'",
            "[{ column: [], javaType: a.B, converter: a.C }]|'%s[0].column' must contain at least one column",
            "[{ column: \" \", javaType: a.B, converter: a.C }]|'%s[0].column' must not be blank",
            "[{ column: [null], javaType: a.B, converter: a.C }]|'%s[0].column' is required",
            "[{ column: [a.b, null], javaType: a.B, converter: a.C }]|'%s[0].column[1]' is required",
            "[{ column: [\"\", a.b], javaType: a.B, converter: a.C }]|'%s[0].column[0]' must not be blank",
            "[{ column: a.b, converter: a.C }]|'%s[0].javaType' is required"
        }
    )
    void shouldRejectAnInvalidOverride(String overrides, String detail) throws IOException {
        assertInvalid(writeOverrides("", overrides), detail.formatted("java.overrides"));
        assertInvalid(writeOverrides(overrides, ""), detail.formatted("sql[0].java.overrides"));
    }

    @Test
    void shouldNameTheLineOfAnUnknownFieldOfAnOverride() throws IOException {
        String overrides = "[{ type: uuid, javaType: a.B, converter: a.C, columns: a.b }]";

        assertInvalid(writeOverrides("", overrides), "unknown field 'java.overrides[0].columns' at line 12");
        assertInvalid(writeOverrides(overrides, ""), "unknown field 'sql[0].java.overrides[0].columns' at line 8");
    }

    /** An entry that overrides a type states its package all the same. */
    @Test
    void shouldRequireThePackageOfAnEntryThatOverridesAType() throws IOException {
        assertInvalid(
            writePackages("com.x", "{ overrides: [] }"),
            "'sql[0].java.package' is required"
        );
    }

    /** One entry and the configuration, each with its {@code overrides} value. */
    private Path writeOverrides(String entry, String shared) throws IOException {
        return write(
            """
                version: "1"
                sql:
                  - name: Users
                    schema: schema.sql
                    queries: queries.sql
                    java:
                      package: com.x.users
                      overrides: %s
                java:
                  package: com.x
                  out: generated
                  overrides: %s
                """.formatted(entry, shared)
        );
    }
}
