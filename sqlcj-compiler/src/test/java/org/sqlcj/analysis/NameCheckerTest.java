package org.sqlcj.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryType;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.DdlSchemaParser;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.SqlParser;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks the names of a statement apart from the typed analysis, which does not
 * support every form a valid name stands in. PostgreSQL 16 accepts and rejects
 * the statements here as the tests do, except for the old and new rows of a
 * RETURNING, which PostgreSQL 18 has, and for the names the check leaves to the
 * database: a constraint, and a schema qualifier in another letter case.
 */
class NameCheckerTest {

    private static final SqlParser PARSER = new SqlParser();

    private static final Schema SCHEMA = new DdlSchemaParser().parse(
        new Schema(Schema.PUBLIC_NAMESPACE),
        """
            CREATE TABLE users (id bigserial PRIMARY KEY, name text, email varchar(40), tags text[], score integer);
            CREATE TABLE orders (id bigint, user_id bigint, total numeric, note text);
            CREATE TABLE teams (id bigint, name text, title text);
            CREATE SEQUENCE ticket_numbers;
            SELECT 1 AS kept INTO snapshots;
            CREATE VIEW named AS SELECT id, upper(name) FROM users;
            CREATE VIEW listed (ident, label) AS SELECT id, name FROM users;
            CREATE VIEW first_name AS SELECT id, name FROM users;
            ALTER VIEW first_name RENAME TO renamed;
            CREATE VIEW recolumned AS SELECT id, name FROM users;
            ALTER VIEW recolumned RENAME COLUMN name TO label;
            CREATE VIEW over_recolumned AS SELECT * FROM recolumned;
            CREATE MATERIALIZED VIEW totals AS SELECT user_id, sum(total) AS total FROM orders GROUP BY user_id;
            CREATE RECURSIVE VIEW numbers (n) AS SELECT 1 UNION ALL SELECT n + 1 FROM numbers WHERE n < 5;
            CREATE FUNCTION full_name(u users) RETURNS text LANGUAGE sql AS 'SELECT u.name';
            CREATE FUNCTION old_label(u users) RETURNS text LANGUAGE sql AS 'SELECT u.name';
            ALTER FUNCTION old_label(users) RENAME TO new_label;
            """
    );

    /** Names declared with and without delimiters, which PostgreSQL stores differently. */
    private static final Schema CASED = new DdlSchemaParser().parse(
        new Schema(Schema.PUBLIC_NAMESPACE),
        """
            CREATE TABLE users (id bigserial, name text);
            CREATE TABLE Teams (Id bigint, Title text);
            CREATE TABLE "User" (id bigint, "Name" text, "first name" text, "a""b" text, "user" text);
            CREATE TABLE "Ticket" ("No" bigserial);
            CREATE VIEW "Active" AS SELECT "Name" FROM "User";
            CREATE VIEW listed ("Label") AS SELECT name FROM users;
            CREATE FUNCTION "Shout"(u users) RETURNS text LANGUAGE sql AS 'SELECT u.name';
            """
    );

    private final QueryAnalyzer analyzer = new QueryAnalyzer(PARSER);

