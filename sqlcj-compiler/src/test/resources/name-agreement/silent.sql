-- Statements with a name that PostgreSQL 16 rejects and sqlcj accepts, because
-- it cannot know better. The line "-- silent: ..." before a statement names the
-- case it belongs to. A statement ends with a semicolon at the end of its line.
-- A window name and a cursor name are cases too, and PostgreSQL reports neither
-- as an unknown name.

-- silent: a relation whose columns the schema does not state
SELECT nmae FROM ticket_numbers;
SELECT nmae FROM users_id_seq;
SELECT last_value FROM users_name_seq;
SELECT nmae FROM snapshots;
SELECT nmae FROM renamed;
SELECT nmae FROM recolumned;
SELECT nmae FROM over_recolumned;
SELECT nmae FROM pg_class;
SELECT 1 FROM pg_clas;
SELECT nmae FROM audit.log;
SELECT 1 FROM audit.lgo;
INSERT INTO audit.log (nmae) VALUES ('a');
UPDATE audit.log SET line = nmae;
DELETE FROM users USING audit.log WHERE nmae = 'a';

-- silent: a function source, or a WITH item with SEARCH, CYCLE, or a write
SELECT nmae FROM jsonb_each('{}') e;
SELECT nmae FROM xmltable('/a' PASSING '<a/>' COLUMNS a text PATH '.');
SELECT t.nmae FROM unnest(ARRAY(SELECT u FROM users u)) AS t;
WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3)
SEARCH DEPTH FIRST BY n SET o SELECT nmae FROM t;
WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3)
CYCLE n SET c USING p SELECT nmae FROM t;
WITH gone AS (DELETE FROM orders RETURNING id AS k) SELECT nmae FROM gone;

-- silent: a function read as a column, or the row of a function that returns one value
SELECT o.full_name FROM orders o;
SELECT o.sum FROM generate_series('2026-01-01'::timestamp, '2026-01-02', '1 day') o;
SELECT n.sqtr FROM generate_series(1, 4) n;

-- silent: a field in parentheses
SELECT (u).nmae FROM users u;
SELECT (home).ctiy FROM users;
SELECT (u).* FROM users u ORDER BY nmae;
SELECT nmae FROM (SELECT (u).* FROM users u) s;

-- silent: a field of a written column
UPDATE users SET home.ctiy = 'Paris';
INSERT INTO users (home.ctiy) VALUES ('Paris');

-- silent: ORDER BY of two result columns sqlcj cannot tell apart
SELECT name, name || 'x' AS name FROM users ORDER BY name;

-- silent: a schema qualifier in another letter case
SELECT id FROM "PUBLIC".users;
SELECT "PUBLIC".users.id FROM public.users;

-- silent: the row before or after a write, which PostgreSQL 18 has
-- until: 17
UPDATE users SET name = 'a' RETURNING old.name;
-- until: 17
DELETE FROM users RETURNING new.name;
