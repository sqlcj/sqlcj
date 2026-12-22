package org.sqlcj.generator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlcj.analysis.QueryColumn;
import org.sqlcj.analysis.QueryGroupModel;
import org.sqlcj.analysis.QueryModel;
import org.sqlcj.analysis.QueryParameter;
import org.sqlcj.parser.QueryType;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.RowMapper;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.type.TypeOverride;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaCodeGeneratorNamingTest {

    private static final String SQL = """
        SELECT id
        FROM users
        """;

    private static final String GROUP = "Users";

    private final CodeGenerator codeGenerator = new JavaCodeGenerator();

    @TempDir
    Path tempDir;

    @Test
    void shouldGenerateKeywordSafeMethodForKeywordQueryName() throws IOException {
        GeneratedFile file = generate(
            query(
                "Class",
                List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
                List.of()
            )
        );

        String source = file.content();

        assertEquals(Path.of("generated", "repositories", "UsersRepository.java"), file.path());
        assertTrue(source.contains("public final class UsersRepository {"));
        assertTrue(source.contains("public UsersRepository(QueryExecutor executor)"));
        assertTrue(source.contains("public record ClassResult("));
        assertTrue(source.contains("public List<ClassResult> class_()"));

        assertCompiles(file);
    }

    @Test
    void shouldNormalizeUnsafeQueryName() throws IOException {
        GeneratedFile file = generate(
            query(
                "Get*/User",
                List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
                List.of()
            )
        );

        String source = file.content();

        assertEquals(Path.of("generated", "repositories", "UsersRepository.java"), file.path());
        assertTrue(source.contains("public final class UsersRepository {"));
        assertTrue(source.contains("public record GetUserResult("));
        assertTrue(source.contains("public List<GetUserResult> getUser()"));

        assertCompiles(file);
    }

    @Test
    void shouldGenerateResultTypeForQueryNamedLikeAnImportedType() throws IOException {
        GeneratedFile file = generate(
            query(
                "List",
                List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
                List.of()
            )
        );

        String source = file.content();

        assertEquals(Path.of("generated", "repositories", "UsersRepository.java"), file.path());
        assertTrue(source.contains("import java.util.List;"));
        assertTrue(source.contains("public final class UsersRepository {"));
        assertTrue(source.contains("public record ListResult("));
        assertTrue(source.contains("private static final RowMapper<ListResult> listRowMapper ="));
        assertTrue(source.contains("public List<ListResult> list()"));

        assertCompiles(file);
    }

    @Test
    void shouldGenerateResultTypeForQueryNamedLikeAnImportedUuidType() throws IOException {
        GeneratedFile file = generate(
            query(
                "UUID",
                List.of(new QueryColumn("external_id", ColumnType.UUID, true)),
                List.of()
            )
        );

        String source = file.content();

        assertEquals(Path.of("generated", "repositories", "UsersRepository.java"), file.path());
        assertTrue(source.contains("import java.util.UUID;"));
        assertTrue(source.contains("public final class UsersRepository {"));
        assertTrue(source.contains("public record UuidResult("));
        assertTrue(source.contains("UUID externalId"));
        assertTrue(source.contains("resultSet.getObject(1, UUID.class)"));

        assertCompiles(file);
    }

    @Test
    void shouldReadRenamedResultComponentsByProjectionPosition() throws IOException {
        GeneratedFile file = generate(
            query(
                "ListUsers",
                List.of(
                    new QueryColumn("class", ColumnType.BIGINT, false),
                    new QueryColumn("hashCode", ColumnType.VARCHAR, true),
                    new QueryColumn("user id", ColumnType.VARCHAR, true),
                    new QueryColumn("user-id", ColumnType.VARCHAR, true)
                ),
                List.of()
            )
        );

        String source = file.content();

        assertTrue(source.contains("Long class_"));
        assertTrue(source.contains("String hashCode1"));
        assertTrue(source.contains("String userId1"));
        assertTrue(source.contains("String userId2"));

        assertTrue(
            source.contains("NotNullColumn.getObject(resultSet, 1, Long.class)")
        );
        assertTrue(source.contains("resultSet.getObject(2, String.class)"));
        assertTrue(source.contains("resultSet.getObject(3, String.class)"));
        assertTrue(source.contains("resultSet.getObject(4, String.class)"));

        assertCompiles(file);
    }

    @Test
    void shouldReadQuotedSqlColumnByProjectionPosition() throws IOException {
        GeneratedFile file = generate(
            query(
                "ListUsers",
                List.of(new QueryColumn("user\"id", ColumnType.VARCHAR, true)),
                List.of()
            )
        );

        String source = file.content();

        assertTrue(source.contains("String userId"));
        assertTrue(source.contains("resultSet.getObject(1, String.class)"));

        assertCompiles(file);
    }

    @Test
    void shouldUseResolvedParameterNamesInSignatureAndArguments() throws IOException {
        GeneratedFile file = generate(
            query(
                "FindUsers",
                List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
                List.of(
                    new QueryParameter(1, "executor", ColumnType.BIGINT),
                    new QueryParameter(2, "user id", ColumnType.VARCHAR),
                    new QueryParameter(3, "user-id", ColumnType.VARCHAR)
                )
            )
        );

        String source = file.content();

        assertTrue(
            source.contains(
                "    public List<FindUsersResult> findUsers("
                    + "Long executor1, String userId1, String userId2"
                    + ") {"
            )
        );

        assertTrue(source.contains("Arrays.<Object>asList(executor1, userId1, userId2)"));

        assertCompiles(file);
    }

    @Test
    void shouldExecuteExactSqlForQuotedIdentifierWithBackslash() throws Exception {
        String sql = """
            SELECT "a\\q"
            FROM users
            WHERE "a\\q" = ?""";

        QueryModel query = new QueryModel(
            "ListUsers",
            QueryType.MANY,
            "users",
            sql,
            List.of(1),
            List.of(new QueryColumn("a\\q", ColumnType.VARCHAR, true)),
            List.of(new QueryParameter(1, "a\\q", ColumnType.VARCHAR)),
            null
        );

        GeneratedFile file = generate(query);

        assertTrue(file.content().contains("SELECT \"a\\\\q\""));
        assertTrue(file.content().contains("String aq"));

        assertCompiles(file);

        assertEquals("/* sqlcj UsersRepository.listUsers */\n" + sql, executedSql(file, "listUsers", "value"));
    }

    @Test
    void shouldExecuteExactSqlForTextBlockDelimiterAndTrailingWhitespace() throws Exception {
        String sql = "SELECT '\"\"\"' \nFROM users";

        QueryModel query = new QueryModel(
            "ListUsers",
            QueryType.MANY,
            "users",
            sql,
            List.of(),
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            List.of(),
            null
        );

        GeneratedFile file = generate(query);

        assertCompiles(file);

        assertEquals("/* sqlcj UsersRepository.listUsers */\n" + sql, executedSql(file, "listUsers"));
    }

    /**
     * The SQL a generated method passes to the executor is its comment line
     * and the analyzed SQL character for character, although every line of its
     * text block is written at the column of its opening delimiter: a line
     * keeps its own relative indentation, a blank line stays blank, a
     * tab-indented line keeps its tab, and a line's trailing whitespace
     * survives.
     */
    @Test
    void shouldExecuteExactSqlForIndentedBlankAndTabbedLines() throws Exception {
        String sql = "SELECT id,\n       name \n\n\tFROM users";

        QueryModel query = new QueryModel(
            "ListUsers",
            QueryType.MANY,
            "users",
            sql,
            List.of(),
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            List.of(),
            null
        );

        GeneratedFile file = generate(query);

        assertTrue(file.content().contains("                SELECT id,"));
        assertTrue(file.content().contains("                       name\\s"));
        assertTrue(file.content().contains("                \tFROM users"));

        assertCompiles(file);

        assertEquals("/* sqlcj UsersRepository.listUsers */\n" + sql, executedSql(file, "listUsers"));
    }

    /**
     * A batch method passes the same exact SQL, read from the text block of an
     * {@code executeBatch} call, which an empty batch reaches without binding a
     * row of its own.
     */
    @Test
    void shouldExecuteExactSqlForABatch() throws Exception {
        String sql = "INSERT INTO users (name)\n\n\tVALUES (?) ";

        QueryModel query = new QueryModel(
            "CreateUsers",
            QueryType.BATCH_EXEC,
            "users",
            sql,
            List.of(1),
            List.of(),
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            null
        );

        GeneratedFile file = generate(query);

        assertTrue(file.content().contains("                INSERT INTO users (name)"));
        assertTrue(file.content().contains("                \tVALUES (?)\\s"));

        assertCompiles(file);

        assertEquals("/* sqlcj UsersRepository.createUsers */\n" + sql, executedSql(file, "createUsers", List.of()));
    }

    /**
     * A query name containing a quote and a backslash is passed to the runtime
     * as its exact SQL spelling, so the generated identity literal escapes both
     * characters.
     */
    @Test
    void shouldPassExactRepositoryAndQueryNameToTheExecutor() throws Exception {
        GeneratedFile file = generate(
            query(
                "List\"Users\\",
                List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
                List.of()
            )
        );

        assertTrue(file.content().contains("\"UsersRepository\""));
        assertTrue(file.content().contains("\"List\\\"Users\\\\\""));

        assertCompiles(file);

        RecordingQueryExecutor executor = execute(file, "listUsers");

        assertEquals("UsersRepository", executor.repository);
        assertEquals("List\"Users\\", executor.query);
    }

    /**
     * A repository holds one instance per converter it uses, before the row
     * mapper that reads through it, and none it does not use. Two converters of
     * one simple name have a constant each, and the second is written in full.
     * An overridden nullable parameter can still bind {@code null}.
     */
    @Test
    void shouldHoldOneInstancePerConverterBeforeTheRowMappers() {
        TypeOverride id = new TypeOverride("com.a.Id", "com.a.Ids.JsonConverter");
        TypeOverride text = new TypeOverride("com.b.Id", "com.b.JsonConverter");

        String source = generate(
            query(
                "ListUsers",
                List.of(
                    new QueryColumn("id", ColumnType.UUID, false, null, false, id),
                    new QueryColumn("parents", ColumnType.UUID, true, null, true, id)
                ),
                List.of(
                    new QueryParameter(1, "id", ColumnType.UUID, null, false, false, true, null, id),
                    new QueryParameter(2, "name", ColumnType.TEXT, null, false, false, false, null, text)
                )
            )
        ).content();

        String converters = """
                private static final JsonConverter JSON_CONVERTER = new JsonConverter();
                private static final com.b.JsonConverter JSON_CONVERTER_2 = new com.b.JsonConverter();
            """;

        assertTrue(source.contains(converters), source);
        assertTrue(source.indexOf(converters) < source.indexOf("RowMapper<ListUsersResult>"), source);
        assertTrue(source.contains("import com.a.Ids.JsonConverter;\n"), source);
        assertTrue(source.contains("listUsers(@Nullable Id id, com.b.Id name)"), source);
        assertTrue(source.contains("Arrays.<@Nullable Object>asList("), source);
        assertTrue(source.contains("ConvertedValue.writeNullable(id, JSON_CONVERTER),"), source);
        assertTrue(source.contains("ConvertedValue.write(name, JSON_CONVERTER_2)"), source);
        assertTrue(
            source.contains(
                "ConvertedValue.readNullableList(SqlArray.getList(resultSet, 2, UUID.class), JSON_CONVERTER)"
            ),
            source
        );
    }

    /**
     * Compiles the generated class, runs its query method against a recording
     * executor, and returns the SQL the generated code passed to the runtime.
     */
    private String executedSql(GeneratedFile file, String methodName, Object... arguments) throws Exception {
        return execute(file, methodName, arguments).sql;
    }

    /**
     * Compiles the generated class, runs its query method against a recording
     * executor, and returns that executor.
     */
    private RecordingQueryExecutor execute(
        GeneratedFile file,
        String methodName,
        Object... arguments
    ) throws Exception {
        Path classesDirectory = tempDir.resolve("classes");

        try (
            URLClassLoader classLoader = new URLClassLoader(
                new URL[] { classesDirectory.toUri().toURL() },
                getClass().getClassLoader()
            )
        ) {
            Class<?> generatedClass = classLoader.loadClass(
                "generated.repositories." + file.path().getFileName().toString().replace(".java", "")
            );

            RecordingQueryExecutor executor = new RecordingQueryExecutor();

            Object instance = generatedClass
                .getConstructor(QueryExecutor.class)
                .newInstance(executor);

            Method method = Stream.of(generatedClass.getMethods())
                .filter(candidate -> candidate.getName().equals(methodName))
                .findFirst()
                .orElseThrow();

            method.invoke(instance, arguments);

            return executor;
        }
    }

    private static final class RecordingQueryExecutor implements QueryExecutor {

        private String repository;

        private String query;

        private String sql;

        @Override
        public <T> T queryOne(
            String repository,
            String query,
            String sql,
            List<?> parameters,
            RowMapper<T> mapper
        ) {
            record(repository, query, sql);

            return null;
        }

        @Override
        public <T> Optional<T> queryOptional(
            String repository,
            String query,
            String sql,
            List<?> parameters,
            RowMapper<T> mapper
        ) {
            record(repository, query, sql);

            return Optional.empty();
        }

        @Override
        public <T> List<T> queryMany(
            String repository,
            String query,
            String sql,
            List<?> parameters,
            RowMapper<T> mapper
        ) {
            record(repository, query, sql);

            return List.of();
        }

        @Override
        public int execute(String repository, String query, String sql, List<?> parameters) {
            record(repository, query, sql);

            return 0;
        }

        @Override
        public int[] executeBatch(
            String repository,
            String query,
            String sql,
            List<? extends List<?>> batch
        ) {
            record(repository, query, sql);

            return new int[0];
        }

        private void record(String repository, String query, String sql) {
            this.repository = repository;
            this.query = query;
            this.sql = sql;
        }
    }

    /** Generates the repository of a single-query group. */
    private GeneratedFile generate(QueryModel query) {
        return codeGenerator.generate(
            new QueryGroupModel(
                GROUP,
                List.of(query)
            )
        );
    }

    private QueryModel query(String name, List<QueryColumn> columns, List<QueryParameter> parameters) {
        return new QueryModel(
            name,
            QueryType.MANY,
            "users",
            SQL,
            parameters.stream()
                .map(QueryParameter::index)
                .toList(),
            columns,
            parameters,
            null
        );
    }

    private void assertCompiles(GeneratedFile file) throws IOException {
        Path sourceDirectory = tempDir.resolve("generated");
        Path outputDirectory = tempDir.resolve("classes");

        Files.createDirectories(sourceDirectory);
        Files.createDirectories(outputDirectory);

        Path sourceFile = sourceDirectory.resolve(file.path());

        Files.createDirectories(sourceFile.getParent());

        Files.writeString(sourceFile, file.content());

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();

        assertNotNull(compiler);

        int result = compiler.run(
            null,
            null,
            null,
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            outputDirectory.toString(),
            sourceFile.toString()
        );

        assertEquals(0, result);
    }
}
