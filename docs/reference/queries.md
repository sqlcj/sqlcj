---
description: Write SQL query files for sqlcj, and see which Java parameters your placeholders become.
---

# Queries

Use this page to look up how to write a query file and which Java parameters
your placeholders become.

A query file is SQL in which each query starts with a header:

```sql
-- name: FindUserByEmail :optional
-- Finds the user with this email address.
SELECT *
FROM users
WHERE email = :email;
```

This gives the method `Optional<UsersRow> findUserByEmail(String email)`.

## Header

The header is `-- name:`, the query name, and an annotation. It must start at
the beginning of the line. One option,
[`params`](#one-record-for-all-parameters), may follow the annotation.

- Every SQL statement needs a header. SQL without one is an error, also before
  the first header, and sqlcj then writes no code.
- A query ends where the next header starts.
- A line that starts with `-- name:` is always a header. If its name or
  annotation is missing or wrong, it is an error.
- A line that is almost a header, such as `--name: FindUserByEmail :optional`,
  `-- name FindUserByEmail :optional`, or one with a space before `--`, is an
  error.
- A query name is unique in its file. Two queries must not give the same method
  name, as `GetUser` and `getUser` would.
- The methods have the order of the queries in the file.

> [!WARNING]
> One query is one statement. sqlcj rejects a query with a second one, because
> the method would run both.

## Annotations

The annotation says what the method returns:

| Annotation | Use it for | The method returns |
| --- | --- | --- |
| `:one` | `SELECT`, or a write with `RETURNING` | One result. No row, or more than one, throws `QueryCardinalityException`. |
| `:optional` | `SELECT`, or a write with `RETURNING` | An `Optional`. More than one row throws `QueryCardinalityException`. |
| `:many` | `SELECT`, or a write with `RETURNING` | A `List`, which is empty if there is no row. |
| `:exec` | A write without `RETURNING` | The number of affected rows, as an `int`. |
| `:batchexec` | A write without `RETURNING` | One number for each element of the batch, as an `int[]`. |

In a query with [writes inside `WITH`](supported-sql.md#writes-inside-with), the
main statement after the `WITH` decides the annotation and the number of affected
rows.

[Result types](generated-code.md#result-types) says which type a row becomes.

## Comments

The lines that start with `--` directly under the header are the query's
comment. They become the Javadoc of the method, and they stay in the SQL that
runs.

The SQL that runs ends at the query's last `;`, so a comment after it does not
run.

Other comments can stand anywhere, also before the first header. To switch off a
query, put it with its header into `/* ... */`:

```sql
/*
-- name: ListUsers :many
SELECT *
FROM users;
*/
```

## Placeholders

Write a parameter as `:name`:

```sql
-- name: RenameUser :exec
UPDATE users
SET name = :name
WHERE id = :id;
```

This gives `int renameUser(String name, Long id)`.

- A name has ASCII letters, digits, and underscores, and does not start with a
  digit. `:term` and `:Term` are two parameters.
- The same name can occur more than once. It is one parameter.
- PostgreSQL's `$1`, `$2` also work. The numbers start at 1 and have no gaps.
  The Java parameter takes the name of its column, `limit`, `offset`, or else
  `param1`.
- One query uses either `:name` or `$1`, not both. A plain `?` is rejected.
- In an array slice such as `tags[1:n]`, the colon is part of the slice. For a
  parameter in a subscript, write `tags[(:n::integer)]`.

### Parameter order

The Java parameters have the order in which their names first occur in the
query. With `$1`, they have the order of the numbers.

`renameUser` above takes the name first, because `:name` comes before `:id`. If
you write `SET name = $2 WHERE id = $1`, the ID comes first.

### The same expression twice

PostgreSQL reads each use of a parameter as a parameter of its own. If you group
by an expression with a parameter and write the expression again, PostgreSQL
sees two different expressions. Write the position instead:

```sql
-- name: CountUsersByPeriod :many
SELECT date_trunc(:unit::text, created_at) AS period, count(*)
FROM users
GROUP BY 1
ORDER BY 1;
```

- sqlcj rejects the second expression in `SELECT`, `HAVING`, `ORDER BY`, a
  window, and `grouping(...)`. It also rejects it in `ORDER BY` with
  `SELECT DISTINCT`, `DISTINCT ON`, or an aggregate such as
  `string_agg(DISTINCT ...)`.
- If you group by a value without a column, such as `:label::text`, and a grouping
  set leaves it out, as with `ROLLUP`, sqlcj rejects the second one as a whole
  result, as a whole item of `ORDER BY`, and as a whole item of `ORDER BY` or
  `PARTITION BY` in a window. It always rejects it in `grouping(...)`. To sort by
  such a value, use a subquery as in the next point: before version 18, PostgreSQL
  ignores its position in `ORDER BY`.
- Where a position does not work, as in `HAVING`, compute the value once in a
  subquery:

  ```sql
  -- name: CountUsersByInitial :many
  SELECT initial, count(*)
  FROM (SELECT lower(left(name, :length::int))::text AS initial FROM users) u
  GROUP BY initial
  HAVING initial <> 'a';
  ```

- The expression may stay if you also group by its columns or by the primary key
  of their table. With `GROUPING SETS` of which each writes the expression again, it
  must be a position in every set.
- The column that `USING` merges is the one of the left table, of the right table
  for a `RIGHT JOIN`, and of neither for a `FULL JOIN`. Group by `users.id` if you
  mean that primary key.
- sqlcj does not look inside a function that it does not know, and not inside every
  subquery, such as one in `SET name = (SELECT ...)`.
  [`verify`](commands.md#verify) finds such a query.

## Parameter types

A parameter gets its type from the place where you use it:

| Place | Type |
| --- | --- |
| Compared with a column: `=`, `<>`, `<`, `<=`, `>`, `>=`, `IS DISTINCT FROM`, `BETWEEN`, `IN (:a, :b)` | The type of the column |
| Written to a column by `INSERT` or `UPDATE` | The type of the column |
| `column = ANY(:list)` | A `List` of the type of the column |
| `:value = ANY(array_column)`, `:value <> ALL(array_column)` | The type of the array's elements |
| Compared with an array or `JSONB` column by `@>`, `<@`, `&&` | The type of the column |
| Pattern of `LIKE`, `ILIKE`, `~`, `~*`, `!~`, or `!~*` on a text column | `String` |
| Right side of the `JSONB` operator `?` | `String` |
| Right side of the `JSONB` operators <code>?&#124;</code> and `?&` | `List<String>` |
| Compared with a `->>` or `#>>` JSON value | `String` |
| Added to, subtracted from, multiplied with, or divided by a numeric column, in a comparison such as `total * :factor > 100`, or in `SET` | The type of the column |
| Compared with an aggregate of a column in `HAVING` | The type of the aggregate |
| `LIMIT`, `OFFSET` | `Integer` |
| Argument of a function such as `lower(:text)` or `pg_try_advisory_xact_lock(:key)` | The type of the argument |

Everywhere else, add a cast:

```sql
-- name: SearchUsers :many
SELECT *
FROM users
WHERE name ILIKE '%' || :term::text || '%';
```

- A cast wins over the place, so `LIMIT :size::bigint` gives a `Long`.
- One typed place is enough. Every other use of the same parameter gets that
  type too, and sqlcj writes the cast there for you.
- Two places that give one parameter different types are an error. Write the same
  cast at both places, or use two parameters.
- A comparison of that type with a value that PostgreSQL cannot compare it with is
  an error. In `host(address) = :ip OR address = :ip`, the parameter is an `INET`,
  but `host` returns a text. Write both casts:
  `host(address) = :ip::text OR address = :ip::inet`. If the two types have
  different Java types, or one is a `CHAR(n)`, use two parameters.
- A text that you compare with a parameter must be a value of its type. In
  `:status = '' OR status = :status`, the `''` is an error if `status` is an enum
  or a number. Pass `null` and write `:status IS NULL` instead.
- A parameter without a type is an error. The message shows the cast to add, and
  one run reports the missing casts of a query together.
- `NOT LIKE` and `NOT ILIKE` need the cast, as in `name NOT LIKE :term::text`.
- Arithmetic with a column needs the cast in every other place, such as the list
  of `SELECT`, `ORDER BY`, a function call, `BETWEEN`, and `IN`, as in
  `ORDER BY total * :factor::numeric`.
- A comparison with a function call or a subquery needs a cast, as in
  `lower(name) = :name::text`.

For a list of values, use `= ANY`:

```sql
-- name: ListUsersByIds :many
SELECT *
FROM users
WHERE id = ANY(:ids);
```

This gives `List<UsersRow> listUsersByIds(List<@Nullable Long> ids)`.
For the opposite, write the cast: `id <> ALL(:ids::bigint[])`.

> [!WARNING]
> `IN (:ids)` is a list with one value.

## Parameter nullness

A parameter accepts `null` only where `null` has a meaning. That is so if at
least one use of the parameter is:

- tested with `IS NULL` or `IS NOT NULL`
- a side of `IS DISTINCT FROM` or `IS NOT DISTINCT FROM`
- an argument of `COALESCE` or `NULLIF`
- the whole value written to a nullable column by `INSERT ... VALUES`,
  `UPDATE ... SET`, or `ON CONFLICT ... DO UPDATE SET`

Such a parameter has the annotation `@Nullable`. This query uses the first case
to make a filter optional:

```sql
-- name: FilterUsers :many
SELECT *
FROM users
WHERE (:name::text IS NULL OR name = :name)
ORDER BY id;
```

- Every other parameter rejects `null` before the SQL runs. It throws a
  `NullPointerException` with the message
  `Parameter 'email' of query 'FindUserByEmail' in UserRepository must not be null`.
- A `NOT NULL` column with a default still needs a value if you list it in the
  `INSERT`. Leave the column out to use the default.
- A value in the `SELECT` of an `INSERT ... SELECT` does not accept `null`.
- A list itself does not accept `null`, unless a case above applies. Its
  elements can be `null`, because a PostgreSQL array can hold `NULL`.

## One record for all parameters

Add the option `params` to pass all parameters as one record:

```sql
-- name: CreateUser :one params
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;
```

The method takes a record, which is nested in the repository and has a builder:

```java
UsersRow user = userRepository.createUser(
    UserRepository.CreateUserParams.builder()
        .name("Ada Lovelace")
        .email("ada@example.com")
        .build());
```

- The record has the same names, types, nullness, and order as the parameters
  would have. You can also call its constructor.
- The constructor and `build()` reject a missing value with the message above.
- `params` is an error on a `:batchexec` query, on a query without parameters,
  and on a query with a parameter group.

## Parameter groups

A group puts some parameters into a record that several queries share. Write
`:group.field`:

```sql
-- name: ListUsers :many
SELECT *
FROM users
ORDER BY id
LIMIT :page.size
OFFSET :page.offset;
```

The record is named after the group:

```java
List<UsersRow> users = userRepository.listUsers(new UserRepository.Page(20, 0));
```

- Every query of the entry that uses the group must use the same fields, with
  the same types and nullness. The order can differ.
- A query can have several groups, and plain `:name` parameters beside them.
- The record has a builder too. A missing field throws a `NullPointerException`
  with the message `Field 'size' of UserRepository.Page must not be null`.
- A group has one level: `:a.b.c` is an error.
- A group is an error in a `:batchexec` query.

## Batches

A `:batchexec` query runs once for each element of a list, as one JDBC batch:

```sql
-- name: InsertUsers :batchexec
INSERT INTO users (name, email)
VALUES (:name, :email);
```

```java
int[] counts = userRepository.insertUsers(List.of(
    new InsertUsersParams("Alan Turing", "alan@example.com"),
    new InsertUsersParams("Edsger Dijkstra", "edsger@example.com")
));
```

- The result has one number for each element, in the order of the list. It is
  the number the driver reports, which can be `Statement.SUCCESS_NO_INFO`.
- An empty list runs nothing and returns an empty array.
- A `null` list or element throws a `NullPointerException` before the SQL runs.
- Outside a transaction, the batch is a transaction of its own. If one element
  fails, none is stored.

### Many rows in one statement

An `INSERT` over `unnest` writes many rows in one statement. It takes one list
for each column:

```sql
-- name: ImportUsers :exec
INSERT INTO users (name, email)
SELECT *
FROM unnest(:names::text[], :emails::text[]) AS t(name, email);
```

This gives
`int importUsers(List<@Nullable String> names, List<@Nullable String> emails)`.
The first elements of the lists are one row, the second ones the next.

- The lists must have the same length. PostgreSQL fills a shorter one with
  `NULL`.
- With `:many` and `RETURNING`, the query returns the new rows. A `:batchexec`
  query cannot do that.
- The database, not sqlcj, rejects a `null` element for a `NOT NULL` column.
- A column that is itself an array does not work this way, because `unnest` also
  expands the inner arrays.
