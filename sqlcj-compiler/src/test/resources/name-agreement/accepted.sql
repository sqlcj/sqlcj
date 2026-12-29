-- Statements whose every name PostgreSQL 16 and sqlcj accept. A statement ends
-- with a semicolon at the end of its line.

-- Each clause of a read.
SELECT * FROM users ORDER BY name;
SELECT count(*) FROM users GROUP BY name;
SELECT count(*) FROM users HAVING max(name) > 'a';
SELECT DISTINCT ON (name) * FROM users;
SELECT * FROM users WHERE name = 'Ada';
SELECT * FROM users WHERE lower(name) = :n::text;
SELECT * FROM users u WHERE u.name = 'Ada';
SELECT (name || 'x')::text AS label FROM users;
SELECT sum(total)::numeric AS s FROM orders;
SELECT id, (row_number() OVER (ORDER BY name))::bigint AS n FROM users;
SELECT * FROM users ORDER BY (SELECT max(total) FROM orders);
SELECT id FROM users LIMIT (SELECT max(id) FROM orders) OFFSET (SELECT min(id) FROM orders);
SELECT rank() OVER w FROM users WINDOW w AS (PARTITION BY name ORDER BY score);
SELECT count(*) FILTER (WHERE score > 1), string_agg(name, ',' ORDER BY email) FROM users;
SELECT CASE WHEN score > 1 THEN name ELSE email END FROM users;
SELECT tags[score], ARRAY[name, email], ROW(id, name), (users).name FROM users;
SELECT count(*) FROM users GROUP BY ROLLUP (name, (email, score));
SELECT u.id FROM users u FOR UPDATE OF u;
SELECT 1 FROM orders TABLESAMPLE system (10);
VALUES (1, 2), (3, 4) ORDER BY column2;

-- Result names.
SELECT lower(name) AS label FROM users ORDER BY label;
SELECT lower(name) AS label FROM users ORDER BY name;
SELECT DISTINCT ON (label) lower(name) AS label FROM users;
SELECT lower(name) AS label FROM users GROUP BY label;
SELECT upper(name) AS id, id AS id FROM users GROUP BY id, name;
SELECT upper(name) FROM users ORDER BY upper;
SELECT s.int4, s."?column?" FROM (SELECT 1::int4, 1 + 1) s;
-- since: 16
SELECT s.xmlelement, s.json_array FROM (SELECT xmlelement(name a), json_array(1)) s;
SELECT *, name FROM users ORDER BY name;
SELECT id AS k FROM users UNION SELECT id FROM orders ORDER BY k;

-- Levels, joins, and LATERAL.
SELECT id FROM users u WHERE EXISTS (SELECT 1 FROM orders WHERE user_id = u.id AND score > 1);
SELECT id FROM users WHERE id IN (SELECT id FROM orders);
SELECT u.name, total FROM users u JOIN orders o ON o.user_id = u.id;
SELECT id, name, note FROM users JOIN orders USING (id) WHERE id = 1 ORDER BY users.id;
SELECT id, name, title FROM users NATURAL JOIN teams;
SELECT j.name, j.total FROM (users u JOIN orders o ON true) AS j (a, name);
SELECT k.id, u.id FROM users u JOIN orders o USING (id) AS k;
SELECT u.id FROM users u FULL JOIN orders o ON u.id = o.id;
SELECT l.n FROM users u, LATERAL (SELECT u.name AS n) l;
SELECT l.n FROM users u LEFT JOIN LATERAL (SELECT u.name AS n) l ON true;
SELECT tag FROM users u, unnest(u.tags) AS t(tag);
SELECT 1 FROM orders o, teams t RIGHT JOIN LATERAL (SELECT total AS x) l ON true;
SELECT 1 FROM teams t RIGHT JOIN (users u JOIN LATERAL (SELECT u.score AS x) l ON true) ON true;
SELECT 1 FROM (users u RIGHT JOIN teams t ON true) JOIN LATERAL (SELECT u.score AS x) l ON true;
SELECT (SELECT 1 FROM teams t RIGHT JOIN LATERAL (SELECT u.score AS x) l ON true) FROM users u;
SELECT 1 FROM users u, orders o RIGHT JOIN generate_series(1, score) n ON true;
SELECT s.a, s.b FROM (SELECT id, name FROM users) AS s (a, b);
SELECT u, u.* FROM users u;
SELECT ctid, u.xmin, tableoid FROM users u;
SELECT ctid FROM totals;
SELECT n, e.value, a, b
FROM generate_series(1, 4) n, jsonb_array_elements('[1]') e, unnest(ARRAY[1], ARRAY[2]) AS t(a, b);
SELECT n, ordinality FROM generate_series(1, 2) WITH ORDINALITY AS n;
SELECT 1 FROM users, audit.users;
SELECT x FROM users u, xmltable('/a' PASSING (u.name::xml) COLUMNS x text PATH u.email);

