package org.sqlcj.sql;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.sqlcj.pgparser.PgParser;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The placeholder pass, which writes the named placeholders of one query source
 * as the {@code $n} PostgreSQL's own grammar reads.
 *
 * <p>One parser of PostgreSQL's grammar reads every source of this test and is
 * closed when the test class is done, as one compilation run shares one parser.
 */
class PlaceholderPassTest {

    private static final PgParser PARSER = new PgParser();

    private final PlaceholderPass pass = new PlaceholderPass();

    @AfterAll
    static void closeParser() {
        PARSER.close();
    }

    /**
     * Each distinct name is numbered by its first occurrence, and every
     * occurrence of one name is written with that name's own number.
     */
    @Test
    void shouldNumberNamesByFirstOccurrence() {
        PlaceholderPass.PassedSql passed = pass(
            "SELECT * FROM users WHERE (name = :term OR bio = :term) AND id > :minId"
        );

        assertEquals(
            "SELECT * FROM users WHERE (name = $1 OR bio = $1) AND id > $2",
            passed.text()
        );

        assertEquals(List.of("term", "minId"), passed.names());
    }

    /** Names are compared exactly as written, so case distinguishes them. */
    @Test
    void shouldNumberNamesThatDifferInCaseDistinctly() {
        PlaceholderPass.PassedSql passed = pass(
            "SELECT * FROM users WHERE name = :term AND bio = :Term"
        );

        assertEquals("SELECT * FROM users WHERE name = $1 AND bio = $2", passed.text());
        assertEquals(List.of("term", "Term"), passed.names());
    }

    /**
     * One parameter group and one field of it, written without a space, are one
     * name, while a deeper chain names no group, so the group and the field are
     * written and the rest of the chain is left as written.
     */
    @Test
    void shouldWriteAParameterGroupAndField() {
        PlaceholderPass.PassedSql passed = pass(
            """
                SELECT * FROM users
                WHERE (:criteria.name::text IS NULL OR name = :criteria.name)
                LIMIT :page.size OFFSET :page.offset"""
        );

        assertEquals(
            """
                SELECT * FROM users
                WHERE ($1::text IS NULL OR name = $1)
                LIMIT $2 OFFSET $3""",
            passed.text()
        );

        assertEquals(
            List.of("criteria.name", "page.size", "page.offset"),
            passed.names()
        );
    }

    @Test
    void shouldWriteOnlyTheGroupAndFieldOfADeeperChain() {
        PlaceholderPass.PassedSql passed = pass("SELECT * FROM users WHERE id = :a.b.c");

        assertEquals("SELECT * FROM users WHERE id = $1.c", passed.text());
        assertEquals(List.of("a.b"), passed.names());
    }

    /** A cast follows the placeholder it casts, so {@code ::} opens no name. */
    @Test
    void shouldWriteAPlaceholderThatACastCasts() {
        PlaceholderPass.PassedSql passed = pass("SELECT * FROM users WHERE id = :x::int");

        assertEquals("SELECT * FROM users WHERE id = $1::int", passed.text());
        assertEquals(List.of("x"), passed.names());
    }

    /**
     * PostgreSQL's own scanner reads the source, so a string literal, a quoted
     * identifier, a line comment, a block comment, and a dollar-quoted body keep
     * the placeholder text they hold.
     */
    @Test
    void shouldLeavePlaceholderTextOfProtectedTextAsWritten() {
        String sql = """
            SELECT id, ':id literal' AS "c:id", $$ :id dollar quoted $$
            FROM users -- :id line comment
            WHERE id = :id /* :id block comment */
            """;

        PlaceholderPass.PassedSql passed = pass(sql);

        assertEquals(
            """
                SELECT id, ':id literal' AS "c:id", $$ :id dollar quoted $$
                FROM users -- :id line comment
                WHERE id = $1 /* :id block comment */
                """,
            passed.text()
        );

        assertEquals(List.of("id"), passed.names());
    }

