-- The schema the statements of accepted.sql, rejected.sql, and silent.sql read.

CREATE TYPE place AS (city text, country text);

CREATE TABLE users (
    id bigserial PRIMARY KEY,
    name text,
    email varchar(40),
    tags text[],
    score integer,
    home place
);

CREATE TABLE orders (id bigint PRIMARY KEY, user_id bigint, total numeric, note text);

CREATE TABLE teams (id bigint, name text, title text);

CREATE TABLE "User" (id bigint PRIMARY KEY, "Name" text);

-- Relations whose columns sqlcj knows.
CREATE VIEW labels (ident, label) AS SELECT id, name FROM users;
CREATE VIEW uppers AS SELECT id, upper(name) FROM users;
CREATE VIEW "Active" AS SELECT "Name" FROM "User";
CREATE MATERIALIZED VIEW totals AS
    SELECT user_id, sum(total) AS total FROM orders GROUP BY user_id;
CREATE RECURSIVE VIEW numbers (n) AS
    SELECT 1 UNION ALL SELECT n + 1 FROM numbers WHERE n < 5;

-- Relations whose columns it does not know.
CREATE SEQUENCE ticket_numbers;
SELECT 1 AS kept INTO snapshots;
CREATE VIEW first_name AS SELECT id, name FROM users;
ALTER VIEW first_name RENAME TO renamed;
CREATE VIEW recolumned AS SELECT id, name FROM users;
ALTER VIEW recolumned RENAME COLUMN name TO label;
CREATE VIEW over_recolumned AS SELECT * FROM recolumned;
CREATE SCHEMA audit;
CREATE TABLE audit.log (id bigint PRIMARY KEY, line text);
CREATE TABLE audit.users (id bigint, line text);

CREATE FUNCTION full_name(u users) RETURNS text LANGUAGE sql AS 'SELECT u.name';
