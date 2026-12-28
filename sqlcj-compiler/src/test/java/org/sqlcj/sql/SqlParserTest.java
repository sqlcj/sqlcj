package org.sqlcj.sql;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.sqlcj.pgparser.nodes.SelectStmt;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlParserTest {

    /**
     * One SQL parser reads every source of this test and is closed when the
     * test class is done, as one compilation run shares one parser.
     */
    private static final SqlParser PARSER = new SqlParser();

    @AfterAll
    static void closeParser() {
        PARSER.close();
    }

    @Test
    void shouldReplaceOnlyParsedParameterTokens() {
        String sql = """
            SELECT id, '$1 literal' AS "c$1"
            FROM a$1b -- $9 line comment
            WHERE id = $1 /* $8 block comment */
              AND name = $2
            """;

        ParsedSql parsedSql = PARSER.parse(sql);

        assertInstanceOf(SelectStmt.class, parsedSql.statement());

        assertEquals(
            """
                SELECT id, '$1 literal' AS "c$1"
                FROM a$1b -- $9 line comment
                WHERE id = ? /* $8 block comment */
                  AND name = ?
                """,
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(1, 2), parsedSql.parameters().indexes());
    }

    @Test
    void shouldPreserveSourceWithoutParameters() {
        String sql = """
            SELECT id
            FROM users;
            """;

        ParsedSql parsedSql = PARSER.parse(sql);

        assertEquals(sql, parsedSql.parameters().executableSql());
        assertTrue(parsedSql.parameters().indexes().isEmpty());
    }

    /**
     * The driver runs every statement of a source, so one that sqlcj did not
     * analyze must not reach it.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "UPDATE users SET name = 'a' WHERE id = :id;\nDELETE FROM users;",
            "UPDATE users SET name = 'a' WHERE id = :id;\nDELETE FROM users WHERE id = :id",
            "SELECT 1; SELECT 2"
        }
    )
    void shouldRejectSeveralStatements(String sql) {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse(sql)
        );

        assertEquals(
            "A query is one statement, but this one has 2; write each statement as a query of its own, "
                + "under its own '-- name:' header",
            exception.getMessage()
        );
    }

    /** A semicolon in a literal, a comment, or an empty statement ends no second statement. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT ';' AS a;",
            "SELECT 1; -- one; two",
            "SELECT 1;;",
            "SELECT 1 /* ; SELECT 2 */;\n"
        }
    )
    void shouldAcceptOneStatementBesideOtherSemicolons(String sql) {
        assertInstanceOf(SelectStmt.class, PARSER.parse(sql).statement());
    }

    @Test
    void shouldPreserveCarriageReturns() {
        String sql = "UPDATE users\r\nSET name = $2\r\nWHERE id = $1\r\n";

        ParsedSql parsedSql = PARSER.parse(sql);

        assertEquals(
            "UPDATE users\r\nSET name = ?\r\nWHERE id = ?\r\n",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(2, 1), parsedSql.parameters().indexes());
    }

    @Test
    void shouldReportRepeatedAndOutOfOrderIndexesInTextualOrder() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT * FROM users WHERE id = $2 AND id = $1 AND id = $2"
        );

        assertEquals(
            "SELECT * FROM users WHERE id = ? AND id = ? AND id = ?",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(2, 1, 2), parsedSql.parameters().indexes());
    }

    @Test
    void shouldCompileParametersOfSupportedWrites() {
        ParsedSql insert = PARSER.parse("INSERT INTO users (id, name) VALUES ($1, $2)");

        assertEquals(
            "INSERT INTO users (id, name) VALUES (?, ?)",
            insert.parameters().executableSql()
        );

        ParsedSql delete = PARSER.parse("DELETE FROM users WHERE id = $1");

        assertEquals(
            "DELETE FROM users WHERE id = ?",
            delete.parameters().executableSql()
        );
    }

    /**
     * Each distinct name is one logical parameter numbered by its first
     * textual occurrence, and every occurrence becomes a {@code ?} of its own.
     */
    @Test
    void shouldCompileNamedParametersByFirstOccurrence() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT * FROM users WHERE (name = :term OR bio = :term) AND id > :minId"
        );

        assertEquals(
            "SELECT * FROM users WHERE (name = ? OR bio = ?) AND id > ?",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(1, 1, 2), parsedSql.parameters().indexes());
        assertEquals(List.of("term", "minId"), parsedSql.parameters().names());
        assertFalse(parsedSql.parameters().hasPositionalParameter());
    }

    /** Names are compared exactly as written, so case distinguishes them. */
    @Test
    void shouldCompileNamesThatDifferInCaseAsDistinctParameters() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT * FROM users WHERE name = :term AND bio = :Term"
        );

        assertEquals(List.of(1, 2), parsedSql.parameters().indexes());
        assertEquals(List.of("term", "Term"), parsedSql.parameters().names());
    }

    @Test
    void shouldReportBothPlaceholderFormsOfOneSource() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT * FROM users WHERE id = $1 AND name = :name"
        );

        assertTrue(parsedSql.parameters().hasPositionalParameter());
        assertEquals(List.of("name"), parsedSql.parameters().names());
    }

    /**
     * Only a name or one parameter group and field written directly after a
     * single colon is a parameter, so a quoted name, an ampersand placeholder,
     * a separated name, a separated group, a quoted group, and a numeric bind
     * stay in the SQL for semantic analysis to reject.
     */
    @Test
    void shouldNotCompileUnsupportedNamedPlaceholderForms() {
        for (
            String sql : List.of(
                "SELECT * FROM users WHERE id = :\"x\"",
                "SELECT * FROM users WHERE id = &x",
                "SELECT * FROM users WHERE id = : x",
                "SELECT * FROM users WHERE id = : a . b",
                "SELECT * FROM users WHERE id = :\"a\".b",
                "SELECT * FROM users WHERE id = :1"
            )
        ) {
            ParsedSql parsedSql = PARSER.parse(sql);

            assertEquals(sql, parsedSql.parameters().executableSql());
            assertTrue(parsedSql.parameters().indexes().isEmpty());
            assertTrue(parsedSql.parameters().names().isEmpty());
        }
    }

    /**
     * A source PostgreSQL rejects reports the one unsupported named placeholder
     * its error stands at, because its tree was never completed and the other
     * forms it writes are found only by reading it again.
     */
    @Test
    void shouldReportNamedPlaceholdersThatWereNotCompiled() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT id FROM users WHERE id = :id AND id = abs(:a.b.c) ORDER BY :\"x\", &y"
        );

        assertEquals(
            List.of(":\"x\""),
            parsedSql.parameters().uncompiledPlaceholders()
        );
    }

    /**
     * One parameter group and one field of it, written without a space, are one
     * logical parameter named after both, numbered by first occurrence, and
     * every occurrence of it becomes a {@code ?} of its own, a cast occurrence
     * included.
     */
    @Test
    void shouldCompileParameterGroupPlaceholders() {
        ParsedSql parsedSql = PARSER.parse(
            """
                SELECT * FROM users
                WHERE (:criteria.name::text IS NULL OR name = :criteria.name)
                LIMIT :page.size OFFSET :page.offset"""
        );

        assertEquals(
            """
                SELECT * FROM users
                WHERE (?::text IS NULL OR name = ?)
                LIMIT ? OFFSET ?""",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(1, 1, 2, 3), parsedSql.parameters().indexes());

        assertEquals(
            List.of("criteria.name", "page.size", "page.offset"),
            parsedSql.parameters().names()
        );

        assertTrue(parsedSql.parameters().uncompiledPlaceholders().isEmpty());
        assertFalse(parsedSql.parameters().hasPositionalParameter());
    }

    /**
     * A deeper chain names no parameter group, so the placeholder pass writes the
     * group and the field it reads, leaves the rest of the chain in the SQL, and
     * the whole placeholder is reported as one that was not compiled, which
     * semantic analysis rejects.
     */
    @Test
    void shouldNotCompileADeeperChainAsAParameterGroup() {
        ParsedSql parsedSql = PARSER.parse("SELECT * FROM users WHERE id = :a.b.c");

        assertEquals(
            "SELECT * FROM users WHERE id = ?.c",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of("a.b"), parsedSql.parameters().names());

        assertEquals(
            List.of(":a.b.c"),
            parsedSql.parameters().uncompiledPlaceholders()
        );
    }

    /**
     * A group placeholder and a plain one of the same field name are two
     * logical parameters, because the name a group states is the group and the
     * field together.
     */
    @Test
    void shouldCompileAGroupFieldAndAPlainNameAsDistinctParameters() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT * FROM users WHERE name = :criteria.name AND bio = :name"
        );

        assertEquals(
            "SELECT * FROM users WHERE name = ? AND bio = ?",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(1, 2), parsedSql.parameters().indexes());
        assertEquals(List.of("criteria.name", "name"), parsedSql.parameters().names());
    }

    @Test
    void shouldReportNoUncompiledPlaceholderForSupportedForms() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT id FROM users WHERE id = $1 AND name = '&x' -- :\"x\""
        );

        assertTrue(parsedSql.parameters().uncompiledPlaceholders().isEmpty());
    }

    @Test
    void shouldPreserveNamedPlaceholderTextThatIsNotAParameter() {
        String sql = """
            SELECT id, ':id literal' AS "c:id"
            FROM users -- :id line comment
            WHERE id = :id /* :id block comment */
            """;

        ParsedSql parsedSql = PARSER.parse(sql);

        assertEquals(
            """
                SELECT id, ':id literal' AS "c:id"
                FROM users -- :id line comment
                WHERE id = ? /* :id block comment */
                """,
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(1), parsedSql.parameters().indexes());
        assertEquals(List.of("id"), parsedSql.parameters().names());
    }

    @Test
    void shouldReportAnonymousParameterOutsideAnalyzedExpressions() {
        ParsedSql parsedSql = PARSER.parse("SELECT id FROM users WHERE id = $1 LIMIT ?");

        assertTrue(parsedSql.parameters().hasAnonymousParameter());
    }

    @Test
    void shouldNotReportAnonymousParameterForProtectedText() {
        String sql = """
            SELECT id, '? literal' AS "c?"
            FROM users -- ? line comment
            WHERE id = $1 /* ? block comment */
            """;

        ParsedSql parsedSql = PARSER.parse(sql);

        assertFalse(parsedSql.parameters().hasAnonymousParameter());

        assertEquals(
            """
                SELECT id, '? literal' AS "c?"
                FROM users -- ? line comment
                WHERE id = ? /* ? block comment */
                """,
            parsedSql.parameters().executableSql()
        );
    }

    /** Dollar-quoted text is a literal, so a {@code $N} inside it is text. */
    @Test
    void shouldPreserveParameterTextInsideDollarQuotedText() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT $$ $1 dollar quoted $$ FROM users WHERE id = $1"
        );

        assertEquals(
            "SELECT $$ $1 dollar quoted $$ FROM users WHERE id = ?",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(1), parsedSql.parameters().indexes());
    }

    /**
     * A query PostgreSQL's own grammar rejects fails with PostgreSQL's own
     * message. The compiler names the failing query and its header line, so the
     * reason states PostgreSQL's wording alone, without a location and without
     * an exception class name.
     */
    @Test
    void shouldReportSyntaxFailureWithoutExceptionClassNames() {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse("""
                SELECT id, name
                FROM users
                WHERE id = $1
                  AND AND name = $2""")
        );

        assertEquals(
            "syntax error at or near \"AND\"",
            exception.getMessage()
        );
    }

    /** A syntax failure at the end of input has no token to quote. */
    @Test
    void shouldReportSyntaxFailureAtEndOfInput() {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse("SELECT id FROM users WHERE id =")
        );

        assertEquals("syntax error at end of input", exception.getMessage());
    }

    /** A reason stays one line, so a quoted token that spans lines is escaped. */
    @Test
    void shouldEscapeLineBreaksOfTheUnexpectedToken() {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse("SELECT id FROM users WHERE id = 'x' 'a\nb'")
        );

        assertEquals(
            "syntax error at or near \"'a\\nb'\"",
            exception.getMessage()
        );
    }

    /**
     * A placeholder PostgreSQL's message quotes is the {@code $n} the
     * placeholder pass wrote, which is sqlcj's own text, so the reason quotes
     * the placeholder as the query spells it.
     */
    @Test
    void shouldQuoteAWrittenPlaceholderAsTheQuerySpellsIt() {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse("SELECT id FROM :table.name")
        );

        assertEquals("syntax error at or near \":table.name\"", exception.getMessage());
    }

    /**
     * A query PostgreSQL rejects whose tokens hold an operator written with a
     * {@code ?}, or a {@code :} the placeholder pass left outside a subscript,
     * is read on by the parser the analysis reads, because sqlcj states the
     * diagnostic of an anonymous and of an unsupported named placeholder itself.
     */
    @Test
    void shouldReadOnWhenPostgresRejectsAPlaceholderFormSqlcjStatesItself() {
        ParsedSql named = PARSER.parse("SELECT id FROM users WHERE id = :\"x\"");

        assertEquals(List.of(":\"x\""), named.parameters().uncompiledPlaceholders());

        ParsedSql anonymous = PARSER.parse(
            "SELECT id FROM events WHERE a > now() - interval ?"
        );

        assertTrue(anonymous.parameters().hasAnonymousParameter());
    }

    /**
     * A source that writes a binary JSONB key-existence operator and then fails
     * somewhere else keeps PostgreSQL's own message: the {@code ?} is that
     * operator, and the error stands outside the bracket group, if any, that
     * encloses it.
     */
    @Test
    void shouldReportPostgresMessageForAFailureAwayFromAJsonKeyOperator() {
        assertEquals(
            "syntax error at end of input",
            parseFailureOf("SELECT meta ? 'k' FROM t WHERE")
        );
    }

    /**
     * A {@code ?} written after an operand is the key-existence operator
     * wherever a bracket group encloses it too, so a failure elsewhere inside
     * that group is PostgreSQL's own rather than the anonymous placeholder's.
     * Only a {@code ?} written where an operand was expected, such as a frame
     * bound's, carries its group's own failure.
     *
     * <p>A column named with a keyword PostgreSQL does not reserve, such as
     * {@code data} or {@code options}, is scanned as that keyword and ends an
     * operand all the same, qualified or not.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users WHERE (metadata ? 'k' AND name foo)"
                + "|syntax error at or near \"foo\"",
            "SELECT id FROM users"
                + " WHERE id IN (SELECT id FROM users WHERE metadata ? 'k' AND total oops)"
                + "|syntax error at or near \"oops\"",
            "WITH a AS (SELECT id FROM users WHERE metadata ? 'k' ORDER BY) SELECT id FROM a"
                + "|syntax error at or near \")\"",
            "SELECT id FROM items WHERE (data ? 'k' oops)|syntax error at or near \"oops\"",
            "SELECT id FROM items i WHERE (i.data ? 'k' oops)"
                + "|syntax error at or near \"oops\"",
            "SELECT id FROM items WHERE (data ? 'k' AND id = 1 oops)"
                + "|syntax error at or near \"oops\""
        }
    )
    void shouldReportPostgresMessageForAFailureInTheGroupOfAJsonKeyOperator(
        String sql,
        String reason
    ) {
        assertEquals(reason, parseFailureOf(sql));
    }

    /**
     * A {@code ?} PostgreSQL's grammar reads no value at keeps PostgreSQL's own
     * message, even where the query writes no operand before it at all: an
     * {@code EXISTS} takes a parenthesized subquery, so reading the {@code ?} as
     * a parameter stops the grammar sooner than the query's own failure does.
     */
    @Test
    void shouldReportPostgresMessageWhereAParameterReadsNoFurther() {
        assertEquals(
            "syntax error at or near \"FROM\"",
            parseFailureOf("SELECT exists ? FROM t")
        );
    }

    /**
     * The same holds for the two key-existence operators whose own spelling
     * holds a {@code |} or an {@code &}, written after a keyword-named column.
     */
    @Test
    void shouldReportPostgresMessageForAFailureInTheGroupOfAnArrayJsonKeyOperator() {
        assertEquals(
            "syntax error at or near \"oops\"",
            parseFailureOf("SELECT id FROM items WHERE (options ?| array['a'] oops)")
        );

        assertEquals(
            "syntax error at or near \"oops\"",
            parseFailureOf("SELECT id FROM items i WHERE (i.value ?& array['a'] oops)")
        );
    }

    /**
     * A comment written between an operand and the key-existence operator is no
     * token of the expression, so the operator still stands after that operand
     * and a failure elsewhere in its group stays PostgreSQL's own.
     */
    @Test
    void shouldReadAJsonKeyOperatorWrittenAfterAComment() {
        assertEquals(
            "syntax error at or near \"foo\"",
            parseFailureOf("""
                SELECT id FROM users
                WHERE (metadata -- note
                  ? 'k' AND name foo)""")
        );
    }

    /**
     * PostgreSQL reads a word it does not reserve as a name wherever a name was
     * written: a select item's alias written without {@code AS}, a derived
     * table's alias, and a {@code WITH} name. Each such source is read as the
     * statement it writes, where the compiler's own grammar reserved the word
     * and reported how to write it instead.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id settings FROM events",
            "SELECT id Settings FROM events",
            "SELECT id FROM (SELECT id FROM events) settings",
            "SELECT e.id FROM events e JOIN (SELECT id FROM events) settings"
                + " ON settings.id = e.id",
            "SELECT e.id FROM events e, LATERAL (SELECT id FROM events) settings",
            "WITH settings AS (SELECT id FROM events) SELECT id FROM settings"
        }
    )
    void shouldReadAWordPostgresDoesNotReserveAsAName(String sql) {
        assertInstanceOf(SelectStmt.class, PARSER.parse(sql).statement());
    }

    /** The reason of one source the parser cannot read. */
    private String parseFailureOf(String sql) {
        return assertThrows(SqlParseException.class, () -> PARSER.parse(sql)).getMessage();
    }

    /**
     * A word PostgreSQL does not reserve is read as a name on either side of
     * the JSONB key-existence operators {@code ?}, {@code ?|}, and {@code ?&},
     * including a word the parser reads as a form of its own there, such as the
     * {@code key} of its own {@code KEY ?} form and the {@code row} it reads as
     * a row constructor. The source is copied as written, with the operator
     * doubled for the driver and the placeholders compiled.
     */
    @Test
    void shouldReadANameOnEitherSideOfAJsonKeyExistenceOperator() {
        assertEquals(
            "SELECT id FROM events WHERE settings ?? 'k'",
            executableSqlOf("SELECT id FROM events WHERE settings ? 'k'")
        );

        assertEquals(
            "SELECT id FROM events WHERE settings ??| ?",
            executableSqlOf("SELECT id FROM events WHERE settings ?| :keys")
        );

        assertEquals(
            "SELECT id FROM events WHERE settings ??& array['a']",
            executableSqlOf("SELECT id FROM events WHERE settings ?& array['a']")
        );

        assertEquals(
            "SELECT id FROM events WHERE prior ?? 'k'",
            executableSqlOf("SELECT id FROM events WHERE prior ? 'k'")
        );

        assertEquals(
            "SELECT id FROM events WHERE data ?? settings",
            executableSqlOf("SELECT id FROM events WHERE data ? settings")
        );

        assertEquals(
            "SELECT id FROM events WHERE data ??| prior",
            executableSqlOf("SELECT id FROM events WHERE data ?| prior")
        );

        assertEquals(
            "SELECT id FROM events WHERE key ?? 'k'",
            executableSqlOf("SELECT id FROM events WHERE key ? 'k'")
        );

        assertEquals(
            "SELECT id FROM events WHERE data ?? row",
            executableSqlOf("SELECT id FROM events WHERE data ? row")
        );
    }

    /**
     * The same name is read wherever a query writes such a test: in a select
     * item, in {@code RETURNING}, in an {@code UPDATE} assignment, in
     * {@code ORDER BY}, and inside parentheses.
     */
    @Test
    void shouldReadANameBesideAJsonKeyExistenceOperatorInEveryExpressionPosition() {
        assertEquals(
            "SELECT settings ?? 'k' AS has FROM events",
            executableSqlOf("SELECT settings ? 'k' AS has FROM events")
        );

        assertEquals(
            "INSERT INTO events (id, settings) VALUES (?, ?) RETURNING settings ??| array['a']",
            executableSqlOf(
                "INSERT INTO events (id, settings) VALUES ($1, $2)"
                    + " RETURNING settings ?| array['a']"
            )
        );

        assertEquals(
            "UPDATE events SET flag = settings ??& array['a'] WHERE id = ?",
            executableSqlOf(
                "UPDATE events SET flag = settings ?& array['a'] WHERE id = $1"
            )
        );

        assertEquals(
            "SELECT id FROM events ORDER BY settings ?? 'k'",
            executableSqlOf("SELECT id FROM events ORDER BY settings ? 'k'")
        );

        assertEquals(
            "SELECT id FROM events WHERE (settings ?? 'k')",
            executableSqlOf("SELECT id FROM events WHERE (settings ? 'k')")
        );
    }

    /**
     * A {@code ?} PostgreSQL's grammar reads a value at is the anonymous
     * placeholder and no key-existence operator, so the words around it keep
     * their keyword meaning and the placeholder reaches the analyzer as written.
     * The grammar decides it, so every row count, every window frame bound, and
     * every bound of a {@code BETWEEN} frame is one, under an ordering the query
     * writes {@code ASC}, {@code DESC}, or {@code NULLS} on as well.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM events WHERE a > now() - interval ?",
            "SELECT id FROM events WHERE a = prior ?",
            "SELECT id FROM events ORDER BY id OFFSET ? ROWS",
            "SELECT id FROM events ORDER BY id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
            "SELECT id FROM events ORDER BY id OFFSET ? ROW FETCH FIRST 1 ROW ONLY",
            "SELECT id FROM events ORDER BY id LIMIT ? OFFSET ? ROWS",
            "SELECT id FROM events ORDER BY id FETCH FIRST ? ROWS ONLY",
            "SELECT id FROM events WHERE id = ?",
            "SELECT id FROM events WHERE id BETWEEN ? AND 3",
            "SELECT (sum(amount) OVER (ORDER BY id ROWS ? PRECEDING))::numeric AS r FROM events",
            "SELECT (count(*) OVER (ORDER BY id RANGE ? PRECEDING))::bigint AS r FROM events",
            "SELECT (count(*) OVER (ORDER BY id GROUPS ? PRECEDING))::bigint AS r FROM events",
            "SELECT (sum(amount) OVER (PARTITION BY name ROWS ? PRECEDING))::numeric AS r"
                + " FROM events",
            "SELECT (sum(amount) OVER (ORDER BY id DESC ROWS ? PRECEDING))::numeric AS r"
                + " FROM events",
            "SELECT (sum(amount) OVER (ORDER BY id ASC RANGE ? PRECEDING))::numeric AS r"
                + " FROM events",
            "SELECT (sum(amount) OVER (ORDER BY id DESC NULLS LAST ROWS ? PRECEDING))::numeric"
                + " AS r FROM events",
            "SELECT (sum(amount) OVER (ORDER BY id ROWS BETWEEN ? PRECEDING AND CURRENT ROW))"
                + "::numeric AS r FROM events",
            "SELECT (sum(amount) OVER (ORDER BY id GROUPS BETWEEN ? PRECEDING AND CURRENT ROW))"
                + "::numeric AS r FROM events",
            "SELECT (sum(amount) OVER (ORDER BY id ROWS BETWEEN ? PRECEDING AND 1 FOLLOWING))"
                + "::numeric AS r FROM events"
        }
    )
    void shouldLeaveAnAnonymousPlaceholderAfterAKeywordAsItIs(String sql) {
        ParsedSql parsedSql = PARSER.parse(sql);

        assertEquals(sql, parsedSql.parameters().executableSql());
        assertTrue(parsedSql.parameters().hasAnonymousParameter());
    }

    /** The compiled SQL of one source, which a later stage executes. */
    private String executableSqlOf(String sql) {
        return PARSER.parse(sql).parameters().executableSql();
    }

    /**
     * A lexical failure such as an unterminated string literal is PostgreSQL's
     * scanner's own, which the placeholder pass reads the source with, so the
     * reason states PostgreSQL's wording alone.
     */
    @Test
    void shouldReportLexicalFailureWithoutExceptionClassNames() {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse("SELECT id, name FROM users WHERE name = 'abc;")
        );

        assertEquals(
            "unterminated quoted string at or near \"'abc;\"",
            exception.getMessage()
        );
        assertFalse(exception.getMessage().contains("org.sqlcj.pgparser"));
    }

    /**
     * One occurrence is reported per placeholder the source spells, in textual
     * order at every clause and nesting depth, each with the cast whose direct
     * operand it is.
     */
    @Test
    void shouldReportPlaceholderOccurrencesInTextualOrder() {
        ParsedSql parsedSql = PARSER.parse("""
            WITH recent AS (SELECT id FROM orders WHERE total = :amount::numeric)
            SELECT :label::text AS label, id
            FROM users
            WHERE id = :id
              AND EXISTS (SELECT 1 FROM tasks WHERE tasks.name = CAST(:task AS text))
            ORDER BY id
            OFFSET :skip::int
            LIMIT :pageSize::int""");

        assertEquals(
            List.of("amount", "label", "id", "task", "skip", "pageSize"),
            placeholderNames(parsedSql)
        );

        assertEquals(
            List.of("numeric", "text", "none", "text", "int", "int"),
            castTypes(parsedSql)
        );
    }

    /**
     * Every occurrence of one placeholder is reported, and only a placeholder a
     * cast casts directly carries a cast, which for a chain of casts is the
     * cast that applies first.
     */
    @Test
    void shouldReportTheCastThatCastsAPlaceholderDirectly() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT id FROM users WHERE id = :a::text::int AND id = (:b)::int AND id = :a"
        );

        assertEquals(List.of("a", "b", "a"), placeholderNames(parsedSql));
        assertEquals(List.of("text", "int", "none"), castTypes(parsedSql));
        assertEquals(List.of(1, 2, 1), parsedSql.parameters().indexes());
    }

    /**
     * Where a placeholder stands is the smallest expression the parse tree
     * reports around it, written as the source writes it: an {@code IN} list is
     * not an expression of its own, so its placeholders stand in the whole
     * {@code IN} predicate, and an expression written across lines is written
     * on one line, with whatever separates two tokens written as one space.
     */
    @Test
    void shouldReportTheEnclosingExpressionOfAPlaceholder() {
        assertEquals(
            List.of("lower(name) = :name"),
            enclosings("SELECT id FROM users WHERE lower(name) = :name")
        );

        assertEquals(
            List.of("id IN (:a, :b)", "id IN (:a, :b)"),
            enclosings("SELECT id FROM users WHERE id IN (:a, :b)")
        );

        assertEquals(
            List.of("'%' || :q"),
            enclosings("""
                SELECT id
                FROM users
                WHERE name LIKE '%' ||   -- the prefix
                      :q || '%'""")
        );
    }

    /**
     * A placeholder the parse tree reports no expression around stands alone in
     * its clause, which the keyword that opens that clause names in upper case.
     */
    @Test
    void shouldReportTheClauseOfAPlaceholderThatStandsAlone() {
        assertEquals(
            List.of("ORDER BY"),
            enclosings("SELECT id FROM users ORDER BY name, :sort")
        );

        assertEquals(
            List.of("GROUP BY"),
            enclosings("SELECT id FROM users GROUP BY :grouping")
        );

        assertEquals(
            List.of("HAVING"),
            enclosings("SELECT id FROM users GROUP BY name HAVING $1")
        );

        assertEquals(
            List.of("FETCH"),
            enclosings("SELECT id FROM users FETCH FIRST :rows ROWS ONLY")
        );

        assertEquals(
            List.of("ON"),
            enclosings("SELECT u.id FROM users u JOIN profiles p ON :matches")
        );

        assertEquals(
            List.of("DISTINCT ON"),
            enclosings("SELECT DISTINCT ON (:sort) id FROM users")
        );

        assertEquals(
            List.of("WHERE"),
            enclosings("UPDATE users SET name = 'x' WHERE :matches")
        );
    }

    /** Where each placeholder occurrence of a source stands. */
    private List<String> enclosings(String sql) {
        return PARSER.parse(sql).placeholders().stream()
            .map(PlaceholderOccurrence::enclosing)
            .toList();
    }

    private List<String> placeholderNames(ParsedSql parsedSql) {
        List<String> names = parsedSql.parameters().names();

        return parsedSql.placeholders().stream()
            .map(occurrence -> names.get(occurrence.placeholder().number() - 1))
            .toList();
    }

    /** The declared cast type of each occurrence, and {@code none} for none. */
    private List<String> castTypes(ParsedSql parsedSql) {
        return parsedSql.placeholders().stream()
            .map(PlaceholderOccurrence::cast)
            .map(
                cast -> cast == null
                    ? "none"
                    : SqlTokens.typeSpelling(parsedSql.scanned(), cast.typeName())
            )
            .toList();
    }

    /** A block comment nests as in PostgreSQL and ends at its last delimiter. */
    @Test
    void shouldPreserveParameterTextInsideNestedBlockComment() {
        ParsedSql parsedSql = PARSER.parse(
            "SELECT id FROM users /* outer /* $8 inner */ $9 still comment */ WHERE id = $1"
        );

        assertEquals(
            "SELECT id FROM users /* outer /* $8 inner */ $9 still comment */ WHERE id = ?",
            parsedSql.parameters().executableSql()
        );

        assertEquals(List.of(1), parsedSql.parameters().indexes());
    }
}