    /** A {@code $N} the source itself writes is left as written. */
    @Test
    void shouldLeavePositionalPlaceholdersAsWritten() {
        PlaceholderPass.PassedSql passed = pass(
            "SELECT id FROM a$1b WHERE id = $2 AND name = :name"
        );

        assertEquals("SELECT id FROM a$1b WHERE id = $2 AND name = $1", passed.text());
        assertEquals(List.of("name"), passed.names());
    }

    /**
     * A {@code :} whose innermost open bracket is a subscript's {@code [} writes
     * an array slice and is left as written, while one inside a parenthesized
     * group of a subscript is a placeholder.
     */
    @Test
    void shouldLeaveASubscriptColonAsWritten() {
        assertEquals("SELECT a[1:n] FROM t", pass("SELECT a[1:n] FROM t").text());
        assertEquals("SELECT a[:n] FROM t", pass("SELECT a[:n] FROM t").text());
        assertEquals("SELECT a[($1)] FROM t", pass("SELECT a[(:i)] FROM t").text());
    }

    /**
     * An array constructor's own {@code [} holds expressions rather than a
     * slice, so a placeholder inside one is written, in the constructor written
     * after {@code ARRAY} and in the rows of a multidimensional constructor
     * alike.
     */
    @Test
    void shouldWriteAPlaceholderInsideAnArrayConstructor() {
        PlaceholderPass.PassedSql list = pass(
            "SELECT id FROM users WHERE id = ANY(ARRAY[:a, :b])"
        );

        assertEquals("SELECT id FROM users WHERE id = ANY(ARRAY[$1, $2])", list.text());
        assertEquals(List.of("a", "b"), list.names());
        assertFalse(list.hasUnwrittenColon());

        PlaceholderPass.PassedSql rows = pass("SELECT id FROM users WHERE scores = ARRAY[[:x]]");

        assertEquals("SELECT id FROM users WHERE scores = ARRAY[[$1]]", rows.text());
        assertEquals(List.of("x"), rows.names());
        assertFalse(rows.hasUnwrittenColon());

        PlaceholderPass.PassedSql lowerCase = pass("SELECT id FROM users WHERE tags && array[:tag]");

        assertEquals("SELECT id FROM users WHERE tags && array[$1]", lowerCase.text());
        assertEquals(List.of("tag"), lowerCase.names());
    }

    /**
     * A {@code [} that subscripts a value keeps the slice rule wherever it
     * stands, inside an array constructor included, which is the only
     * {@code [} written after a value rather than after {@code ARRAY}, a
     * constructor's own {@code [}, or a {@code ,} of one.
     */
    @Test
    void shouldLeaveASubscriptColonInsideAnArrayConstructorAsWritten() {
        PlaceholderPass.PassedSql passed = pass("SELECT ARRAY[a[1:n]] FROM t");

        assertEquals("SELECT ARRAY[a[1:n]] FROM t", passed.text());
        assertTrue(passed.names().isEmpty());
        assertFalse(passed.hasUnwrittenColon());
    }

    /**
     * A placeholder form this pass does not write is reported inside an array
     * constructor as it is outside one, because such a {@code :} writes no
     * slice there.
     */
    @Test
    void shouldReportAColonLeftInsideAnArrayConstructor() {
        PlaceholderPass.PassedSql passed = pass("SELECT id FROM users WHERE id = ANY(ARRAY[:\"x\"])");

        assertEquals("SELECT id FROM users WHERE id = ANY(ARRAY[:\"x\"])", passed.text());
        assertTrue(passed.hasUnwrittenColon());
    }

