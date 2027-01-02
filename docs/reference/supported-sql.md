---
description: Check whether sqlcj supports a PostgreSQL query, and which type and nullness each result has.
---

# Supported SQL

Use this page to look up whether sqlcj supports a query, and which type and
nullness each result has.

sqlcj supports `SELECT`, `INSERT`, `UPDATE`, and `DELETE`. It takes the types of
the results and the parameters from your [schema files](schema-input.md). If it
rejects a query, the message says why. You can always run [your own
SQL](runtime.md#your-own-sql) next to the generated code.

sqlcj reads SQL with the grammar of PostgreSQL 18, whatever version your server
has. It rejects syntax that is new in PostgreSQL 19. It accepts syntax that is
newer than your server, and the server then rejects the query.

## Sources

You can read from:

- tables of the entry's PostgreSQL schema
- views and materialized views
- `WITH` queries, also `WITH RECURSIVE`
- subqueries with an alias, also `LATERAL`
- the functions `unnest`, `generate_series`, `jsonb_array_elements`, and
  `jsonb_array_elements_text`, with an alias

A `SELECT` can also have no `FROM`. Join sources with `INNER`, `LEFT`, `RIGHT`,
`FULL`, or `CROSS JOIN`, or with a comma. The condition can be `ON`, `USING`, or
`NATURAL`.

- Every source in a query needs its own name. Use aliases to join a table with
  itself.
- A view must be one that sqlcj could analyze as a query. A recursive view is
  rejected.
- In `WITH RECURSIVE`, only the last branch of the `UNION` can refer to the
  query itself. The first branch sets the types, so cast the others to them.
- The columns that `USING` or `NATURAL` joins must have types that
  [set operations](#set-operations) can combine.

### Function sources

```sql
-- name: ListDays :many
SELECT s.day
FROM generate_series(:first::timestamptz, :last::timestamptz, '1 day') AS s(day);
```

| Function | Result |
| --- | --- |
| `unnest(array, ...) AS t(a, b)` | One nullable column for each array, with the type of its elements |
| `generate_series(first, last, step) AS s(n)` | One column that is never null |
| `jsonb_array_elements(value) AS t(item)` | One `jsonb` column that is never null |
| `jsonb_array_elements_text(value) AS t(item)` | One nullable `text` column |

- `generate_series` takes `integer`, `bigint`, or `numeric` values, or
  `timestamp` or `timestamptz` values with an `interval` step. Cast a `date` or
  a `smallint` first. The form with a time zone argument is not supported.
- The column of `generate_series` has the widest type of its arguments. With
  timestamp bounds, it is `timestamptz` if either bound is, else `timestamp`.
- The two JSON functions take `jsonb`. Cast a `json` value first.
- A JSON `null` in the array is the text `null` with `jsonb_array_elements`, and
  a Java `null` with `jsonb_array_elements_text`.
- Without a column list, a JSON element is `t.value`. For the other functions,
  the alias is also the name of the column.

## Projections

A projection is one item of the `SELECT` list. A column always works, with its
own type and [nullness](postgresql-types.md#column-nullness). `*` and `u.*` also
work; see [Result types](generated-code.md#result-types).

For other expressions, sqlcj knows the type of the ones in the tables below. For
any other, state the type with a cast and give it a name:

```sql
-- name: ListUserEmails :many
SELECT id, initcap(email)::text AS title
FROM users;
```

sqlcj does not know the type of PostgreSQL's system columns, such as `ctid`.
Select one with a cast and an alias, as in `ctid::text AS row_id`. A join
condition cannot use one.

A cast result can be null, with two exceptions: a cast of `count(...)`, and a
cast of a column that is never null. A cast of `jsonb` to a number or a `boolean`
can always be null, because PostgreSQL 18 casts a JSON `null` to `NULL`.

### Aggregates

These need no cast, also with `OVER`, as in `count(*) OVER ()`. An alias is
needed only if two results would have the same name.

| Expression | Type | Nullable |
| --- | --- | --- |
| `count(*)`, `count(x)`, `count(DISTINCT x)`, also with `FILTER` | `bigint` | no |
| `sum(x)` | `bigint` for `smallint` and `integer`, `numeric` for `bigint` and `numeric`, else the type of `x` | yes |
| `avg(x)` | `numeric` for whole numbers and `numeric`, `double precision` for `real` and `double precision`, `interval` for `interval` | yes |
| `min(x)`, `max(x)` | The type of `x`, `inet` for `cidr` | yes |
| `string_agg(x, ', ')` for text, also with `DISTINCT` or `ORDER BY` | `text` | yes |
| `array_agg(column)`, also with `DISTINCT` or `ORDER BY` | An array of the type of the column | yes |

- `x` is a column, or an expression whose type sqlcj knows, as in
  `sum(price * quantity)`. For `array_agg`, it must be a column.
- Only `count` works with `FILTER`. The others need a cast then, and so does
  every aggregate with both `FILTER` and `OVER`.
- `min` and `max` do not work for `boolean`, `uuid`, `bytea`, `json`, `jsonb`,
  `macaddr`, and `macaddr8`.
- `array_agg` does not work for arrays, `bytea`, `json`, and `jsonb`, and with
  `OVER`.

### Functions

These need no cast either, and an alias only if two results would have the same
name.

| Expression | Type | Nullable |
| --- | --- | --- |
| `now()` | `timestamptz` | no |
| `current_date` | `date` | no |
| `current_timestamp`, also with a precision | `timestamptz` | no |
| `localtimestamp`, `localtime`, also with a precision | `timestamp`, `time` | no |
| `gen_random_uuid()` | `uuid` | no |
| `concat` | `text` | no |
| `jsonb_build_object` | `jsonb` | no |
| `row_number`, `rank`, `dense_rank`, with `OVER` | `bigint` | no |
| `EXISTS (...)` | `boolean` | no |
| `lower`, `upper`, `trim`, `md5`, `split_part`, `regexp_replace`, `to_char` | `text` | if an argument is |
| `length`, `cardinality` | `integer` | if an argument is |
| `abs` | The type of the argument | if an argument is |
| `round` | `numeric` for `numeric`, `double precision` for every other numeric type, whole numbers included | if an argument is |
| `extract` | `numeric` | if an argument is |
| `date_trunc` | `timestamp`, `timestamptz`, or `interval`; a `date` gives `timestamptz` | if an argument is |
| `to_jsonb` | `jsonb` | if an argument is |
| `nextval` | `bigint` | if an argument is |
| `pg_try_advisory_xact_lock` | `boolean` | if an argument is |
| `coalesce`, `greatest`, `least` | The common type of the arguments | if all arguments are |
| `nullif` | The type of the first argument | yes |
| `jsonb_agg` | `jsonb` | yes |
| `array_length` | `integer` | yes |
| `lag`, `lead`, `first_value`, `last_value`, with `OVER` | The type of the first argument | yes |

- The arguments must be of types that PostgreSQL 16 accepts for the function.
- `lower` and `upper` of a range or multirange of PostgreSQL, such as
  `daterange`, return a bound, which is always nullable. For a range type of your
  own, or an expression such as `lower(nullif(stay, 'empty'))`, add a cast to the
  type of the bounds.
- Without an alias, the result has the column name that PostgreSQL gives it, so
  `trim(name)` gives `btrim`.
- `extract` of some fields, such as `day`, and `to_char` return `NULL` for the
  dates `infinity` and `-infinity`, so the method throws if the result is not
  nullable. `to_char` does the same with an empty format. If this can happen, add a
  cast, which makes the result nullable:
  `extract(day FROM created_at)::numeric AS day`.
- A name with a schema, such as `pg_catalog.lower(name)`, needs a cast.
- An argument can be an expression whose type sqlcj knows, as in
  `round(total * 1.19, 2)`.
- A function that returns `void`, such as `pg_notify`, needs a cast to `text`
  and an alias, in a `:one` query.

### Other expressions

These need an alias but no cast.

| Expression | Type | Nullable |
| --- | --- | --- |
| `'text'`, `1`, `1.5`, `true` | `text`, `integer`, `numeric`, `boolean`; a large whole number is `bigint` or `numeric` | no |
| `IS NULL`, `IS DISTINCT FROM`, `NOT EXISTS` | `boolean` | no |
| `=`, `<>`, `<`, `>`, `<=`, `>=`, `BETWEEN`, `IN (1, 2)`, `LIKE`, `ILIKE`, `~`, `~*`, `AND`, `OR`, `NOT` | `boolean` | if an operand is |
| `@>`, `<@`, `&&`, and the `JSONB` operators `?`, <code>?&#124;</code>, `?&` | `boolean` | if an operand is, and always with an `ARRAY[...]` operand |
| `= ANY`, `<> ALL`, `IN (SELECT ...)` | `boolean` | yes |
| <code>a &#124;&#124; b</code> for text | `text` | if an operand is |
| `+`, `-`, `*`, `/`, `%` for numbers | The wider type of the two; `double precision` if only one is `real` | if an operand is |
| `date - date` | `integer` | if an operand is |
| `date + 1`, `date - 1` | `date` | if an operand is |
| `+` and `-` for other dates, times, and intervals, and an interval `*` or `/` a number | The type that PostgreSQL gives it, such as `interval` for `now() - created_at` | if an operand is |
| `CASE` | The common type of its results | if a result is, or without `ELSE` |
| `(SELECT ...)` with one column | The type of that column | yes |
| `->>`, `#>>` | `text` | yes |
| `->`, `#>` on `jsonb` | `jsonb` | yes |
| `unnest(array_column)` | The type of the array's elements | yes |

`NULL`, `SIMILAR TO`, `IS TRUE`, and `->` on `json` need a cast. So does
arithmetic with a [parameter](queries.md#parameter-types), with a text such as
`'1 day'`, or with an expression whose type sqlcj does not know.

## Predicates

In `WHERE` and `ON`, sqlcj gives your
[parameters their types](queries.md#parameter-types). It supports:

- `=`, `<>`, `<`, `<=`, `>`, `>=`, `BETWEEN`, `IN`, `LIKE`, `ILIKE`, `~`, `~*`,
  `!~`, `!~*`, `IS NULL`, and `IS DISTINCT FROM`
- `= ANY` with a list, and `= ANY` or `<> ALL` of an array column
- the array and `JSONB` operators of the table above
- `EXISTS` and `IN` with a subquery
- `AND`, `OR`, `NOT`, and parentheses

### Which names sqlcj checks

sqlcj checks every table, alias, and column in your query, in every clause and
every subquery. A wrong name stops the build. For this query:

```sql
-- name: ListUsers :many
SELECT * FROM users ORDER BY nmae;
```

the message is:

```text
sqlcj: /app/sql/users.sql:1: Invalid query 'ListUsers': Column not found in sources users: nmae. Did you mean 'name'?
```

A name that two tables of the query share is rejected too, if PostgreSQL cannot
tell which one you mean.

Letter case counts as in PostgreSQL. A name without double quotes is read in
lower case, so `User` does not name a table that you created as `"User"`. Write
the quotes in the query too.

sqlcj accepts a wrong name in the places below. In most of them, your schema
files do not tell it which names exist:

- the columns of a sequence, of a table that `SELECT INTO` creates, and of a view
  that you rename or whose column you rename
- a sequence named like the one of a serial column, such as `users_name_seq`, if
  `users` has a column `name` that is not serial
- a table of another PostgreSQL schema, a table whose name starts with `pg_`,
  and their columns
- the columns of a function in `FROM`, such as `jsonb_each`, if it is not in the
  [list of sources](#function-sources), and of `unnest` if its array may hold
  rows
- the columns of a `WITH` query with `SEARCH` or `CYCLE`, inside a subquery
- the columns of a view that takes all columns of one of these
- a function that you write like a column, such as `u.initials`, and any name
  after the alias of a function in `FROM` that returns single values, such as
  `n.total` for `generate_series(1, 3) n`
- a field of a column or a row, such as `(u).nmae`, or `address.ctiy` in `SET`
- a name in `ORDER BY` that two results have, if sqlcj cannot tell whether they
  are the same value
- the letter case of a PostgreSQL schema, such as `"PUBLIC".users`
- the names `old` and `new` in `RETURNING`, as in `(old.name)::text AS n`.
  PostgreSQL 18 has them, and earlier versions reject them. sqlcj does check the
  column after them
- the name of a window, a constraint, or a cursor

sqlcj checks names, not everything about a query. It does not check:

- function names, as in `WHERE lowr(name) = 'ada'`
- the types in an expression or a comparison, as in `WHERE name = 1`
- the rules of `GROUP BY`, as in `SELECT id, name FROM users GROUP BY name`

PostgreSQL rejects these when the query runs.

> [!TIP]
> To find them earlier, run
> [`verify`](../guides/checking-in-ci.md#check-the-queries-against-postgresql),
> or run each query once in a [test](../guides/testing.md).

## Sorting, limits, and grouping

- `ORDER BY`, `LIMIT`, and `OFFSET` are supported.
- `GROUP BY`, `HAVING`, `DISTINCT`, `WINDOW`, and `FOR UPDATE` run as you wrote
  them. sqlcj checks [the names](#which-names-sqlcj-checks) in them. PostgreSQL
  checks the rest when the query runs, or when you run
  [`verify`](../guides/checking-in-ci.md#check-the-queries-against-postgresql).
- With `ROLLUP`, `CUBE`, and `GROUPING SETS`, a grouped column can be null in the
  result, because PostgreSQL returns `NULL` for it in a total row. A column that
  every grouping set lists keeps its own nullness.

## Set operations

`UNION`, `INTERSECT`, and `EXCEPT` work, also with `ALL`. The first branch names
the result columns.

- Every branch has the same number of columns.
- The types of a column must be equal, or both numeric, both text, or both
  `date`, `timestamp`, or `timestamptz`. sqlcj uses the wider type. Otherwise,
  add a cast.
- A column of a `UNION` can be null if it can be null in one branch. For
  `INTERSECT` it must be nullable in both, and for `EXCEPT` the first branch
  decides.

## Writes

```sql
-- name: SaveUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
ON CONFLICT (email) DO UPDATE SET name = EXCLUDED.name
RETURNING *;
```

| Statement | Supported |
| --- | --- |
| `INSERT` | A list of columns, then one or more `VALUES` rows or a `SELECT`. `ON CONFLICT` with column names or `ON CONSTRAINT`, and `DO NOTHING` or `DO UPDATE` |
| `UPDATE` | `SET` with one column in each assignment, `FROM`, `WHERE` |
| `DELETE` | `USING`, `WHERE` |
| `RETURNING` | `*`, `u.*` for the table you write to, columns, and casts with an alias |

- A write can start with `WITH`. The `WITH` queries can read, or
  [write](#writes-inside-with).
- In `RETURNING`, a function or a literal needs a cast and an alias.
- With `FROM` or `USING`, write `RETURNING u.*` instead of `RETURNING *`.
  Columns of the other tables can follow by name.

### Writes inside `WITH`

One query can change several tables:

```sql
-- name: ArchiveInactiveUsers :many
WITH archived AS (
    DELETE FROM users WHERE active = false RETURNING id, name
)
INSERT INTO archived_users (id, name)
SELECT id, name FROM archived
RETURNING id, name;
```

- An `INSERT`, `UPDATE`, or `DELETE` can stand in the `WITH` at the start of the
  query, before any of the four statements. PostgreSQL allows it in no other
  `WITH`, such as one in a subquery.
- `RETURNING` makes the write readable, like a `SELECT` with these columns.
  Without it, the write runs, but nothing can read from it.
- All parts see the tables as they were before the query. Here, a `SELECT` from
  `users` would still find the deleted users. Only `RETURNING` shows what a write
  changed.
- The order of the writes is open, so do not change one row in two parts.
- With `:exec`, the method returns the number of rows that the main statement
  changed, without those of the writes inside `WITH`.

## What is unsupported

sqlcj rejects these. The message says what to write instead, if there is a way:

- every other statement, such as `MERGE`, `TRUNCATE`, `VALUES`, `TABLE`,
  `EXPLAIN`, and DDL
- a table of another PostgreSQL schema than the entry's
  [`namespace`](configuration.md#fields), system tables included
- other functions in `FROM`, `ROWS FROM`, `WITH ORDINALITY`, and `TABLESAMPLE`
- a column list on the alias of a subquery, as in `(SELECT ...) AS t(a)`
- `VALUES` in `FROM`; write `(SELECT 1 AS id UNION ALL SELECT 2) AS t`
- the `JSONB` operator `@?`; write `jsonb_path_exists(data, '$.name')`
- a write in any `WITH` but the one at the start of the query, and the `SEARCH`
  and `CYCLE` clauses
- `INSERT` without a list of columns, `DEFAULT VALUES`, and a `UNION` directly
  as the source of an `INSERT`; put the `UNION` in a subquery
- `ON CONFLICT` with an expression
- `SET (a, b) = (1, 2)`
- a write to a view
- a [parameter](queries.md#parameter-types) or a [projection](#projections)
  whose type sqlcj does not know and you did not cast
- a query that uses a column of a
  [type without a Java type](postgresql-types.md#types-without-a-java-type)

Some SQL is neither checked nor rejected, such as an unusual clause in a
supported statement. It reaches the database as you wrote it, but sqlcj does not
promise that it keeps working.

sqlcj also has no macros and no way to build SQL at run time. For optional
filters, use a [nullable parameter](queries.md#parameter-nullness).

Limits of the schema files are in
[Rejected statements](schema-input.md#rejected-statements).
