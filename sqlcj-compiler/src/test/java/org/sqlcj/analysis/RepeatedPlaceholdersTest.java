package org.sqlcj.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.DdlSchemaParser;
import org.sqlcj.sql.SqlParser;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks which repeated expressions with a placeholder are rejected. PostgreSQL
 * rejects each of them, or returns another result, once every use is a
 * parameter of its own, and it runs each accepted one as with one parameter.
 */
class RepeatedPlaceholdersTest {

    private static final SqlParser PARSER = new SqlParser();

    private static final Schema SCHEMA = new DdlSchemaParser().parse(
        new Schema(Schema.PUBLIC_NAMESPACE),
        """
            CREATE TABLE users (id bigint PRIMARY KEY, name text NOT NULL, age integer, created_at timestamptz);
            CREATE TABLE orders (id bigint PRIMARY KEY, user_id bigint, note text);
            CREATE TABLE prices (amount money);
            CREATE TABLE "Tags" ("Id" bigint PRIMARY KEY);
            CREATE TABLE archive (id bigint, name text);
            """
    );

    private final QueryAnalyzer analyzer = new QueryAnalyzer(PARSER);

    @Test
    void shouldAdviseThePositionOfTheItem() {
        assertEquals(
            "date_trunc(:unit::text, created_at) is in GROUP BY and in SELECT, but PostgreSQL reads each use of a"
                + " placeholder as a parameter of its own, so the two are not the same value to it; write the position"
                + " of the SELECT item instead, such as GROUP BY 1",
            rejection(
                "SELECT date_trunc(:unit::text, created_at) AS d, count(*) FROM users"
                    + " GROUP BY date_trunc(:unit::text, created_at)"
            )
        );
    }