    /**
     * A space is written before {@code $n} when the character before the
     * {@code :} would continue an identifier, so the keyword before it keeps its
     * own meaning.
     */
    @Test
    void shouldWriteASpaceAfterAWordThatWouldContinue() {
        assertEquals(
            "SELECT CASE WHEN a THEN 1 ELSE $1 END FROM t",
            pass("SELECT CASE WHEN a THEN 1 ELSE:x END FROM t").text()
        );

        assertEquals(
            "SELECT id FROM t WHERE a = $1",
            pass("SELECT id FROM t WHERE a = :x").text()
        );
    }

    /**
     * PostgreSQL counts a token boundary in bytes, so a placeholder after
     * multibyte text is written at the character it stands at and its reported
     * offset is the offset in the passed text.
     */
    @Test
    void shouldWriteAPlaceholderAfterMultibyteText() {
        PlaceholderPass.PassedSql passed = pass(
            "SELECT 'ü€' AS label FROM t WHERE name = :name AND bio = :name"
        );

        assertEquals(
            "SELECT 'ü€' AS label FROM t WHERE name = $1 AND bio = $1",
            passed.text()
        );

        assertEquals(
            List.of(41, 54),
            passed.placeholders().stream()
                .map(PlaceholderPass.WrittenPlaceholder::offset)
                .toList()
        );
    }

    /**
     * Each written placeholder is reported with the source's own spelling of it
     * and with the {@code $n} written for it.
     */
    @Test
    void shouldReportEachWrittenPlaceholderAsTheSourceSpellsIt() {
        PlaceholderPass.PassedSql passed = pass(
            "SELECT * FROM users WHERE name = :page.size AND id = :id"
        );

        assertEquals(
            List.of(":page.size", ":id"),
            passed.placeholders().stream()
                .map(PlaceholderPass.WrittenPlaceholder::written)
                .toList()
        );

        assertEquals(
            List.of("$1", "$2"),
            passed.placeholders().stream()
                .map(PlaceholderPass.WrittenPlaceholder::parameter)
                .toList()
        );
    }

    /** A source of only written placeholders states neither fall-through form. */
    @Test
    void shouldReportNeitherFallThroughFormForWrittenPlaceholders() {
        PlaceholderPass.PassedSql passed = pass(
            "SELECT * FROM users WHERE id = :id AND tags[1:2] = $1"
        );

        assertFalse(passed.hasAnonymousOperator());
        assertFalse(passed.hasUnwrittenColon());
    }

    /**
     * An operator written with a {@code ?}, which is the anonymous placeholder
     * and the JSONB key-existence operators, is reported, and a {@code ?} inside
     * protected text is not an operator at all.
     */
    @Test
    void shouldReportAnOperatorWrittenWithAQuestionMark() {
        assertTrue(pass("SELECT id FROM users LIMIT ?").hasAnonymousOperator());
        assertTrue(pass("SELECT id FROM t WHERE settings ? 'k'").hasAnonymousOperator());
        assertTrue(pass("SELECT id FROM t WHERE settings ?| array['a']").hasAnonymousOperator());

        assertFalse(
            pass("SELECT '?' AS q FROM t -- ? comment").hasAnonymousOperator()
        );
    }

    /**
     * A {@code :} this pass left outside a subscript is reported, which is every
     * other named-placeholder form, while a subscript's own {@code :} is not.
     */
    @Test
    void shouldReportAColonLeftOutsideASubscript() {
        for (
            String sql : List.of(
                "SELECT * FROM users WHERE id = :\"x\"",
                "SELECT * FROM users WHERE id = : x",
                "SELECT * FROM users WHERE id = : a . b",
                "SELECT * FROM users WHERE id = :\"a\".b",
                "SELECT * FROM users WHERE id = :1"
            )
        ) {
            PlaceholderPass.PassedSql passed = pass(sql);

            assertEquals(sql, passed.text());
            assertTrue(passed.hasUnwrittenColon(), sql);
        }

        assertFalse(pass("SELECT a[1:n] FROM t").hasUnwrittenColon());
    }

    private PlaceholderPass.PassedSql pass(String sql) {
        return pass.pass(PARSER, sql);
    }
}
