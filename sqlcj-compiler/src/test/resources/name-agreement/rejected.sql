-- Statements with a name that neither PostgreSQL 16 nor sqlcj knows, or that
-- both find ambiguous. A statement ends with a semicolon at the end of its line.

-- The Evidence of the names check: one misspelled name in each place.
SELECT * FROM users ORDER BY nmae;
SELECT count(*) FROM users GROUP BY nmae;
SELECT count(*) FROM users HAVING max(nmae) > 'a';
SELECT DISTINCT ON (nmae) * FROM users;
SELECT * FROM users WHERE nmae = 'Ada';
SELECT * FROM users WHERE lower(nmae) = :n::text;
SELECT * FROM users u WHERE x.name = 'Ada';
SELECT (nmae || 'x')::text AS label FROM users;
SELECT sum(totl)::numeric AS s FROM orders;
SELECT id, (row_number() OVER (ORDER BY nmae))::bigint AS n FROM users;
UPDATE users SET name = upper(nmae) WHERE id = :id;
SELECT * FROM users ORDER BY (SELECT max(total) FROM ordres);

-- Each other clause of a read.
SELECT nmae FROM users;
SELECT x.* FROM users u;
SELECT x.users.id FROM users;
SELECT id FROM users LIMIT (SELECT max(totl) FROM orders);
SELECT id FROM users OFFSET (SELECT max(totl) FROM orders);
SELECT rank() OVER w FROM users WINDOW w AS (PARTITION BY nmae);
SELECT count(*) FILTER (WHERE scoer > 1) FROM users;
SELECT string_agg(name, ',' ORDER BY emial) FROM users;
SELECT CASE WHEN scoer > 1 THEN name END FROM users;
SELECT tags[scoer] FROM users;
SELECT ARRAY[nmae] FROM users;
SELECT ROW(id, nmae) FROM users;
SELECT (x).name FROM users u;
SELECT count(*) FROM users GROUP BY ROLLUP (name, (emial, score));
SELECT u.id FROM users u FOR UPDATE OF users;
SELECT 1 FROM users u, orders TABLESAMPLE system (u.score);
VALUES (nmae);
VALUES (1, 2), (3, 4) ORDER BY column3;

-- Result names.
SELECT lower(name) AS label FROM users ORDER BY labl;
SELECT lower(name) AS label FROM users ORDER BY label = 'x';
SELECT lower(name) AS label FROM users WHERE label = 'x';
SELECT lower(name) AS label FROM users GROUP BY label HAVING label = 'x';
SELECT u.id, o.id FROM users u, orders o ORDER BY id;
SELECT name, lower(name) AS name FROM users ORDER BY name;
SELECT upper(name) FROM users ORDER BY uper;
SELECT s.int8 FROM (SELECT 1::int4) s;
SELECT s.element FROM (SELECT xmlelement(name a)) s;
-- since: 16
SELECT s.object FROM (SELECT json_object('a': 1)) s;
SELECT id AS k FROM users UNION SELECT id FROM orders ORDER BY id;
SELECT id FROM users UNION SELECT id FROM orders ORDER BY users.id;
SELECT id FROM users UNION SELECT user_id FROM orders WHERE nmae = 'x';

-- Levels, joins, and LATERAL.
SELECT id FROM users u WHERE EXISTS (SELECT 1 FROM orders WHERE user_id = u.idd);
SELECT id FROM users, orders;
SELECT 1 FROM users, orders WHERE ctid IS NOT NULL;
SELECT 1 FROM users, orders AS users;
SELECT 1 FROM users u JOIN orders o ON o.usr_id = u.id;
SELECT 1 FROM users JOIN teams USING (title);
SELECT 1 FROM users u JOIN orders o USING (id) JOIN teams t ON t.nmae = u.name;
SELECT u.id FROM (users u JOIN orders o ON true) AS j;
SELECT k.name FROM users u JOIN orders o USING (id) AS k;
SELECT 1 FROM users u, orders o JOIN teams t ON t.id = u.id;
SELECT 1 FROM users u, (SELECT u.name) l;
SELECT 1 FROM users u, LATERAL (SELECT u.nmae) l;
SELECT 1 FROM unnest(u.tags) AS t(tag), users u;
SELECT 1 FROM users u RIGHT JOIN LATERAL (SELECT u.name) l ON true;
SELECT 1 FROM users u FULL JOIN unnest(u.tags) AS t(tag) ON true;
SELECT 1 FROM users u FULL JOIN unnest(tags) AS t(tag) ON true;
SELECT 1 FROM orders o, users u RIGHT JOIN LATERAL (SELECT id AS x) l ON true;
SELECT (SELECT 1 FROM users u RIGHT JOIN LATERAL (SELECT score AS x) l ON true) FROM users u;
SELECT (SELECT 1 FROM orders u RIGHT JOIN LATERAL (SELECT u.id AS x) l ON true) FROM users u;
SELECT (SELECT 1 FROM orders u RIGHT JOIN LATERAL (SELECT u AS x) l ON true) FROM users u;
SELECT s.name FROM (SELECT id, name FROM users) AS s (a, b);
SELECT name.id FROM users;
SELECT x FROM users u, xmltable('/a' PASSING (u.name::xml) COLUMNS x text PATH u.emial);
SELECT u.ctidd FROM users u;
SELECT ctid FROM labels;
SELECT m FROM generate_series(1, 2) n;
SELECT vlue FROM jsonb_array_elements('[1]') e;
SELECT x FROM unnest(ARRAY[1], ARRAY[2]) AS t(a, b);

