package org.sqlcj.sql;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the parameters one query source is built into, which PostgreSQL's
 * own grammar reads and {@link SqlParameterBuilder} writes the JDBC markers of.
 *
 * <p>These are the cases the compiler of the parser's own tokens was checked
 * with, read here through {@link SqlParser} alone, because the parameters are
 * now built from the statement PostgreSQL read rather than from tokens this
 * compiler fabricates.
 */
class SqlParameterBuilderTest {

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
    void shouldReplaceEachPlaceholderWithAMarker() {
        SqlParameters parameters = parameters("SELECT * FROM users WHERE id = $1");

        assertEquals("SELECT * FROM users WHERE id = ?", parameters.executableSql());
        assertEquals(List.of(1), parameters.indexes());
        assertEquals(List.of(31), parameters.offsets());
    }

    /**
     * Each replacement reports the offset its own {@code ?} takes in the built
     * SQL, which a shorter replacement before it and placeholder text inside a
     * string literal, such as the {@code $1} of one, both move.
     */
    @Test
    void shouldReportTheOffsetOfEachMarker() {
        SqlParameters parameters = parameters(
            "SELECT id FROM users WHERE tag = '$1' AND code = $2 AND id = $1"
        );

        assertEquals(
            "SELECT id FROM users WHERE tag = '$1' AND code = ? AND id = ?",
            parameters.executableSql()
        );

        assertEquals(List.of(2, 1), parameters.indexes());
        assertEquals(List.of(49, 60), parameters.offsets());

        assertEquals(
            '?',
            parameters.executableSql().charAt(parameters.offsets().get(0))
        );
    }