    @Test
    void shouldAdviseASubqueryWhereAPositionDoesNotReachTheUse() {
        assertEquals(
            "lower(name || :s::text) is in GROUP BY and in HAVING, but PostgreSQL reads each use of a placeholder as a"
                + " parameter of its own, so the two are not the same value to it; compute it once in a subquery,"
                + " such as FROM (SELECT lower(name || :s::text) AS value ...) AS t, and write its column at each use",
            rejection(
                "SELECT count(*) FROM users GROUP BY lower(name || :s::text)"
                    + " HAVING lower(name || :s::text) <> 'a'"
            )
        );
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT age, lower(name || :s::text) AS v FROM users GROUP BY age, lower(name || :s::text); SELECT; GROUP BY 2",
            "SELECT lower(name || :s::text) AS v FROM users GROUP BY 1 ORDER BY lower(name || :s::text); ORDER BY; ORDER BY 1",
            "SELECT lower(name || :s::text) AS v FROM users GROUP BY lower(name || :s::text) ORDER BY lower(name || :s::text)"
                + "; SELECT; GROUP BY 1 and ORDER BY 1",
            "SELECT DISTINCT lower(name || :s::text) AS v FROM users ORDER BY lower(name || :s::text); ORDER BY; ORDER BY 1",
            "SELECT DISTINCT ON (lower(name || :s::text)) lower(name || :s::text) AS v FROM users ORDER BY lower(name || :s::text)"
                + "; ORDER BY; DISTINCT ON (1) and ORDER BY 1",
            "SELECT DISTINCT ON (v) lower(name || :s::text) AS v FROM users ORDER BY lower(name || :s::text)"
                + "; ORDER BY; DISTINCT ON (1) and ORDER BY 1",
            "SELECT lower(u.name || :s::text) AS v FROM users u GROUP BY lower(name || :s::text); SELECT; GROUP BY 1",
            "SELECT lower(name || :s::text) AS v FROM users GROUP BY ROLLUP (lower(name || :s::text)); SELECT; GROUP BY 1",
            "SELECT name, lower(name || :s::text) AS v FROM users GROUP BY name, ROLLUP (lower(name || :s::text))"
                + "; SELECT; GROUP BY 2",
            "SELECT :s::text AS v, count(*) FROM users GROUP BY ROLLUP (:s::text); SELECT; GROUP BY 1",
            "SELECT (age + :n)::int AS v FROM users GROUP BY (age + :n::int)::int; SELECT; GROUP BY 1"
        }
    )
    void shouldNameTheClauseAndThePositions(String sql, String clause, String positions) {
        String message = rejection(sql);

        assertTrue(message.contains(" and in " + clause + ","), message);
        assertTrue(message.endsWith("such as " + positions), message);
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT lower(name || :s::text) || 'x' AS v FROM users GROUP BY lower(name || :s::text)",
            "SELECT lower(name || :s::text) AS v, lower(name || :s::text) AS w FROM users GROUP BY 1",
            "SELECT *, lower(name || :s::text) AS v FROM users GROUP BY id, name, age, created_at,"
                + " ROLLUP (lower(name || :s::text))",
            "SELECT count(*) FROM users GROUP BY name || :s::text ORDER BY name || :s::text",
            "SELECT row_number() OVER (ORDER BY name || :s::text) AS v FROM users GROUP BY name || :s::text",
            "SELECT row_number() OVER w AS v FROM users GROUP BY name || :s::text WINDOW w AS (ORDER BY name || :s::text)",
            "SELECT grouping(name || :s::text)::int AS v FROM users GROUP BY ROLLUP (name || :s::text)",
            "SELECT grouping(name || :s::text)::int AS v FROM users GROUP BY name, name || :s::text",
            "SELECT count(*) FROM users u GROUP BY lower(u.name), u.name || :s::text ORDER BY u.name || :s::text",
            "SELECT extract(year FROM date_trunc(:s::text, created_at)) AS v FROM users"
                + " GROUP BY date_trunc(:s::text, created_at)",
            "SELECT age, count(*) FROM users GROUP BY ROLLUP (:s::text), age ORDER BY :s::text, age",
            "SELECT :s::text AS v, age FROM users GROUP BY ROLLUP (1), age ORDER BY :s::text, age",
            "SELECT :s::text AS v, age FROM users GROUP BY ROLLUP (:s::text), age ORDER BY :s::text, age",
            "SELECT age, count(*) FROM users GROUP BY GROUPING SETS ((:s::text, age), (age)) ORDER BY :s::text, age LIMIT 3",
            "SELECT rank() OVER (ORDER BY :s::text) AS r FROM users GROUP BY ROLLUP (:s::text)",
            "SELECT 10 * (1 + rank() OVER (ORDER BY age, :s::text DESC)) AS r FROM users GROUP BY ROLLUP (:s::text), age",
            "SELECT count(*) OVER (PARTITION BY :s::text) AS r FROM users GROUP BY ROLLUP (:s::text), age",
            "SELECT rank() OVER w AS r FROM users GROUP BY ROLLUP (:s::text) WINDOW w AS (ORDER BY :s::text)",
            "SELECT count(*) OVER w AS r FROM users GROUP BY ROLLUP (:s::text) WINDOW w AS (PARTITION BY :s::text)",
            "SELECT :s::text AS v, rank() OVER (ORDER BY :s::text) AS r FROM users GROUP BY ROLLUP (1)",
            "SELECT DISTINCT ON (name || :s::text) id FROM users ORDER BY name || :s::text",
            "SELECT string_agg(DISTINCT name || :s::text, ',' ORDER BY name || :s::text) AS v FROM users",
            "SELECT v FROM (SELECT count(*) AS v FROM users GROUP BY name || :s::text ORDER BY name || :s::text) t",
            "SELECT id FROM users WHERE EXISTS (SELECT 1 FROM orders GROUP BY note || :s::text"
                + " HAVING note || :s::text = 'a')",
            "SELECT count(*) AS n FROM users UNION ALL (SELECT count(*) FROM users GROUP BY name || :s::text"
                + " ORDER BY name || :s::text)"
        }
    )
    void shouldAdviseASubquery(String sql) {
        String message = rejection(sql);

        assertTrue(message.contains("; compute it once in a subquery, such as FROM (SELECT "), message);
    }

    /** Each of these is {@code NULL} in the sets that write the value another time. */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        value = {
            "SELECT name || :s::text AS v FROM users GROUP BY GROUPING SETS ((1), (name || :s::text, age)); GROUP BY 1",
            "SELECT name, name || :s::text AS v FROM users"
                + " GROUP BY GROUPING SETS ((name, name || :s::text), (name, name || :s::text, age)); GROUP BY 2",
            "SELECT id, name || :s::text AS v FROM users"
                + " GROUP BY GROUPING SETS ((id, name || :s::text), (id, name || :s::text, age)); GROUP BY 2",
            "SELECT :s::text AS v FROM users GROUP BY GROUPING SETS ((1), (:s::text, age)); GROUP BY 1",
            "SELECT name || :s::text AS v FROM users GROUP BY CUBE (1), ROLLUP (name || :s::text); GROUP BY 1",
            "SELECT count(*) FROM users GROUP BY GROUPING SETS ((name, name || :s::text), (name, name || :s::text, age))"
                + " ORDER BY name || :s::text; FROM (SELECT name || :s::text AS value ...) AS t"
        }
    )
    void shouldRejectAValueThatTheSetsWriteSeveralTimes(String sql, String remedy) {
        assertTrue(rejection(sql).contains("such as " + remedy), rejection(sql));
    }

    /** A resolved item that is no covering column does not count as an unknown one. */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        value = {
            "SELECT u.*, u.name || :s::text AS v FROM users u GROUP BY u.age, u.name || :s::text; FROM (SELECT",
            "SELECT u.name || :s::text AS v FROM users u GROUP BY lower(u.name), u.name || :s::text; GROUP BY 1",
            "SELECT u.*, u.name || :s::text AS v FROM users u GROUP BY ROLLUP (1), u.name || :s::text; FROM (SELECT"
        }
    )
    void shouldRejectAValueThatNoGroupedItemMayCover(String sql, String remedy) {
        assertTrue(rejection(sql).contains("such as " + remedy), rejection(sql));
    }

    /** PostgreSQL reads the merged column as that of the other table, or of none. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "FROM orders o JOIN users u USING (id) GROUP BY id",
            "FROM orders o LEFT JOIN users u USING (id) GROUP BY id",
            "FROM users u RIGHT JOIN orders o USING (id) GROUP BY id",
            "FROM users u FULL JOIN orders o USING (id) GROUP BY id",
            "FROM users u JOIN orders o USING (id) GROUP BY o.id",
            "FROM orders o NATURAL JOIN (SELECT id FROM orders) p JOIN users u USING (id) GROUP BY id"
        }
    )
    void shouldRejectAValueThatAMergedColumnDoesNotCover(String clauses) {
        assertTrue(
            rejection("SELECT u.name || :s::text AS v " + clauses + ", u.name || :s::text")
                .endsWith("such as GROUP BY 1")
        );
    }

    @Test
    void shouldRejectTheSelectOfAnInsert() {
        String sql = "INSERT INTO orders (id, note) SELECT max(id), name || :s::text FROM users GROUP BY name || :s::text";

        assertTrue(
            assertThrows(UnsupportedOperationException.class, () -> analyze(sql, QueryType.EXEC))
                .getMessage()
                .endsWith("such as GROUP BY 2")
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT lower(name || :s::text) AS v, count(*) FROM users GROUP BY 1 ORDER BY 1",
            "SELECT lower(name || :s::text) AS v, count(*) FROM users GROUP BY v ORDER BY v",
            "SELECT name, name || :s::text AS v FROM users GROUP BY name, name || :s::text",
            "SELECT id, name || :s::text AS v FROM users GROUP BY id, name || :s::text",
            "SELECT u.name || :s::text AS v FROM users u JOIN orders o USING (id) GROUP BY id, u.name || :s::text",
            "SELECT u.name || :s::text AS v FROM users u LEFT JOIN orders o USING (id) GROUP BY id, u.name || :s::text",
            "SELECT u.name || :s::text AS v FROM orders o RIGHT JOIN users u USING (id) GROUP BY id, u.name || :s::text",
            "SELECT u.name || :s::text AS v FROM orders o JOIN users u USING (id) GROUP BY u.id, u.name || :s::text",
            "SELECT o.note || :s::text AS v FROM orders o NATURAL JOIN (SELECT id FROM users) u"
                + " GROUP BY id, o.note || :s::text",
            "SELECT u.*, u.name || :s::text AS v FROM users u GROUP BY 1, u.name || :s::text",
            "SELECT u.name || :s::text AS v, u.* FROM users u GROUP BY 2, u.name || :s::text",
            "SELECT a.*, a.name || :s::text AS v FROM archive a GROUP BY 1, 2, a.name || :s::text",
            "SELECT u.name || :s::text AS v FROM users u JOIN orders o USING (id) AS j GROUP BY j.id, u.name || :s::text",
            "SELECT u.name || :s::text AS v FROM users u JOIN \"Tags\" t ON t.\"Id\" = u.id GROUP BY id, u.name || :s::text",
            "SELECT count(*) FROM prices p JOIN prices q USING (amount) GROUP BY amount, amount * :n::int"
                + " ORDER BY amount * :n::int",
            "SELECT id + :n::bigint AS v FROM orders o FULL JOIN users u USING (id) GROUP BY id, id + :n::bigint",
            "SELECT name || :s::text AS v FROM users GROUP BY GROUPING SETS ((1), (1, age))",
            "SELECT name, name || :s::text AS v FROM users GROUP BY GROUPING SETS ((1, 2), (1, 2, age))",
            "SELECT name, name || :s::text AS v FROM users GROUP BY name, name || :s::text, name || :s::text",
            "SELECT name, name || :s::text AS v FROM users GROUP BY name, 2, ROLLUP (name || :s::text)",
            "SELECT count(*) FROM users GROUP BY GROUPING SETS ((name, name || :s::text), (name, name || :s::text, age))"
                + " HAVING name || :s::text <> 'a'",
            "SELECT :s::text AS v FROM users GROUP BY GROUPING SETS ((:s::text), (:s::text, age))",
            "SELECT :s::text AS v, count(*) FROM users GROUP BY :s::text",
            "SELECT :s::text || 'x' AS v, count(*) FROM users GROUP BY ROLLUP (:s::text)",
            "SELECT count(*) FROM users GROUP BY ROLLUP (:s::text) HAVING :s::text <> 'a'",
            "SELECT :s::text AS v, age FROM users GROUP BY ROLLUP (1), age ORDER BY 1, age",
            "SELECT :s::text AS v, age FROM users GROUP BY ROLLUP (1), age ORDER BY v, age",
            "SELECT rank() OVER (ORDER BY :s::text) AS r FROM users GROUP BY :s::text ORDER BY :s::text",
            "SELECT age, rank() OVER (PARTITION BY :s::text ORDER BY :s::text) AS r FROM users"
                + " GROUP BY GROUPING SETS ((:s::text), (:s::text, age)) ORDER BY :s::text",
            "SELECT rank() OVER (ORDER BY lower(:s::text)) AS r FROM users GROUP BY ROLLUP (:s::text)",
            "SELECT max(name || :s::text) AS v, count(name || :s::text) AS n FROM users GROUP BY name || :s::text",
            "SELECT jsonb_agg(name || :s::text) AS v FROM users GROUP BY name || :s::text",
            "SELECT json_arrayagg(name || :s::text)::json AS v FROM users GROUP BY name || :s::text",
            "SELECT initcap(name || :s::text)::text AS v FROM users GROUP BY name || :s::text",
            "SELECT count(*) FROM users u GROUP BY u.age"
                + " HAVING (SELECT max(o.note || :s::text) FROM orders o GROUP BY o.id) = :s",
            "SELECT id FROM users u WHERE EXISTS (SELECT 1 FROM orders GROUP BY u.name || :s::text"
                + " HAVING u.name || :s::text = 'a')",
            "SELECT lower(name || :s::text) AS v FROM users GROUP BY lower(name || :t::text), lower(name || :s::text), name",
            "SELECT DISTINCT lower(name || :s::text) AS v FROM users ORDER BY 1",
            "SELECT DISTINCT ON (name || :s::text) id, name || :s::text AS v FROM users",
            "SELECT DISTINCT ON (1) name || :s::text AS v FROM users ORDER BY 1, name || :s::text",
            "SELECT DISTINCT ON (id) id FROM users ORDER BY id, name || :s::text",
            "SELECT name || :s::text AS v FROM users WHERE name || :s::text <> 'a' ORDER BY name || :s::text"
        }
    )
    void shouldAcceptWhatPostgresRunsAsWithOneParameter(String sql) {
        assertDoesNotThrow(() -> analyze(sql));
    }

    /** Another error of the same query is reported as before. */
    @Test
    void shouldKeepTheMessageOfAnotherError() {
        assertTrue(
            rejection(
                "SELECT initcap(name || :s::text) AS a, name || :s::text AS v FROM users GROUP BY name || :s::text"
            )
                .startsWith("Cannot infer the type of initcap(name || :s::text) in SELECT")
        );
    }

    private String rejection(String sql) {
        return assertThrows(UnsupportedOperationException.class, () -> analyze(sql)).getMessage();
    }

    private void analyze(String sql) {
        analyze(sql, QueryType.MANY);
    }

    private void analyze(String sql, QueryType type) {
        analyzer.analyze(new Query("Read", type, sql), PARSER.parse(sql), SCHEMA);
    }
}