-- WITH items and views.
WITH a (x) AS (SELECT id FROM users), b AS (SELECT x FROM a) SELECT x FROM b;
WITH RECURSIVE t AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM t WHERE n < 3) SELECT n FROM t;
WITH users AS (SELECT total FROM orders) SELECT total FROM users;
SELECT (WITH x AS (SELECT u.id) SELECT id FROM x) FROM users u;
SELECT ident, label FROM labels;
SELECT id, upper FROM uppers;
SELECT n FROM numbers;

-- Each clause of an INSERT.
INSERT INTO users (name, tags[1], home.city) VALUES (:name, 'a', 'Paris');
INSERT INTO users (name) SELECT note FROM orders WHERE total > 1;
INSERT INTO users (id) VALUES ((SELECT max(user_id) FROM orders));
WITH a AS (SELECT 1 AS x) INSERT INTO users (id) SELECT x FROM a;
INSERT INTO labels (label) VALUES ('a');
INSERT INTO users (id) VALUES (1) ON CONFLICT (id) WHERE score > 1 DO NOTHING;
INSERT INTO users (id) VALUES (1) ON CONFLICT (lower(name)) DO NOTHING;
INSERT INTO users AS u (id, name) VALUES (1, 'a')
ON CONFLICT (id) DO UPDATE SET name = coalesce(excluded.name, u.name) WHERE u.id = EXCLUDED.id;
INSERT INTO users (id) VALUES (1) RETURNING *, users.ctid, upper(name)::text AS n;

-- Each clause of an UPDATE.
UPDATE users SET name = upper(name) WHERE id = :id;
UPDATE users SET tags[score] = 'a', home.city = 'Paris';
UPDATE users SET (name, email) = (SELECT note, users.name FROM orders WHERE user_id = users.id);
UPDATE users u SET name = title FROM teams t WHERE t.id = u.id RETURNING u.name, title;
UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT o.user_id AS k) x WHERE k = users.id;
UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT total AS x) l;
UPDATE users SET name = 'a' FROM LATERAL (SELECT id FROM orders) l;
WITH users AS (SELECT 1 AS x) UPDATE users SET name = 'a' WHERE id IN (SELECT x FROM users);
UPDATE users SET name = 'a' FROM audit.users WHERE public.users.id = 1;
UPDATE users SET name = 'a' RETURNING (SELECT 1 FROM teams t RIGHT JOIN LATERAL (SELECT score) l ON true);

-- Each clause of a DELETE.
DELETE FROM users WHERE lower(name) = 'x';
DELETE FROM users u USING orders o JOIN teams t ON t.id = o.id WHERE u.id = user_id;
DELETE FROM users u USING orders o, generate_series(1, o.total::integer) n WHERE n = u.id;
WITH a AS (SELECT id FROM orders) DELETE FROM users WHERE id IN (SELECT id FROM a) RETURNING name;

-- Letter case.
UPDATE Users SET Name = 'a' WHERE ID = 1;
SELECT "Name", "User".id FROM "User";
SELECT "Name" FROM "Active";
SELECT "U".id, U.name FROM users "U", teams U;
WITH "Recent" AS (SELECT 1 AS "X") SELECT "X" FROM "Recent";
SELECT id AS "Label" FROM users ORDER BY "Label";
SELECT id AS Label FROM users ORDER BY LABEL;
INSERT INTO "User" (id, "Name") VALUES (1, 'a')
ON CONFLICT (id) DO UPDATE SET "Name" = EXCLUDED."Name" RETURNING "Name";
SELECT Users.id FROM PUBLIC.USERS;

-- Valid SQL that reads what sqlcj does not know, which are the silent cases.
SELECT last_value FROM ticket_numbers;
SELECT last_value, users_id_seq.is_called FROM users_id_seq;
SELECT kept FROM snapshots;
SELECT name FROM renamed;
SELECT label FROM recolumned;
SELECT label FROM over_recolumned;
SELECT relname, pg_catalog.pg_class.relkind FROM pg_class;
SELECT line, audit.log.id FROM audit.log;
INSERT INTO audit.log (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET line = excluded.line;
UPDATE audit.log SET line = 'a' WHERE id = 1 RETURNING line;
DELETE FROM users USING audit.log WHERE line = name;
SELECT key, e.value FROM jsonb_each('{}') e;
SELECT a FROM xmltable('/a' PASSING '<a/>' COLUMNS a text PATH '.');
SELECT t.name FROM unnest(ARRAY(SELECT u FROM users u)) AS t;
WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3)
SEARCH DEPTH FIRST BY n SET o SELECT n, o FROM t;
WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3)
CYCLE n SET c USING p SELECT n, c, p FROM t;
WITH gone AS (DELETE FROM orders RETURNING id AS k) SELECT k FROM gone;
SELECT u.full_name FROM users u;
SELECT u.to_jsonb FROM users u;
UPDATE users SET name = users.full_name RETURNING users.to_jsonb;
SELECT n.sqrt FROM generate_series(1, 4) n;
DELETE FROM users WHERE CURRENT OF any_cursor;
SELECT (u).name, (home).city FROM users u;
SELECT (u).* FROM users u ORDER BY name;
SELECT name, name::text AS name FROM users ORDER BY name;

-- since: 18
UPDATE users SET name = 'a' RETURNING old.name;
-- since: 18
DELETE FROM users RETURNING new.name;