    /**
     * Every misspelled read recorded as the gap this check closes is rejected
     * with its name, its sources, and the closest name, whatever its clause.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT * FROM users ORDER BY nmae"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT count(*)::bigint AS n FROM users GROUP BY nmae"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT count(*) AS n FROM users HAVING max(nmae) > 'a'"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT DISTINCT ON (nmae) * FROM users"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT * FROM users WHERE nmae = 'Ada'"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT * FROM users WHERE lower(nmae) = :n::text"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT * FROM users WHERE lower(nmae) = :n"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT * FROM users u WHERE x.name = 'Ada'"
                + "|Unknown source qualifier in query: x; the sources are u",
            "SELECT usrs.name FROM users, orders|Unknown source qualifier in query: usrs;"
                + " the sources are users, orders. Did you mean 'users'?",
            "SELECT concat(nmae, 'x')::text AS label FROM users"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT sum(totl)::numeric AS s FROM orders"
                + "|Column not found in sources orders: totl. Did you mean 'total'?",
            "SELECT id, (row_number() OVER (ORDER BY nmae))::bigint AS n FROM users"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT * FROM users ORDER BY (SELECT max(total) FROM ordres)"
                + "|Table not found in schema: ordres. Did you mean 'orders'?",
            "SELECT id FROM users WHERE id IN (SELECT user_id FROM orders WHERE totl > 1)"
                + "|Column not found in sources orders, users: totl. Did you mean 'total'?",
            "SELECT id FROM orders UNION ALL SELECT id FROM users WHERE nmae = 'x'"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "WITH a AS (SELECT id FROM users ORDER BY nmae) SELECT id FROM a"
                + "|Column not found in sources users: nmae. Did you mean 'name'?"
        }
    )
    void shouldRejectAMisspelledNameInAnyClause(String sql, String message) {
        ParsedSql parsed = PARSER.parse(sql);
        Query query = new Query("Read", QueryType.MANY, sql);

        assertEquals(
            message,
            assertThrows(
                IllegalArgumentException.class,
                () -> analyzer.analyze(query, parsed, SCHEMA)
            ).getMessage()
        );
    }

    /**
     * An unqualified name reads the innermost level that has it, then a source as a
     * whole row, and a qualified one the innermost source of that name.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT u FROM users u ORDER BY u",
            "SELECT count(u) FROM users u",
            "SELECT id FROM users WHERE EXISTS (SELECT 1 FROM orders WHERE user_id ="
                + " users.id AND score > 1)",
            "SELECT u.id FROM users u WHERE EXISTS (SELECT total FROM orders u WHERE u.total > 1)",
            "SELECT ctid, users.xmin FROM users",
            "SELECT public.users.id FROM users",
            "SELECT u.ctid, n FROM users u(n)",
            "SELECT USERS.ID FROM Users",
            "SELECT (SELECT u.id) FROM users u",
            "SELECT count(*), count(u.*) FROM users u"
        }
    )
    void shouldResolveNamesInnermostLevelFirst(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users, orders"
                + "|Ambiguous column reference 'id' in sources: users, orders",
            "SELECT id FROM users u WHERE EXISTS (SELECT 1 FROM orders u WHERE u.score > 1)"
                + "|Column not found in table orders: score",
            "SELECT id FROM users WHERE EXISTS (SELECT 1 FROM orders WHERE scoer > 1)"
                + "|Column not found in sources orders, users: scoer. Did you mean 'score'?",
            "SELECT x.users.id FROM users|Unknown source qualifier in query: x.users; the"
                + " sources are users. Did you mean 'users'?",
            "SELECT public.u.id FROM users u"
                + "|Unknown source qualifier in query: public.u; the sources are u",
            "SELECT users.id FROM users u"
                + "|Unknown source qualifier in query: users; the sources are u",
            "SELECT ctid FROM users, orders"
                + "|Ambiguous column reference 'ctid' in sources: users, orders",
            "SELECT count(x.*) FROM users u"
                + "|Unknown source qualifier in query: x; the sources are u",
            "SELECT (SELECT nmae)"
                + "|Column not found: nmae",
            "SELECT x.id"
                + "|Unknown source qualifier in query: x",
            "SELECT name FROM users u(name, name)"
                + "|Ambiguous column reference 'name' in sources: u",
            "SELECT id FROM users, users"
                + "|Duplicate source name in query: users"
        }
    )
    void shouldRejectANameNoLevelResolves(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A join hides its sides' unqualified columns behind one joined list, its
     * condition reads its own sides alone, and an alias on it hides their names.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id, name, total FROM users JOIN orders USING (id)",
            "SELECT u.id, o.id, id FROM users u JOIN orders o USING (id)",
            "SELECT users.ctid FROM users JOIN orders ON true",
            "SELECT j.score, j.total FROM (users u JOIN orders o USING (id)) AS j",
            "SELECT j.id, u.name, o.total FROM users u JOIN orders o USING (id) AS j",
            "SELECT id FROM users NATURAL JOIN orders",
            "SELECT k.x FROM (users u CROSS JOIN orders o) AS k(x)",
            "SELECT 1 FROM users u JOIN (orders o JOIN teams t ON t.id = o.id) ON u.id = t.id",
            "SELECT o.id FROM orders o WHERE EXISTS (SELECT 1 FROM users u JOIN teams t ON"
                + " t.id = o.user_id)",
            "SELECT j FROM users u JOIN orders o USING (id) AS j"
        }
    )
    void shouldScopeAJoin(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT ctid FROM users JOIN orders ON true"
                + "|Column not found in sources users, orders: ctid. Did you mean 'id'?",
            "SELECT id FROM users JOIN orders ON true"
                + "|Ambiguous column reference 'id' in sources: users, orders",
            "SELECT u.id FROM (users u JOIN orders o USING (id)) AS j"
                + "|Unknown source qualifier in query: u; the sources are j",
            "SELECT j.name FROM users u JOIN orders o USING (id) AS j"
                + "|Column not found in table j: name",
            "SELECT u.id FROM users u, orders o JOIN teams t ON t.id = u.id"
                + "|Unknown source qualifier in query: u; the sources are o, t",
            "SELECT 1 FROM users JOIN orders USING (total)"
                + "|USING column total does not exist in the left side of the join.",
            "SELECT 1 FROM users JOIN orders USING (score)"
                + "|USING column score does not exist in the right side of the join.",
            "SELECT 1 FROM (users u JOIN orders o ON true) JOIN teams USING (id)"
                + "|Join column id appears more than once in the left side of the join.",
            "SELECT 1 FROM teams NATURAL JOIN (users u JOIN orders o ON true)"
                + "|Join column id appears more than once in the right side of the join.",
            "SELECT id FROM users u JOIN orders o USING (id) JOIN teams t ON true"
                + "|Ambiguous column reference 'id' in sources: u JOIN o JOIN t, t"
        }
    )
    void shouldRejectANameAJoinDoesNotExpose(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A LATERAL subquery and every function source read the items before them and
     * the left side of their join. Any other subquery reads only the levels outside.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT l.n FROM users u, LATERAL (SELECT u.name AS n) l",
            "SELECT l.n FROM users u LEFT JOIN LATERAL (SELECT u.name AS n) l ON true",
            "SELECT tag FROM users u, unnest(u.tags) AS t(tag)",
            "SELECT tag FROM users, unnest(tags) AS tag",
            "SELECT (SELECT x.id FROM (SELECT u.id) x) FROM users u",
            "SELECT (SELECT count(*) FROM orders TABLESAMPLE system (u.score)) FROM users u",
            "SELECT 1 FROM teams t RIGHT JOIN (users u JOIN LATERAL (SELECT u.score) l ON true) ON true",
            "SELECT 1 FROM (users u RIGHT JOIN teams t ON true) JOIN LATERAL (SELECT u.score) l ON true",
            "SELECT (SELECT 1 FROM teams t RIGHT JOIN LATERAL (SELECT u.score) l ON true) FROM users u"
        }
    )
    void shouldScopeALateralSource(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT 1 FROM users u, (SELECT u.name) l"
                + "|Unknown source qualifier in query: u",
            "SELECT 1 FROM users u RIGHT JOIN LATERAL (SELECT u.name) l ON true"
                + "|Unknown source qualifier in query: u",
            "SELECT 1 FROM users u FULL JOIN unnest(u.tags) AS t(tag) ON true"
                + "|Unknown source qualifier in query: u",
            "SELECT 1 FROM users u, orders TABLESAMPLE system (u.score)"
                + "|Unknown source qualifier in query: u",
            "SELECT 1 FROM users u, LATERAL (SELECT u.nmae) l"
                + "|Column not found in table users: nmae. Did you mean 'name'?",
            "SELECT 1 FROM unnest(u.tags) AS t(tag), users u"
                + "|Unknown source qualifier in query: u"
        }
    )
    void shouldRejectASiblingASourceDoesNotSee(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A LATERAL item sees the target of a write and the left side of a RIGHT or
     * FULL join and may not read them. A name such a source has is ambiguous with
     * another match, and otherwise unknown, whatever the levels outside have.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT id AS x) l"
                + "|Ambiguous column reference 'id' in sources: o, users",
            "SELECT 1 FROM orders o, users u RIGHT JOIN LATERAL (SELECT id AS x) l ON true"
                + "|Ambiguous column reference 'id' in sources: o, u",
            "DELETE FROM users USING orders o, generate_series(1, id) n"
                + "|Ambiguous column reference 'id' in sources: o, users",
            "UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT score AS x) l"
                + "|Column not found in sources o: score",
            "UPDATE users SET name = 'a' FROM audit.log g, LATERAL (SELECT score AS x) l"
                + "|Column not found in sources g: score",
            "UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT users.id AS x) l"
                + "|Unknown source qualifier in query: users; the sources are o",
            "SELECT (SELECT 1 FROM users u FULL JOIN unnest(tags) AS t(tag) ON true) FROM users v"
                + "|Column not found in sources v: tags",
            "SELECT (SELECT 1 FROM orders u RIGHT JOIN LATERAL (SELECT u.name AS x) l ON true)"
                + " FROM users u"
                + "|Unknown source qualifier in query: u",
            "SELECT (SELECT 1 FROM orders u RIGHT JOIN LATERAL (SELECT u AS x) l ON true)"
                + " FROM users u"
                + "|Column not found: u"
        }
    )
    void shouldRejectANameALateralSourceMayNotRead(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A WITH name shadows a table, an item reads the items before it, and a
     * recursive item reads itself with its first branch's columns.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "WITH users AS (SELECT total FROM orders) SELECT total FROM users",
            "WITH a (x) AS (SELECT id FROM users), b AS (SELECT x FROM a) SELECT x FROM b",
            "WITH RECURSIVE t AS (SELECT id AS n FROM users UNION ALL SELECT n + 1 FROM t"
                + " WHERE n < 3) SELECT n FROM t",
            "WITH RECURSIVE a AS (SELECT x FROM b), b AS (SELECT 1 AS x) SELECT x FROM a",
            "SELECT (WITH x AS (SELECT u.id) SELECT id FROM x) FROM users u",
            "WITH a AS (SELECT id FROM users) SELECT (WITH b AS (SELECT id FROM a) SELECT"
                + " max(id) FROM b)"
        }
    )
    void shouldResolveAWithName(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "WITH users AS (SELECT total FROM orders) SELECT name FROM users"
                + "|Column not found in sources users: name",
            "WITH a AS (SELECT x FROM b), b AS (SELECT 1 AS x) SELECT x FROM a"
                + "|Table not found in schema: b",
            "WITH recent AS (SELECT id FROM users) SELECT id FROM recnt"
                + "|Table not found in schema: recnt. Did you mean 'recent'?",
            "WITH RECURSIVE t AS (SELECT id AS n FROM users UNION ALL SELECT m + 1 FROM t"
                + " WHERE n < 3) SELECT n FROM t|Column not found in sources t: m",
            "WITH a AS (SELECT nmae FROM users) SELECT 1"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "WITH a AS (SELECT id FROM users) SELECT ctid FROM a"
                + "|Column not found in sources a: ctid. Did you mean 'id'?"
        }
    )
    void shouldRejectANameAWithListDoesNotExpose(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * ORDER BY and DISTINCT ON read a bare name as a result column first and as a
     * source column next, and an expression never reads a result alias.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT lower(name) AS label FROM users ORDER BY label",
            "SELECT lower(name) AS label FROM users ORDER BY name",
            "SELECT DISTINCT ON (label) lower(name) AS label FROM users",
            "SELECT id FROM users u ORDER BY (SELECT max(total) FROM orders WHERE user_id = u.id)",
            "SELECT id AS k FROM users LIMIT (SELECT count(*) FROM orders) OFFSET (SELECT 1)",
            "VALUES (1, 2), (3, 4) ORDER BY column2"
        }
    )
    void shouldResolveAResultName(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "SELECT lower(name) AS label FROM users ORDER BY label = 'x'"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label FROM users WHERE label = 'x'"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label FROM users GROUP BY 1 HAVING label = 'x'"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label, count(*) OVER (ORDER BY label) FROM users"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label, count(*) OVER w FROM users WINDOW w AS (PARTITION"
                + " BY label)|Column not found in sources users: label",
            "SELECT lower(name) AS label, count(*) FILTER (WHERE label = 'x') FROM users"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label, string_agg(name, ',' ORDER BY label) FROM users"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label FROM users ORDER BY labl"
                + "|Column not found in sources users: labl. Did you mean 'label'?",
            "SELECT DISTINCT ON (labl) lower(name) AS label FROM users"
                + "|Column not found in sources users: labl. Did you mean 'label'?",
            "SELECT id FROM users LIMIT (SELECT max(totl) FROM orders)"
                + "|Column not found in sources orders, users: totl. Did you mean 'total'?",
            "SELECT id FROM users OFFSET (SELECT max(totl) FROM orders)"
                + "|Column not found in sources orders, users: totl. Did you mean 'total'?",
            "VALUES (1, 2), (3, 4) ORDER BY column3"
                + "|Column not found in sources \"*VALUES*\": column3. Did you mean 'column1'?",
            "VALUES (nmae)"
                + "|Column not found: nmae"
        }
    )
    void shouldRejectAResultAliasInsideAnExpression(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * GROUP BY reads a bare name as a source column of its own level first, then as
     * a result column, and then as an outer one, inside grouping sets and lists too.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT lower(name) AS label FROM users GROUP BY label",
            "SELECT lower(name) AS label, count(*) FROM users GROUP BY GROUPING SETS ((label), ())",
            "SELECT lower(name) AS label, count(*) FROM users GROUP BY ROLLUP (label, id)",
            "SELECT lower(name) AS label FROM users GROUP BY (label, id)",
            "SELECT upper(name) AS id, id AS id FROM users GROUP BY id, name",
            "SELECT (SELECT count(*) FROM orders GROUP BY score) FROM users"
        }
    )
    void shouldResolveAGroupingName(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT count(*) FROM users GROUP BY ROLLUP (nmae)"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "SELECT lower(name) AS label FROM users GROUP BY label = 'x'"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label FROM users GROUP BY ROW(label, id)"
                + "|Column not found in sources users: label",
            "SELECT lower(name) AS label, count(*) FROM users GROUP BY (labl, id)"
                + "|Column not found in sources users: labl. Did you mean 'label'?",
            "SELECT u.id AS k, o.id AS k FROM users u, orders o GROUP BY k"
                + "|Ambiguous column reference 'k' in the result columns",
            "SELECT 1 FROM users, orders GROUP BY id"
                + "|Ambiguous column reference 'id' in sources: users, orders"
        }
    )
    void shouldRejectAnUnknownGroupingName(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * The ORDER BY of a set operation reads its result columns alone, and its LIMIT
     * reads the levels outside.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id AS k FROM users UNION SELECT id FROM orders ORDER BY k",
            "SELECT id FROM users UNION SELECT id FROM orders ORDER BY 1",
            "SELECT upper(name) FROM users UNION SELECT note FROM orders ORDER BY upper",
            "SELECT (SELECT id FROM users UNION SELECT id FROM orders LIMIT u.score) FROM users u"
        }
    )
    void shouldOrderASetOperation(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id AS k FROM users UNION SELECT id FROM orders ORDER BY id"
                + "|ORDER BY id must name a result column of the set operation, such as ORDER BY k.",
            "SELECT id FROM users UNION SELECT id FROM orders ORDER BY users.id|ORDER BY"
                + " users.id must name a result column of the set operation, such as ORDER BY id.",
            "SELECT id FROM users UNION SELECT id FROM orders ORDER BY nmae + 1"
                + "|Column not found: nmae",
            "SELECT 1 UNION SELECT 2 ORDER BY nmae|ORDER BY nmae must name a result column"
                + " of the set operation, such as ORDER BY 1.",
            "SELECT id, score AS id FROM users UNION SELECT id, id FROM orders ORDER BY id"
                + "|Ambiguous column reference 'id' in the result columns",
            "SELECT id FROM users UNION SELECT user_id FROM orders WHERE nmae = 'x'"
                + "|Column not found in sources orders: nmae. Did you mean 'note'?"
        }
    )
    void shouldRejectAnOrderingOutsideASetOperationsResult(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * FOR UPDATE OF names a source of its own level, one inside a join alias too.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT u.id FROM users u FOR UPDATE OF u",
            "SELECT 1 FROM (users u JOIN orders o ON true) AS j FOR UPDATE OF u"
        }
    )
    void shouldLockASource(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users u FOR UPDATE OF x"
                + "|Unknown source qualifier in query: x; the sources are u",
            "SELECT id FROM users u FOR UPDATE OF users"
                + "|Unknown source qualifier in query: users; the sources are u",
            "SELECT 1 FOR UPDATE OF x"
                + "|Unknown source qualifier in query: x"
        }
    )
    void shouldRejectALockOfAnUnknownSource(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A result column without an alias has the name PostgreSQL gives it.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT upper(name) FROM users ORDER BY upper",
            "SELECT count(*) FROM users ORDER BY count",
            "SELECT CASE WHEN score > 1 THEN 1 END FROM users ORDER BY \"case\"",
            "SELECT CASE WHEN true THEN 1 ELSE max(score) END FROM users ORDER BY max",
            "SELECT ARRAY[id] FROM users ORDER BY \"array\"",
            "SELECT EXISTS (SELECT 1) FROM users ORDER BY \"exists\"",
            "SELECT s.id FROM (SELECT id::text FROM users) s",
            "SELECT s.int4 FROM (SELECT 1::int4) s",
            "SELECT s.tags FROM (SELECT tags[1] FROM users) s",
            "SELECT s.\"?column?\" FROM (SELECT 1 + 1) s",
            "SELECT s.coalesce, s.greatest, s.nullif FROM (SELECT coalesce(1, 2),"
                + " greatest(1, 2), nullif(1, 2)) s",
            "SELECT s.current_date FROM (SELECT current_date) s",
            "SELECT s.id FROM (SELECT (SELECT id FROM orders LIMIT 1)) s",
            "SELECT s.\"row\" FROM (SELECT ROW(1, 2)) s",
            "SELECT s.xmlelement, s.xmlserialize FROM (SELECT xmlelement(name a),"
                + " xmlserialize(content '<a/>' AS text)) s",
            "SELECT s.json_object, s.json_array, s.\"?column?\" FROM (SELECT json_object('a': 1),"
                + " json_array(1), '1' IS JSON) s",
            "SELECT s.json_objectagg, s.json_arrayagg FROM (SELECT json_objectagg('a': 1),"
                + " json_arrayagg(1)) s"
        }
    )
    void shouldNameAnUnaliasedResult(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT upper(name) FROM users ORDER BY uper"
                + "|Column not found in sources users: uper. Did you mean 'upper'?",
            "SELECT s.int8 FROM (SELECT 1::int4) s"
                + "|Column not found in table s: int8. Did you mean 'int4'?",
            "SELECT s.text FROM (SELECT id::text FROM users) s"
                + "|Column not found in table s: text",
            "SELECT s.total FROM (SELECT (SELECT id FROM orders LIMIT 1)) s"
                + "|Column not found in table s: total",
            "SELECT s.element FROM (SELECT xmlelement(name a)) s"
                + "|Column not found in table s: element"
        }
    )
    void shouldRejectAnotherNameOfAnUnaliasedResult(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * Two result columns of one name are ambiguous only where they certainly differ.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT *, name FROM users ORDER BY name",
            "SELECT id, u.id FROM users u JOIN orders o USING (id) ORDER BY id",
            "SELECT name, name::text AS name FROM users ORDER BY name",
            "SELECT name, text(name) AS name FROM users ORDER BY name",
            "SELECT lower(name) AS n, lower(name) AS n FROM users ORDER BY n"
        }
    )
    void shouldOrderByARepeatedResultName(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT u.id, o.id FROM users u, orders o ORDER BY id"
                + "|Ambiguous column reference 'id' in the result columns",
            "SELECT * FROM users u JOIN orders o ON true ORDER BY id"
                + "|Ambiguous column reference 'id' in the result columns",
            "SELECT name, lower(name) AS name FROM users ORDER BY name"
                + "|Ambiguous column reference 'name' in the result columns",
            "SELECT DISTINCT ON (id) u.id, o.id FROM users u, orders o"
                + "|Ambiguous column reference 'id' in the result columns"
        }
    )
    void shouldRejectAnAmbiguousResultName(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A view has the result names of its query, or of its own list.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id, upper FROM named",
            "SELECT ident, label FROM listed",
            "SELECT n FROM numbers",
            "SELECT ctid, total FROM totals"
        }
    )
    void shouldResolveAView(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT name FROM named"
                + "|Column not found in sources named: name",
            "SELECT listed.id FROM listed"
                + "|Column not found in table listed: id",
            "SELECT m FROM numbers"
                + "|Column not found in sources numbers: m",
            "SELECT ctid FROM listed"
                + "|Column not found in sources listed: ctid",
            "SELECT id FROM users ORDER BY (SELECT max(totl) FROM totals)"
                + "|Column not found in sources totals, users: totl. Did you mean 'total'?"
        }
    )
    void shouldRejectAColumnAViewDoesNotHave(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A source whose columns sqlcj does not know answers every column, and its own
     * name is still checked.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT last_value FROM ticket_numbers",
            "SELECT last_value, users_id_seq.is_called FROM users_id_seq",
            "SELECT kept FROM snapshots",
            "SELECT name FROM renamed",
            "SELECT label FROM recolumned",
            "SELECT label FROM over_recolumned",
            "SELECT relname, pg_catalog.pg_class.relkind FROM pg_class",
            "SELECT line FROM audit.log",
            "SELECT audit.log.line FROM audit.log",
            "SELECT 1 FROM users, audit.users",
            "SELECT key, e.value FROM jsonb_each('{}') e",
            "SELECT a FROM xmltable('/a' PASSING '<a/>' COLUMNS a text PATH '.')",
            "SELECT t.name FROM unnest(ARRAY(SELECT u FROM users u)) AS t",
            "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3)"
                + " SEARCH DEPTH FIRST BY n SET o SELECT n, o FROM t",
            "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3)"
                + " CYCLE n SET c USING p SELECT n, c, p FROM t",
            "WITH gone AS (DELETE FROM orders RETURNING id AS k) SELECT k FROM gone",
            "SELECT id FROM users WHERE EXISTS (SELECT last_value FROM ticket_numbers WHERE"
                + " is_called)"
        }
    )
    void shouldReadASourceWithUnknownColumns(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT x.last_value FROM ticket_numbers t"
                + "|Unknown source qualifier in query: x; the sources are t",
            "SELECT x.line FROM audit.log"
                + "|Unknown source qualifier in query: x; the sources are log",
            "SELECT id FROM ticket_number"
                + "|Table not found in schema: ticket_number",
            "SELECT x.key FROM jsonb_each('{}') e"
                + "|Unknown source qualifier in query: x; the sources are e"
        }
    )
    void shouldCheckTheNameOfASourceWithUnknownColumns(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * The columns of the functions sqlcj reads as a source are known. The row of
     * one that returns one value is that value, so a qualified name that is no
     * column may be any function or cast PostgreSQL has for it.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT n FROM generate_series(1, 2) n",
            "SELECT generate_series FROM generate_series(1, 2)",
            "SELECT e.value FROM jsonb_array_elements('[1]') e",
            "SELECT value FROM jsonb_array_elements_text('[1]') AS e",
            "SELECT a, b FROM unnest(ARRAY[1], ARRAY[2]) AS t(a, b)",
            "SELECT n, ordinality FROM generate_series(1, 2) WITH ORDINALITY AS n",
            "SELECT n.sqrt, n.int8, n.sum FROM generate_series(1, 2) n GROUP BY n",
            "SELECT id FROM users u, unnest(u.tags) AS t(tag) ORDER BY t.length, t.reverse",
            "SELECT e.jsonb_typeof FROM jsonb_array_elements('[1]') e"
        }
    )
    void shouldReadAKnownFunctionSource(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT m FROM generate_series(1, 2) n"
                + "|Column not found in sources n: m",
            "SELECT vlue FROM jsonb_array_elements('[1]') e"
                + "|Column not found in sources e: vlue. Did you mean 'value'?",
            "SELECT x.value FROM jsonb_array_elements('[1]') e"
                + "|Unknown source qualifier in query: x; the sources are e",
            "SELECT e.vlue FROM jsonb_array_elements('[1]') WITH ORDINALITY AS e"
                + "|Column not found in table e: vlue. Did you mean 'value'?",
            "SELECT x FROM unnest('{a}'::text[]) AS t(tag)"
                + "|Column not found in sources t: x",
            "SELECT unnest FROM unnest(ARRAY[1], ARRAY[2]) AS t"
                + "|Ambiguous column reference 'unnest' in sources: t"
        }
    )
    void shouldRejectAColumnAFunctionSourceDoesNotReturn(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * PostgreSQL calls a function that takes a row where it finds no column.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT u.full_name, u.new_label FROM users u",
            "SELECT u.to_jsonb, u.row_to_json FROM users u",
            "SELECT u.count FROM users u",
            "SELECT s.to_json FROM (SELECT 1 AS a) s"
        }
    )
    void shouldReadAFunctionAsAColumn(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT u.ful_name FROM users u"
                + "|Column not found in table users: ful_name",
            "SELECT full_name FROM users u"
                + "|Column not found in sources u: full_name"
        }
    )
    void shouldRejectAnUnknownFunctionReadAsAColumn(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A field of a parenthesized row is not checked, and the row is.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT (u).name FROM users u",
            "SELECT (u).* FROM users u ORDER BY name"
        }
    )
    void shouldLeaveAFieldInParentheses(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT (x).name FROM users u"
                + "|Column not found in sources u: x"
        }
    )
    void shouldCheckTheRowBeforeAField(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /** The names of a write are checked before its types and its unsupported forms. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "UPDATE users SET name = upper(nmae) WHERE id = :id"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "UPDATE users SET name = 'a' WHERE nmae = 'x'"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "UPDATE users SET name = 'a' WHERE id = 1 RETURNING upper(nmae)::text AS n"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "DELETE FROM users WHERE nmae = 'x'"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "INSERT INTO users (name) VALUES (upper(nmae))"
                + "|Column not found: nmae",
            "INSERT INTO users (id, name) VALUES (1, 'a') ON CONFLICT (id) DO UPDATE SET "
                + "name = coalesce(excluded.nmae, users.name)"
                + "|Column not found in table users: nmae. Did you mean 'name'?",
            "INSERT INTO users (id) VALUES (1) RETURNING upper(nmae)::text AS n"
                + "|Column not found in sources users: nmae. Did you mean 'name'?"
        }
    )
    void shouldRejectAMisspelledNameInAWrite(String sql, String message) {
        ParsedSql parsed = PARSER.parse(sql);
        Query query = new Query("Write", QueryType.EXEC, sql);

        assertEquals(
            message,
            assertThrows(
                IllegalArgumentException.class,
                () -> analyzer.analyze(query, parsed, SCHEMA)
            ).getMessage()
        );
    }

    /**
     * The target of a write is a table or a view even where a WITH item has its
     * name, which every other source of that name reads.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "WITH users AS (SELECT 1 AS x) UPDATE users SET name = 'a' WHERE id = 1",
            "WITH users AS (SELECT 1 AS x) UPDATE users SET name = 'a' WHERE id IN "
                + "(SELECT x FROM users)",
            "WITH users AS (SELECT 1 AS x) DELETE FROM users WHERE name = 'a'",
            "INSERT INTO listed (label) VALUES ('a')",
            "UPDATE audit.log SET line = 'a' WHERE other = 1",
            "UPDATE users u SET name = 'a' WHERE u.id = 1 AND u.ctid = '(0,1)'",
            "DELETE FROM users WHERE CURRENT OF cursor_name"
        }
    )
    void shouldResolveTheTargetOfAWrite(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "INSERT INTO usrs (name) VALUES ('a')"
                + "|Table not found in schema: usrs. Did you mean 'users'?",
            "WITH recent AS (SELECT 1 AS x) UPDATE recent SET x = 1"
                + "|Table not found in schema: recent",
            "DELETE FROM ordres"
                + "|Table not found in schema: ordres. Did you mean 'orders'?",
            "UPDATE users u SET name = 'a' WHERE users.id = 1"
                + "|Unknown source qualifier in query: users; the sources are u",
            "WITH a AS (SELECT nmae FROM users) DELETE FROM orders"
                + "|Column not found in sources users: nmae. Did you mean 'name'?"
        }
    )
    void shouldRejectAnUnknownTargetOfAWrite(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * The rows of an INSERT read the WITH items and their own sources. A column
     * may state a subscript, whose expression sees what the values see.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (name, tags[1]) VALUES (:name, 'a')",
            "INSERT INTO users DEFAULT VALUES",
            "WITH a AS (SELECT 1 AS x) INSERT INTO users (id) WITH b AS (SELECT x FROM "
                + "a) SELECT x FROM b",
            "INSERT INTO users (name) SELECT note FROM orders WHERE total > 1",
            "INSERT INTO users (id) VALUES ((SELECT max(user_id) FROM orders))"
        }
    )
    void shouldResolveTheRowsOfAnInsert(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "INSERT INTO users (nmae) VALUES ('a')"
                + "|Column not found in table users: nmae. Did you mean 'name'?",
            "INSERT INTO users (ctid) VALUES ('(0,1)')"
                + "|Column not found in table users: ctid. Did you mean 'id'?",
            "INSERT INTO users (name) VALUES (name)"
                + "|Column not found: name",
            "INSERT INTO users (name) VALUES (users.name)"
                + "|Unknown source qualifier in query: users",
            "INSERT INTO users (name) SELECT nte FROM orders"
                + "|Column not found in sources orders: nte. Did you mean 'note'?",
            "INSERT INTO orders (id, total) SELECT id, total FROM users"
                + "|Column not found in sources users: total",
            "INSERT INTO users (tags[score]) VALUES ('a')"
                + "|Column not found: score"
        }
    )
    void shouldRejectANameAnInsertDoesNotSee(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * The conflict target reads the inserted table alone. DO UPDATE reads
     * EXCLUDED too, which has the table's columns and row, and no system column.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) WHERE users.score > 1 "
                + "AND name = 'a' DO NOTHING",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (lower(name)) DO NOTHING",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT ON CONSTRAINT any_name DO "
                + "NOTHING",
            "INSERT INTO users AS u (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name "
                + "= excluded.name, score = u.score + EXCLUDED.score WHERE u.id = excluded.id",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = "
                + "excluded.to_jsonb::text || excluded::text || excluded.full_name",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = "
                + "ctid::text",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET (name, "
                + "email) = (SELECT note, users.name FROM orders WHERE user_id = excluded.id)",
            "INSERT INTO teams (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = "
                + "excluded.name",
            "INSERT INTO audit.log (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET line = "
                + "excluded.line"
        }
    )
    void shouldResolveAConflict(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (idd) DO NOTHING"
                + "|Column not found in table users: idd. Did you mean 'id'?",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (lower(nmae)) DO NOTHING"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) WHERE excluded.id > 1 DO "
                + "NOTHING"
                + "|Unknown source qualifier in query: excluded; the sources are users",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = "
                + "name"
                + "|Ambiguous column reference 'name' in sources: users, EXCLUDED",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = 'a' "
                + "WHERE score > 1"
                + "|Ambiguous column reference 'score' in sources: users, EXCLUDED",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET nmae = 'a'"
                + "|Column not found in table users: nmae. Did you mean 'name'?",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = "
                + "excluded.ctid::text"
                + "|Column not found in table users: ctid. Did you mean 'id'?",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = 'a' "
                + "WHERE x.id = 1"
                + "|Unknown source qualifier in query: x; the sources are users, EXCLUDED",
            "INSERT INTO users AS u (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name "
                + "= users.name"
                + "|Unknown source qualifier in query: users; the sources are u, EXCLUDED",
            "INSERT INTO users AS excluded (id) VALUES (1) ON CONFLICT (id) DO UPDATE "
                + "SET name = excluded.name"
                + "|Duplicate source name in query: EXCLUDED",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = 'a' "
                + "RETURNING excluded.name"
                + "|Unknown source qualifier in query: excluded; the sources are users"
        }
    )
    void shouldRejectANameAConflictDoesNotSee(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * The items of a FROM or a USING do not see the target. Every other clause
     * sees it before them.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "UPDATE users SET name = title FROM teams t WHERE t.id = users.id",
            "UPDATE users SET (name, email) = (SELECT note, users.name FROM orders WHERE "
                + "user_id = users.id)",
            "UPDATE users SET tags[1] = 'a'",
            "UPDATE users SET tags[score] = 'a'",
            "UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT o.user_id AS k) "
                + "x WHERE k = users.id",
            "UPDATE users SET name = 'a' FROM audit.users WHERE public.users.id = 1",
            "DELETE FROM users u USING orders o JOIN teams t ON t.id = o.id WHERE u.id = "
                + "user_id"
        }
    )
    void shouldResolveTheSourcesOfAWrite(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "UPDATE users SET u.name = 'a'"
                + "|Column not found in table users: u",
            "UPDATE users SET (name, emial) = (SELECT 'a', 'b')"
                + "|Column not found in table users: emial. Did you mean 'email'?",
            "UPDATE users SET (name, email) = (SELECT nmae, 'b')"
                + "|Column not found in sources users: nmae. Did you mean 'name'?",
            "UPDATE users SET tags[scoer] = 'a'"
                + "|Column not found in sources users: scoer. Did you mean 'score'?",
            "UPDATE users SET title = 'a' FROM teams"
                + "|Column not found in table users: title",
            "UPDATE users SET name = 'a' FROM orders WHERE id = 1"
                + "|Ambiguous column reference 'id' in sources: users, orders",
            "UPDATE users SET name = 'a' FROM orders o JOIN teams t ON t.id = users.id"
                + "|Unknown source qualifier in query: users; the sources are o, t",
            "UPDATE users SET name = 'a' FROM LATERAL (SELECT users.id) x"
                + "|Unknown source qualifier in query: users",
            "UPDATE users SET name = 'a' FROM orders o, (SELECT o.id) x"
                + "|Unknown source qualifier in query: o",
            "UPDATE users SET name = 'a' FROM orders AS users"
                + "|Duplicate source name in query: users",
            "UPDATE users SET name = 'a' FROM audit.users WHERE users.id = 1"
                + "|Duplicate source name in query: users",
            "DELETE FROM users USING users"
                + "|Duplicate source name in query: users",
            "DELETE FROM users USING ordres WHERE true"
                + "|Table not found in schema: ordres. Did you mean 'orders'?",
            "DELETE FROM users USING orders WHERE totl > 1"
                + "|Column not found in sources users, orders: totl. Did you mean 'total'?"
        }
    )
    void shouldRejectANameAWriteDoesNotSee(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * RETURNING reads the sources of its write, and the rows before and after it
     * by qualifier, unless a source has their name.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "UPDATE users SET name = 'a' RETURNING old.name, new.name, old.ctid, old.*, "
                + "new",
            "UPDATE users SET name = 'a' RETURNING WITH (OLD AS o, NEW AS n) o.name, "
                + "n.name",
            "UPDATE users SET name = 'a' RETURNING WITH (OLD AS o) o.name, new.name",
            "UPDATE users SET name = 'a' FROM orders AS old RETURNING old.total, "
                + "new.name",
            "INSERT INTO users (id) VALUES (1) RETURNING *, users.ctid, (SELECT count(*) "
                + "FROM orders WHERE user_id = users.id)",
            "DELETE FROM users u USING orders o WHERE o.user_id = u.id RETURNING o.*, "
                + "name, total",
            "WITH a AS (SELECT 1 AS x) DELETE FROM users RETURNING (SELECT x FROM a)"
        }
    )
    void shouldResolveAReturnedName(String sql) {
        assertDoesNotThrow(() -> check(sql));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "UPDATE users SET name = 'a' RETURNING old.nmae"
                + "|Column not found in table users: nmae. Did you mean 'name'?",
            "UPDATE users SET name = 'a' RETURNING odl.name"
                + "|Unknown source qualifier in query: odl; the sources are users",
            "UPDATE users SET name = 'a' RETURNING WITH (OLD AS o) old.name"
                + "|Unknown source qualifier in query: old; the sources are users",
            "UPDATE users SET name = 'a' FROM orders AS old RETURNING old.name"
                + "|Column not found in table orders: name. Did you mean 'note'?",
            "UPDATE users SET name = 'a' WHERE old.name = 'b'"
                + "|Unknown source qualifier in query: old; the sources are users",
            "INSERT INTO users AS u (id) VALUES (1) RETURNING users.id"
                + "|Unknown source qualifier in query: users; the sources are u",
            "DELETE FROM users RETURNING id AS k, k + 1"
                + "|Column not found in sources users: k",
            "DELETE FROM users USING orders RETURNING ctid"
                + "|Ambiguous column reference 'ctid' in sources: users, orders"
        }
    )
    void shouldRejectANameAReturningDoesNotSee(String sql, String message) {
        assertEquals(message, rejection(sql));
    }

    /**
     * A name matches as PostgreSQL stores it: one without delimiters in lower
     * case, and one with them in its own letters.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "UPDATE Users SET Name = 'a' WHERE ID = 1",
            "SELECT TITLE, \"title\", tEAMS.id FROM \"teams\"",
            "SELECT \"Name\", \"User\".id FROM \"User\"",
            "SELECT \"Name\" FROM \"Active\"",
            "SELECT \"Label\" FROM Listed",
            "SELECT \"U\".id, U.name FROM users \"U\", \"User\" x, listed U(name)",
            "WITH \"Recent\" AS (SELECT 1 AS \"X\") SELECT \"X\" FROM \"Recent\"",
            "WITH \"Users\" AS (SELECT 1 AS x) SELECT name, x FROM users, \"Users\"",
            "SELECT id AS Label FROM users ORDER BY LABEL",
            "SELECT id AS \"Label\" FROM users GROUP BY \"Label\" ORDER BY \"Label\"",
            "SELECT 1 FROM (SELECT 1 AS \"Id\") a NATURAL JOIN (SELECT 2 AS id) b",
            "SELECT id FROM users \"U\" FOR UPDATE OF \"U\"",
            "SELECT u.\"Shout\", CTID FROM users u",
            "SELECT last_value FROM \"Ticket_No_seq\"",
            "SELECT id FROM PUBLIC.users WHERE \"PUBLIC\".users.id = 1",
            "INSERT INTO \"User\" (id, \"Name\") VALUES (1, 'a') ON CONFLICT (\"Name\") DO "
                + "UPDATE SET \"Name\" = EXCLUDED.\"Name\" RETURNING \"Name\""
        }
    )
    void shouldMatchAStoredName(String sql) {
        assertDoesNotThrow(() -> check(sql, CASED));
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "SELECT \"Name\" FROM users"
                + "|Column not found in sources users: Name. Did you mean 'name'?",
            "SELECT id FROM \"Users\""
                + "|Table not found in schema: Users. Did you mean 'users'?",
            "SELECT \"ID\" FROM users"
                + "|Column not found in sources users: ID. Did you mean 'id'?",
            "SELECT 1 FROM Ticket"
                + "|Table not found in schema: Ticket. Did you mean '\"Ticket\"'?",
            "DELETE FROM public.User"
                + "|Table not found in schema: User. Did you mean '\"User\"'?",
            "SELECT 1 FROM active"
                + "|Table not found in schema: active. Did you mean '\"Active\"'?",
            "SELECT name FROM \"User\""
                + "|Column not found in sources \"User\": name. Did you mean '\"Name\"'?",
            "SELECT \"User\".name FROM \"User\""
                + "|Column not found in table \"User\": name. Did you mean '\"Name\"'?",
            "SELECT label FROM listed"
                + "|Column not found in sources listed: label. Did you mean '\"Label\"'?",
            "SELECT U.id FROM users \"U\""
                + "|Unknown source qualifier in query: U; the sources are \"U\". Did you mean "
                + "'\"U\"'?",
            "WITH \"Recent\" AS (SELECT 1 AS x) SELECT x FROM Recent"
                + "|Table not found in schema: Recent. Did you mean '\"Recent\"'?",
            "SELECT id AS \"Label\" FROM users ORDER BY label"
                + "|Column not found in sources users: label. Did you mean '\"Label\"'?",
            "SELECT id AS \"Label\" FROM users GROUP BY label"
                + "|Column not found in sources users: label. Did you mean '\"Label\"'?",
            "SELECT DISTINCT ON (label) id AS \"Label\" FROM users"
                + "|Column not found in sources users: label. Did you mean '\"Label\"'?",
            "SELECT id AS \"Label\" FROM users UNION SELECT id FROM teams ORDER BY label"
                + "|ORDER BY label must name a result column of the set operation, such as "
                + "ORDER BY \"Label\".",
            "SELECT 1 FROM (SELECT 1 AS \"Id\") a JOIN users USING (id)"
                + "|USING column id does not exist in the left side of the join.",
            "SELECT id FROM users \"U\" FOR UPDATE OF u"
                + "|Unknown source qualifier in query: u; the sources are \"U\". Did you mean "
                + "'\"U\"'?",
            "SELECT \"CTID\" FROM users"
                + "|Column not found in sources users: CTID. Did you mean 'id'?",
            "SELECT u.shout FROM users u"
                + "|Column not found in table users: shout",
            "UPDATE users SET \"Name\" = 'a'"
                + "|Column not found in table users: Name. Did you mean 'name'?",
            "INSERT INTO \"User\" (name) VALUES ('a')"
                + "|Column not found in table \"User\": name. Did you mean '\"Name\"'?",
            "INSERT INTO \"User\" (id) VALUES (1) ON CONFLICT (name) DO NOTHING"
                + "|Column not found in table \"User\": name. Did you mean '\"Name\"'?",
            "DELETE FROM users USING \"User\" RETURNING \"USER\".id"
                + "|Unknown source qualifier in query: USER; the sources are users, \"User\". "
                + "Did you mean '\"User\"'?"
        }
    )
    void shouldRejectANameInAnotherLetterCase(String sql, String message) {
        assertEquals(message, rejection(sql, CASED));
    }

    /**
     * A suggestion keeps the spelling of the declaration, and is delimited where
     * PostgreSQL would read that spelling as anything else.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "SELECT \"Title\" FROM teams"
                + "|Column not found in sources teams: Title. Did you mean 'title'?",
            "SELECT \"TITLE\" FROM teams"
                + "|Column not found in sources teams: TITLE. Did you mean 'Title'?",
            "SELECT \"first nam\" FROM \"User\""
                + "|Column not found in sources \"User\": first nam. Did you mean '\"first "
                + "name\"'?",
            "SELECT \"a\"\"bc\" FROM \"User\""
                + "|Column not found in sources \"User\": a\"bc. Did you mean '\"a\"\"b\"'?",
            "SELECT usr FROM \"User\""
                + "|Column not found in sources \"User\": usr. Did you mean '\"user\"'?"
        }
    )
    void shouldSuggestANameAsAQueryMustWriteIt(String sql, String message) {
        assertEquals(message, rejection(sql, CASED));
    }

    /**
     * PostgreSQL's tree holds the argument of a type as a column reference,
     * which names nothing the query reads.
     */
    @Test
    void shouldNotReadATypeArgumentAsAColumn() {
        assertDoesNotThrow(() -> check("SELECT NULL::geometry(Point, 4326) AS place FROM users"));
    }