-- WITH items and views.
WITH a AS (SELECT id FROM users) SELECT name FROM a;
WITH a AS (SELECT nmae FROM users) SELECT 1 FROM a;
WITH gone AS (DELETE FROM orders RETURNING id AS k) SELECT nmae FROM gone;
WITH a AS (SELECT x FROM b), b AS (SELECT 1 AS x) SELECT x FROM a;
WITH RECURSIVE t AS (SELECT 1 AS n UNION ALL SELECT m + 1 FROM t) SELECT n FROM t;
SELECT id FROM labels;
SELECT name FROM uppers;
SELECT totl FROM totals;
SELECT m FROM numbers;
SELECT 1 FROM ticket_number;

-- Each clause of an INSERT.
INSERT INTO usrs (name) VALUES ('a');
INSERT INTO users (nmae) VALUES ('a');
INSERT INTO users (tags[score]) VALUES ('a');
INSERT INTO users (name) VALUES (upper(nmae));
INSERT INTO users (name) VALUES (users.name);
INSERT INTO users (name) SELECT nte FROM orders;
WITH a AS (SELECT 1 AS x) INSERT INTO a (x) VALUES (1);
INSERT INTO labels (name) VALUES ('a');
INSERT INTO users (id) VALUES (1) ON CONFLICT (idd) DO NOTHING;
INSERT INTO users (id) VALUES (1) ON CONFLICT (lower(nmae)) DO NOTHING;
INSERT INTO users (id) VALUES (1) ON CONFLICT (id) WHERE scoer > 1 DO NOTHING;
INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET nmae = 'a';
INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = name;
INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = coalesce(excluded.nmae, 'a');
INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = excluded.ctid::text;
INSERT INTO users (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET name = 'a' WHERE x.id = 1;
INSERT INTO users (id) VALUES (1) RETURNING upper(nmae)::text AS n;

-- Each clause of an UPDATE.
UPDATE usrs SET name = 'a';
UPDATE users SET nmae = 'a';
UPDATE users SET u.name = 'a';
UPDATE users SET tags[scoer] = 'a';
UPDATE users SET (name, email) = (SELECT nmae, 'b');
UPDATE users SET name = 'a' WHERE nmae = 'x';
UPDATE users u SET name = 'a' WHERE users.id = 1;
UPDATE users SET name = 'a' FROM orders WHERE id = 1;
UPDATE users SET name = 'a' FROM orders AS users;
UPDATE users SET name = 'a' FROM orders o JOIN teams t ON t.id = users.id;
UPDATE users SET name = 'a' FROM (SELECT users.id) x;
UPDATE users SET name = 'a' FROM LATERAL (SELECT users.id) x;
UPDATE users SET name = 'a' FROM LATERAL (SELECT users) x;
UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT id AS x) l;
UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT ctid AS x) l;
UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT score AS x) l;
UPDATE users SET name = 'a' FROM orders o, generate_series(1, score) n;
UPDATE users SET name = 'a' FROM orders o, LATERAL (SELECT 1 FROM teams WHERE score = o.id) l;
UPDATE users SET name = 'a' FROM orders o JOIN unnest(users.tags) AS t(tag) ON true;
UPDATE users SET name = 'a' RETURNING upper(nmae)::text AS n;
UPDATE users SET name = 'a' RETURNING odl.name;

-- Each clause of a DELETE.
DELETE FROM ordres;
DELETE FROM users WHERE nmae = 'x';
DELETE FROM users USING ordres;
DELETE FROM users USING users;
DELETE FROM users USING orders WHERE totl > 1;
DELETE FROM users USING orders o, LATERAL (SELECT id AS x) l;
DELETE FROM users USING generate_series(1, users.score) n;
DELETE FROM users USING orders RETURNING id;
WITH a AS (SELECT nmae FROM users) DELETE FROM orders;
DELETE FROM users RETURNING nmae;

-- Letter case.
SELECT id FROM "Users";
SELECT 1 FROM "user";
DELETE FROM public.User;
SELECT "Name" FROM users;
SELECT name FROM "User";
SELECT 1 FROM active;
SELECT U.id FROM users "U";
WITH "Recent" AS (SELECT 1 AS x) SELECT x FROM Recent;
SELECT id AS "Label" FROM users ORDER BY label;
SELECT id AS "Label" FROM users GROUP BY label;
SELECT id FROM users "U" FOR UPDATE OF u;
UPDATE users SET "Name" = 'a';
INSERT INTO "User" (name) VALUES ('a');
INSERT INTO "User" (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET "Name" = excluded.name;
DELETE FROM users USING "User" RETURNING "USER".id;

-- The own name of a source whose columns sqlcj does not know.
SELECT x.last_value FROM ticket_numbers t;
SELECT x.line FROM audit.log;
SELECT x.key FROM jsonb_each('{}') e;
WITH gone AS (DELETE FROM orders RETURNING id AS k) SELECT x.k FROM gone;
SELECT u.ful_name FROM users u;
SELECT full_name FROM users u;