    /**
     * The built SQL ends at the semicolon that ends the statement, because the
     * driver runs a comment after it as a statement of its own.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "\n\n-- The next query.",
            " -- on the same line",
            " -- one; two",
            "\n/* one; two */",
            "\n-- $2 and :name and ?",
            ";",
            " ; -- after an empty statement\n;"
        }
    )
    void shouldEndAtTheSemicolonOfTheStatement(String rest) {
        SqlParameters parameters = parameters("SELECT * FROM users WHERE id = $1;" + rest);

        assertEquals("SELECT * FROM users WHERE id = ?;", parameters.executableSql());
        assertEquals(List.of(1), parameters.indexes());
        assertEquals(List.of(31), parameters.offsets());
    }

    /**
     * A semicolon inside a literal, a quoted name, or a comment ends no
     * statement, and a comment that no semicolon stands before is kept.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT ';' AS a -- b",
            "SELECT $$a; -- b$$ AS a;",
            "SELECT 1 AS \"a;b\" /* c */;",
            "SELECT 1 -- a; b\n;",
            "SELECT 1 /* a; b */ AS c",
            "-- a; b\nSELECT 1 AS c;",
            "SELECT 1 AS c\n\n-- The next query; no semicolon before it.",
            "SELECT 1 AS c"
        }
    )
    void shouldKeepEverythingUpToTheEndOfTheStatement(String sql) {
        assertEquals(sql, parameters(sql).executableSql());
    }

    /** A {@code $1} written inside an identifier is that identifier's own text. */
    @Test
    void shouldIgnoreTextThatIsNotAPlaceholder() {
        SqlParameters parameters = parameters("SELECT a$1b FROM users");

        assertEquals("SELECT a$1b FROM users", parameters.executableSql());
        assertTrue(parameters.indexes().isEmpty());
    }

    /**
     * A {@code $} written with no index at all is no placeholder, and
     * PostgreSQL's own scanner rejects it, so the source never reaches this
     * builder.
     */
    @Test
    void shouldRejectADollarWithoutIndexDigits() {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse("SELECT * FROM users WHERE id = $")
        );

        assertEquals("syntax error at or near \"$\"", exception.getMessage());
    }

    @Test
    void shouldReplaceANamedPlaceholder() {
        SqlParameters parameters = parameters("SELECT * FROM users WHERE id = :id");

        assertEquals("SELECT * FROM users WHERE id = ?", parameters.executableSql());
        assertEquals(List.of(1), parameters.indexes());
        assertEquals(List.of("id"), parameters.names());
    }

    /**
     * One colon, group, {@code .}, and field written directly after each other
     * are one parameter whose name is the group and the field, and whose marker
     * spans all of them.
     */
    @Test
    void shouldReplaceAParameterGroupPlaceholder() {
        SqlParameters parameters = parameters("SELECT * FROM users WHERE id = :page.size");

        assertEquals("SELECT * FROM users WHERE id = ?", parameters.executableSql());
        assertEquals(List.of(1), parameters.indexes());
        assertEquals(List.of("page.size"), parameters.names());
    }

    /**
     * A field separated from its {@code .} is other text, so the name after the
     * colon is the parameter and the rest stays in the SQL.
     */
    @Test
    void shouldIgnoreAParameterGroupFieldSeparatedFromItsSeparator() {
        SqlParameters parameters = parameters("SELECT * FROM users WHERE id = :page. size");

        assertEquals("SELECT * FROM users WHERE id = ?. size", parameters.executableSql());
        assertEquals(List.of("page"), parameters.names());
    }

    /**
     * A named placeholder this builder did not write is reported as the source
     * spells it, through a chained cast of the same operand.
     */
    @Test
    void shouldReportANamedPlaceholderThatIsACastOperand() {
        assertEquals(
            List.of(":\"x\""),
            parameters("SELECT * FROM users WHERE id = :\"x\"::bigint")
                .uncompiledPlaceholders()
        );

        assertEquals(
            List.of("&y"),
            parameters("SELECT * FROM users WHERE code = &y::int::bigint")
                .uncompiledPlaceholders()
        );
    }

    /** A cast operand this builder wrote a marker for is not reported again. */
    @Test
    void shouldNotReportAWrittenNamedPlaceholderThatIsACastOperand() {
        SqlParameters parameters = parameters("SELECT * FROM users WHERE id = :x::bigint");

        assertEquals("SELECT * FROM users WHERE id = ?::bigint", parameters.executableSql());
        assertEquals(List.of(1), parameters.indexes());
        assertEquals(List.of("x"), parameters.names());
        assertTrue(parameters.uncompiledPlaceholders().isEmpty());
    }

    /**
     * A placeholder the query tests for null is reported as null tested: the
     * operand of {@code IS [NOT] NULL}, including its {@code ISNULL} and
     * {@code NOTNULL} spellings, either side of
     * {@code IS [NOT] DISTINCT FROM}, and an argument of an unqualified
     * {@code COALESCE} or {@code NULLIF}.
     */
    @Test
    void shouldReportTheNullTestedPositionsOfAPlaceholder() {
        assertEquals(List.of(true), nullTests("SELECT id FROM users WHERE :a IS NULL"));
        assertEquals(List.of(true), nullTests("SELECT id FROM users WHERE :a IS NOT NULL"));
        assertEquals(List.of(true), nullTests("SELECT id FROM users WHERE :a ISNULL"));
        assertEquals(List.of(true), nullTests("SELECT id FROM users WHERE :a NOTNULL"));

        assertEquals(
            List.of(true, true),
            nullTests("SELECT id FROM users WHERE :a IS DISTINCT FROM :b")
        );

        assertEquals(
            List.of(true),
            nullTests("SELECT id FROM users WHERE name IS NOT DISTINCT FROM :a")
        );

        assertEquals(
            List.of(true, true),
            nullTests("SELECT id FROM users WHERE COALESCE(:a, :b) = name")
        );

        assertEquals(
            List.of(true, true),
            nullTests("SELECT id FROM users WHERE NULLIF(:a, :b) = name")
        );
    }

    /**
     * The tested value is the placeholder itself, a cast chain of it, or a
     * parenthesized one, so a placeholder another expression computes with is
     * not tested, and neither is one a clause only compares.
     */
    @Test
    void shouldReportOnlyTheTestedValueItselfAsNullTested() {
        assertEquals(List.of(true), nullTests("SELECT id FROM users WHERE :a::text IS NULL"));

        assertEquals(
            List.of(true),
            nullTests("SELECT id FROM users WHERE :a::text::varchar IS NULL")
        );

        assertEquals(List.of(true), nullTests("SELECT id FROM users WHERE (:a) IS NULL"));
        assertEquals(List.of(true), nullTests("SELECT id FROM users WHERE (:a)::text IS NULL"));

        assertEquals(List.of(false), nullTests("SELECT id FROM users WHERE lower(:a) IS NULL"));
        assertEquals(List.of(false), nullTests("SELECT id FROM users WHERE name = :a"));
        assertEquals(List.of(false), nullTests("SELECT id FROM users WHERE id IN (:a)"));
        assertEquals(
            List.of(false),
            nullTests("SELECT id FROM users WHERE pg_catalog.coalesce(:a, name) = name")
        );
    }

    /**
     * A null test is reported wherever it stands, which includes one inside a
     * predicate of a criteria query and one inside a subquery, while the other
     * occurrences of the same name stay untested.
     */
    @Test
    void shouldReportANullTestAtEveryNestingDepth() {
        assertEquals(
            List.of(true, false),
            nullTests("SELECT id FROM users WHERE (:a::text IS NULL OR name = :a)")
        );

        assertEquals(
            List.of(false, true),
            nullTests("SELECT id FROM users WHERE name = :a AND (:a IS NULL OR id > 0)")
        );

        assertEquals(
            List.of(true),
            nullTests(
                "SELECT id FROM users WHERE EXISTS (SELECT 1 FROM orders WHERE :a::text IS NULL)"
            )
        );

        assertEquals(
            List.of(true),
            nullTests("UPDATE users SET name = 'x' WHERE :a::text IS NULL")
        );
    }

    /**
     * A placeholder one call writes as a direct argument is reported with that
     * call, written as the source writes it, and with the zero-based position
     * it takes among the arguments the call writes. A nested call reports the
     * call that writes the placeholder itself.
     *
     * <p>PostgreSQL states a {@code trim} as the {@code btrim} family it
     * resolves to, whose first argument is the trimmed string, so the trimmed
     * characters take the second position whichever way the call spells them.
     */
    @Test
    void shouldReportTheCallAPlaceholderIsAnArgumentOf() {
        assertEquals(
            List.of("lower(:name) 0"),
            calls("SELECT id FROM users WHERE name = lower(:name)")
        );

        assertEquals(
            List.of("lower(:name) 0", "date_trunc(:unit, :at) 0", "date_trunc(:unit, :at) 1"),
            calls("SELECT lower(:name) AS n, date_trunc(:unit, :at) AS d")
        );

        assertEquals(
            List.of("upper(:name) 0"),
            calls("SELECT id FROM users WHERE name = lower(upper(:name))"),
            "a nested call reports the call that writes the placeholder"
        );

        assertEquals(
            List.of("trim(:chars FROM name) 1"),
            calls("SELECT id FROM users WHERE name = trim(:chars FROM name)"),
            "PostgreSQL writes the trimmed string first, so the characters are second"
        );

        assertEquals(
            List.of("trim(BOTH ' ' FROM :name) 0"),
            calls("SELECT id FROM users WHERE name = trim(BOTH ' ' FROM :name)")
        );

        assertEquals(
            List.of("trim(BOTH FROM :name) 0"),
            calls("SELECT id FROM users WHERE name = trim(BOTH FROM :name)")
        );
    }

    /**
     * A window call's own arguments are reported with the call the source
     * writes, at the position it writes them.
     */
    @Test
    void shouldReportTheWindowCallOfAnOffsetPlaceholder() {
        assertEquals(
            List.of("lag(score, :offset) OVER (ORDER BY id) 1"),
            calls("SELECT lag(score, :offset) OVER (ORDER BY id) AS previous FROM users")
        );

        assertEquals(
            List.of(
                "lead(score, :offset, :fallback) OVER (ORDER BY id) 1",
                "lead(score, :offset, :fallback) OVER (ORDER BY id) 2"
            ),
            calls(
                "SELECT lead(score, :offset, :fallback) OVER (ORDER BY id) AS next FROM users"
            )
        );
    }

    /**
     * A placeholder no call writes as a direct argument reports no call: an
     * argument a cast wraps states that cast rather than the placeholder, a
     * window's own {@code PARTITION BY} and {@code ORDER BY} expressions are no
     * arguments of its call, and a placeholder outside every call is the
     * argument of none.
     */
    @Test
    void shouldReportNoCallForAPlaceholderThatIsNoDirectArgument() {
        assertEquals(List.of("none"), calls("SELECT lower(:name::text) AS n"));
        assertEquals(List.of("none"), calls("SELECT lower(CAST(:name AS text)) AS n"));

        assertEquals(
            List.of("lower(((:name))) 0"),
            calls("SELECT lower(((:name))) AS n"),
            "PostgreSQL states no parenthesis of an expression, so the argument is the"
                + " placeholder itself"
        );

        assertEquals(
            List.of("none"),
            calls("SELECT lag(score) OVER (PARTITION BY :part ORDER BY id) AS p FROM users")
        );

        assertEquals(
            List.of("none"),
            calls("SELECT lag(score) OVER (ORDER BY :sort) AS p FROM users")
        );

        assertEquals(List.of("none"), calls("SELECT id FROM users WHERE name = :name"));
    }

    /**
     * The JSONB key-existence operators are written doubled, which is the
     * escape the JDBC driver reads as the operator itself, and the offset
     * reported for a placeholder written after one accounts for the character
     * the doubling adds.
     */
    @Test
    void shouldWriteTheJsonKeyExistenceOperatorsDoubled() {
        SqlParameters key = parameters("SELECT id FROM docs WHERE meta ? 'vip'");

        assertEquals("SELECT id FROM docs WHERE meta ?? 'vip'", key.executableSql());
        assertFalse(key.hasAnonymousParameter());

        SqlParameters anyKey = parameters("SELECT id FROM docs WHERE meta ?| array['a','b']");

        assertEquals(
            "SELECT id FROM docs WHERE meta ??| array['a','b']",
            anyKey.executableSql()
        );

        SqlParameters allKeys = parameters(
            "SELECT id FROM docs WHERE meta ?& array['a'] AND n = :n"
        );

        assertEquals(
            "SELECT id FROM docs WHERE meta ??& array['a'] AND n = ?",
            allKeys.executableSql()
        );

        assertEquals(List.of(54), allKeys.offsets());
        assertEquals('?', allKeys.executableSql().charAt(54));
    }

    /**
     * A placeholder written as the right operand of the operator is replaced at
     * the position the doubled operator leaves it at.
     */
    @Test
    void shouldReportPlaceholderOffsetsAfterADoubledJsonKeyOperator() {
        SqlParameters named = parameters("SELECT id FROM docs WHERE meta ? :key");

        assertEquals("SELECT id FROM docs WHERE meta ?? ?", named.executableSql());
        assertEquals(List.of(34), named.offsets());
        assertEquals(List.of("key"), named.names());

        SqlParameters indexed = parameters("SELECT id FROM docs WHERE meta ?| $1");

        assertEquals("SELECT id FROM docs WHERE meta ??| ?", indexed.executableSql());
        assertEquals(List.of(35), indexed.offsets());
        assertEquals(List.of(1), indexed.indexes());
    }

    /**
     * A {@code ?} the source protects is neither the operator nor a
     * placeholder, so a string literal, a dollar-quoted string, a quoted
     * identifier, and a comment keep it as written.
     */
    @Test
    void shouldLeaveAProtectedQuestionMarkUnchanged() {
        assertUnchanged("SELECT id FROM docs WHERE tag = '?'");
        assertUnchanged("SELECT id FROM docs WHERE tag = $$?$$");
        assertUnchanged("SELECT id, \"a?b\" FROM docs");
        assertUnchanged("SELECT id FROM docs WHERE n = 1 -- ?\n");
        assertUnchanged("SELECT id FROM docs WHERE n = 1 /* ? */");
    }

    /**
     * A real anonymous placeholder is still reported where the operator stands
     * beside it, on either side of the operator.
     */
    @Test
    void shouldReportAnAnonymousParameterBesideAJsonKeyOperator() {
        SqlParameters right = parameters("SELECT id FROM docs WHERE meta ? ?");

        assertTrue(right.hasAnonymousParameter());

        SqlParameters left = parameters("SELECT id FROM docs WHERE ? ? 'a'");

        assertTrue(left.hasAnonymousParameter());
    }

    /** Requires that one source is built into itself and binds nothing. */
    private void assertUnchanged(String sql) {
        SqlParameters parameters = parameters(sql);

        assertEquals(sql, parameters.executableSql());
        assertTrue(parameters.offsets().isEmpty());
        assertFalse(parameters.hasAnonymousParameter());
    }

    /**
     * The call and the argument position of each placeholder occurrence of one
     * source, each written as the source writes the call followed by the
     * position, and {@code none} for an occurrence that is the direct argument
     * of no call.
     */
    private List<String> calls(String sql) {
        ParsedSql parsedSql = PARSER.parse(sql);

        return parsedSql.placeholders().stream()
            .map(
                occurrence -> occurrence.call() == null
                    ? "none"
                    : parsedSql.scanned().written(occurrence.call())
                        + " "
                        + occurrence.argument()
            )
            .toList();
    }

    /** Whether the query tests each of its placeholder occurrences for null. */
    private List<Boolean> nullTests(String sql) {
        return PARSER.parse(sql).placeholders().stream()
            .map(PlaceholderOccurrence::nullTested)
            .toList();
    }

    /** The built parameters of one source, as the parser reports it. */
    private SqlParameters parameters(String sql) {
        return PARSER.parse(sql).parameters();
    }
}