    /** The typed analysis leaves such a name to the database as well. */
    @Test
    void shouldAnalyzeAFunctionReadAsAColumnOfAFunctionSource() {
        String sql = "SELECT n::integer AS v FROM generate_series(1, 4) n WHERE n.sqrt > 1";

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.INTEGER, false)),
            analyzer.analyze(new Query("Read", QueryType.MANY, sql), PARSER.parse(sql), SCHEMA)
                .columns()
        );
    }

    /** The positions are those of the unknown name alone, as the query writes it. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id FROM users WHERE nmae = 'x' | nmae",
            "SELECT u.nmae FROM users u | nmae",
            "SELECT public . users /* c */ . nmae FROM public.users | nmae",
            "SELECT u.\"Nmae\" FROM users u | \"Nmae\"",
            "INSERT INTO users (id, nmae) VALUES (1, 'x') | nmae",
            "UPDATE users SET nmae = 'x' | nmae",
            "UPDATE users SET (id, nmae) = (1, 'x') | nmae",
            "INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET nmae = 'x' | nmae",
            "WITH w AS (INSERT INTO users (id, nmae) VALUES (1, 'x')) SELECT id FROM orders | nmae",
            "WITH w AS (UPDATE users SET name = nmae RETURNING id) SELECT id FROM w | nmae",
            "WITH w AS (DELETE FROM users WHERE nmae = 'x' RETURNING id) SELECT id FROM w | nmae",
            "WITH w AS (DELETE FROM users RETURNING users.id, nmae) SELECT id FROM w | nmae",
            "WITH w AS (DELETE FROM users RETURNING id) SELECT nmae FROM w | nmae",
            "WITH w (k) AS (DELETE FROM users RETURNING id) SELECT k FROM w ORDER BY id | id"
        }
    )
    void shouldStateThePositionOfAnUnknownColumn(String sql, String name) {
        UnknownColumnException unknown = assertThrows(UnknownColumnException.class, () -> check(sql));

        assertEquals(name, sql.substring(unknown.start(), unknown.end()));
    }

    /** The tree states no location for the target of an {@code ON CONFLICT}. */
    @Test
    void shouldStateNoPositionOfAnUnknownConflictTarget() {
        assertEquals(
            IllegalArgumentException.class,
            assertThrows(
                IllegalArgumentException.class,
                () -> check("INSERT INTO users (id) VALUES (1) ON CONFLICT (nmae) DO NOTHING")
            ).getClass()
        );
    }

    private void check(String sql) {
        check(sql, SCHEMA);
    }

    private void check(String sql, Schema schema) {
        ParsedSql parsed = PARSER.parse(sql);

        new NameChecker(analyzer, parsed.scanned(), schema).check(parsed.statement());
    }

    private String rejection(String sql) {
        return rejection(sql, SCHEMA);
    }

    private String rejection(String sql, Schema schema) {
        return assertThrows(RuntimeException.class, () -> check(sql, schema)).getMessage();
    }
}
