# Queries

This document defines the query contract of sqlcj: the named-query file format,
the accepted SQL shapes, how parameters are ordered and bound, and the Java that
each query generates.

Related documents:

- [Configuration](configuration.md) owns `sqlcj.yaml`, path resolution, and the
  rules that turn a SQL name into a Java name.
- [PostgreSQL Support](postgresql.md) owns the schema snapshot, the column
  types, the null contract, and the runtime connection contract.
- [Quickstart](quickstart.md) runs the whole path end to end.

## Query Sources

A `sql[].queries` file is a plain SQL file in which every statement is preceded
by a sqlcj header:

```sql
-- name: GetAuthor :one
-- Reads one author by id.
SELECT id, name, bio
FROM authors
WHERE id = $1;
```

- A header line starts with `-- name:` and contains the query name and the
  query annotation, separated by whitespace, and may carry one option after the
  annotation.
- A query owns every following line until the next header or the end of the
  file. The statement's trailing `;` is part of the query.
- The lines directly under the header that begin with `--` at the first column
  are the query's **comment**, up to the first line that does not, so a blank
  line ends them. Each is read without its `--` and one following space, and a
  bare `--` is an empty line. A comment written above a header belongs to the
  query before it, because a query owns every line up to the next header, and a
  comment written between SQL lines stays where it is written.
- Query order inside a file is preserved, and it is the order of the methods of
  the generated repository.
- A query name must be unique inside its own query source. Two configuration
  entries may use the same query name, because each entry generates its own
  repository.
- The one accepted option is `params`, written as the header's third token, as
  in `-- name: CreateOrder :one params`. It asks for the query's parameters as
  one generated record, which
  [One record for a query's parameters](#one-record-for-a-querys-parameters)
  states. A header of more than three tokens is unparsable.
- An unparsable header, an unknown annotation, an unknown option, a duplicate
  name, and a header without SQL are all rejected. Each rejects its own query
  alone, at its header line, and the lines up to the next header are skipped, so
  one run reports every rejected header of the file. An unknown annotation names
  the accepted annotations and the closest one, as in
  `/home/dev/project/sql/queries.sql:12: Invalid query source: Unknown query
  annotation ':mnay'; did you mean ':many'? Use one of :one, :optional, :many,
  :exec, :batchexec`, and an unknown option names the accepted option the same
  way, as in `Unknown query option 'parms'; did you mean 'params'? Use params`
  and `Unknown query option 'struct'. Use params`.
- The `params` option is rejected where sqlcj cannot honor it: on a
  `:batchexec` query, by the query parser, as `The query option 'params' has no
  effect on a :batchexec query, which already takes one parameter record per
  row; remove it`, and, in analysis and so at the query's own header line, on a
  query that binds no parameter, as `The query option 'params' has no effect on
  a query that binds no parameter; remove it`, and on a query that uses a
  parameter group, as `A query with the option 'params' cannot use the
  parameter group placeholder :page.size, because its parameters are already one
  record; write a plain named placeholder, such as :size`.

The generated method documents its query, so that hovering over it in an IDE
shows what it does: the comment lines, then the query's SQL as the source
writes it, without those comment lines and inside a `<pre>` block, then
`Defined at <path>:<line>`, where the path is the query file relative to the
directory of the configuration file, with `/` between its name elements, and
the line is the header's. A query without a comment documents its SQL and its
location alone. The statement the database executes is unchanged and still
carries the query's comment lines.

After that text, the method documents what it binds, returns, and raises, so
that `javadoc` reports no missing tag over a generated tree:

- one `@param` per method parameter, in the order the method takes them: the
  placeholder a plain parameter binds, as in `the value of <code>$1</code>`;
  every placeholder of the group a group record holds, as in `the values of
  <code>:page.size</code> and <code>:page.offset</code>`, joined with a final
  `and`; the whole parameter list of a query with the `params` option; and the
  executions of a `:batchexec` method's list;
- one `@return` stating what the cardinality returns: the one row of a `:one`,
  the row of an `:optional` or empty when there is none, every row of a `:many`
  in the order the database returns them or an empty list, the affected-row
  count of an `:exec`, and the count the driver reports for each element of a
  `:batchexec` list. A result that is one column's value names that column;
- one `@throws QueryCardinalityException` on a `:one` method, for no row and for
  several, and on an `:optional` method, for several, each naming the Spring
  exception the [Spring Boot starter](spring.md) raises in its place. The tag
  names the runtime type as every generated line names a type: by its simple
  name, imported, and in full where a generated enum of that name takes it.

Every generated record carries a Javadoc of its own too: a one-sentence
description — the method that returns it, the method whose parameters it
holds, the one execution of a batch it holds, or the parameter group it is —
and one `@param` per component, naming the result column it reads, the source
whose row it holds, or the placeholder it binds. A shared row record keeps its
`Generated by sqlcj.` and `Table: <table>` text and gains the same tags.

The comment, the SQL, the path, and every name a tag writes are plain text,
never Javadoc markup: `&`, `<`, `>`, `@`, `\`, and `*/` are written as `&amp;`,
`&lt;`, `&gt;`, `&#64;`, `&#92;`, and `*&#47;`, so that the text renders as it
is written and `javadoc` reports no error, while `{` and `}` stand as they are
written, because an inline tag starts with a brace followed by an `@`. No tag
writes a `{@link}`, because the type a tag could link is already linked by the
signature.

A diagnostic that reports a name sqlcj does not know — an annotation, a table,
or a column — suggests the closest name it knows, by one rule: the smallest edit
distance, the number of single-character insertions, deletions, and
substitutions, compared without regard to case, at most `2` and smaller than the
length of the written name. A tie is decided by the order the candidates are
declared in, so the suggestion is deterministic, and a written name no candidate
is close to keeps its diagnostic unchanged.

## Annotations and Cardinality

sqlcj accepts five annotations. Any other annotation is rejected.

| Annotation | Accepted statements | Generated return type | Result when no row matches | Result when several rows match |
| --- | --- | --- | --- | --- |
| `:one` | `SELECT`, or a write with `RETURNING` | the result type: the generated result record, a row record, or the value of a single non-null column | `QueryCardinalityException` | `QueryCardinalityException` |
| `:optional` | `SELECT`, or a write with `RETURNING` | `Optional<`result type`>` | `Optional.empty()` | `QueryCardinalityException` |
| `:many` | `SELECT`, or a write with `RETURNING` | `List<`result type`>` | an empty list | every row |
| `:exec` | `INSERT`, `UPDATE`, `DELETE` without `RETURNING` | `int` affected-row count | `0` | the affected-row count |
| `:batchexec` | `INSERT`, `UPDATE`, `DELETE` without `RETURNING`, executed once per batched row | `int[]`, one affected-row count per batched row | `0` in that row's own position | the affected-row count of each row |

The annotation and the statement must agree:

- a `SELECT` must be `:one`, `:optional`, or `:many`,
- a write without `RETURNING` must be `:exec` or `:batchexec`,
- a write with `RETURNING` must be `:one`, `:optional`, or `:many`; a batch
  returns no row, so `:batchexec` must not carry `RETURNING`.

A top-level `SELECT` that projects an unqualified, unquoted, uncast call of one
of the built-in functions PostgreSQL declares as returning `void` —
`pg_advisory_lock`, `pg_advisory_lock_shared`, `pg_advisory_xact_lock`,
`pg_advisory_xact_lock_shared`, `pg_advisory_unlock_all`, `pg_notify`, and
`pg_sleep` — is rejected before that agreement is checked, so the same
diagnostic holds under every annotation:

```text
<call> returns void, which no result column holds; declare the query :one and select the call as text, such as <call>::text AS <alias>
```

It names the first such item the projection writes, the call as the query writes
it, and the query's own alias, or `<alias>` where it writes none. The rule reads
the top-level statement's own projection, at any parenthesis depth and with or
without `WITH` and `FROM`, so a set operation, a `WITH` body, a subquery, and a
call that is cast, nested in an expression, qualified, or quoted keep the
diagnostics their own forms state. The named read works:

```sql
-- name: LockOrder :one
SELECT pg_advisory_xact_lock(:key::bigint)::text AS locked;
```

PostgreSQL reads a `void` result as the empty string, so the caller ignores the
value and the lock is taken for the transaction.

The three result annotations differ only in how many rows they accept:

- `:one` returns exactly one row. It raises
  `org.sqlcj.runtime.QueryCardinalityException` when the query returned no row
  and when it returned more than one.
- `:optional` returns at most one row, as `Optional.empty()` or
  `Optional.of(row)`. It raises the same exception when the query returned more
  than one row.
- `:many` returns every row in the order the database produced it, and an empty
  list when there was none.

A cardinality check runs after the statement has executed, so a returning write
that fails its check has already changed the database. The application controls
whether that change is kept, by running the write on a caller-owned connection
and rolling back. The exception messages are listed in
[PostgreSQL Support](postgresql.md#connection-ownership-and-transactions).

A statement the database refused raises the exception of the runtime that names
what went wrong: `UniqueViolationException`, `ForeignKeyViolationException`,
`NotNullViolationException`, and `CheckViolationException`, their parent
`ConstraintViolationException` for any other constraint violation,
`TransactionConflictException` for a serialization failure or a deadlock, and
`QueryTimeoutException` for a cancelled statement. Each one is a
`QueryExecutionException`, as is a plain failure no SQLSTATE names, and each
carries the `SQLException` as its cause and reports its SQLSTATE through
`sqlState()`. A column or value the model states non-null that the database
returns as SQL `NULL` fails where it is read, as a plain
`QueryExecutionException` whose `sqlState()` is `null`, because no database
reported that failure, and a `null` passed to a non-null parameter raises
`NullPointerException` before any statement runs, as
[Parameter nullness](#parameter-nullness) states. Nullness is the model's: a
column a null-extended source
contributes on its own is nullable however its table declares it, so it keeps
its plain read and reads back as `null`, while a whole row such a source
contributes is instead the nullable component, guarded by `SqlRow.isNull`,
whose own `NOT NULL` columns are read through `NotNullColumn` inside that
guard. The exception a given SQLSTATE raises, the failures that stay plain, and
that read's own message are listed in
[Connection Ownership and Transactions](postgresql.md#connection-ownership-and-transactions).

## Names

A query writes a table, a column, and an alias unquoted wherever PostgreSQL
itself accepts it unquoted, which is every word that is no PostgreSQL keyword,
such as `settings` or `uuid`, and every keyword its `pg_get_keywords()` lists in
category `U` or `C`, such as `prior`, `position`, and `day`; see
[Names](postgresql.md#names) for the rule and for the schema statements it holds
in. In a read and in a write alike, such a word is read as a name:

- as an unqualified column reference, in a projection, a predicate, a
  `GROUP BY`, an `ORDER BY`, an `INSERT` column list, an `UPDATE` assignment,
  and a `RETURNING` item, as in
  `SELECT settings FROM events WHERE settings = $1`,
- as a qualified column reference and as the qualifier itself, as in
  `SELECT e.day FROM events e` and `SELECT settings.id FROM events settings`,
- as a table reference, as in `SELECT id FROM settings` and
  `UPDATE settings SET settings = $1`,
- as a table alias, written with `AS` or without it, as in
  `FROM events settings` and `FROM events AS settings`,
- as a column alias written with `AS`, as in `SELECT id AS settings`.

Four positions read fewer of those words as names. In a `WITH` name, in a
derived table's alias written without `AS`, and in a column alias written
without `AS`, only a word sqlcj's own SQL parser reserves, such as `settings` or
`prior`, stays a keyword; every other unreserved word, such as `comment`,
`uuid`, or `position`, is read as a name there as well. The fourth is one of
`year`, `month`, `day`, `hour`, `minute`, and `second` selected or returned with
an alias written without `AS`, as in `SELECT day d`, which the parser reads as a
date unit. Each of those is rejected naming the word as the query writes it:

```text
Cannot read settings as a name here; quote it as "settings", or qualify a column as <table>.settings
```

Quoting the word works in each of them, as in `SELECT id "settings"`,
`FROM (SELECT id FROM events) "settings"`,
`WITH "settings" AS (SELECT id FROM events)`, and `SELECT "day" d`. The quoted
form is lower case, because PostgreSQL folds an unquoted name to lower case, so
a word written `Settings` is quoted `"settings"`. A column reference may be
qualified by its table instead, as in `SELECT e.day d FROM events e`; an alias
and a `WITH` name can be qualified by nothing, so there quoting is the fix.

The words PostgreSQL itself reserves, which are the 101 words its
`pg_get_keywords()` lists in category `R` or `T`, must be quoted in a query as
in PostgreSQL, so a column named `user`, `order`, `group`, or `limit` is written
`"user"`, `"order"`, `"group"`, or `"limit"`, and is then read as any other
name. The diagnostic above names only a word PostgreSQL does not reserve; a
query the parser cannot read for any other reason keeps the parser's own token
message, such as `Encountered unexpected token: "AND"`. The whole list is in
[Names](postgresql.md#names), which also states the one `current` exception.

## Reads

A `SELECT` query is analyzed against the schema snapshot of its own
configuration entry.

### Sources

- A `SELECT` may omit `FROM`, wherever sqlcj analyzes a plain `SELECT`: at the
  top level, in a branch of a set operation, as a `WITH` body, as a subquery or
  a `LATERAL` source, and in a predicate subquery. It is then analyzed over no
  source at all, as PostgreSQL reads one row of the written values, so a
  sequence value and an advisory lock are read as:

  ```sql
  -- name: NextOrderNumber :one
  SELECT nextval('order_number_seq')::bigint AS next;

  -- name: TryLockOrder :one
  SELECT pg_try_advisory_xact_lock(:key::bigint)::boolean AS locked;
  ```

  Its projection, `WHERE`, `GROUP BY`, `HAVING`, and pagination follow the rules
  every read's do, and a column reference resolves only through an enclosing
  level, so a `LATERAL` body and a predicate subquery read the outer query's
  columns there and every other such `SELECT` names no column at all. The query
  reads no table, so it returns no shared row record; the cast result column of
  each read above is nullable, so each returns its own result record. A bare
  `*` has no source to expand and is rejected, as
  [Unsupported Queries](#unsupported-queries) states, while a `qualifier.*`
  written in such a read's projection keeps the
  `Unknown source qualifier in query: <q>` its qualifier states.
- The `FROM` item must be a table of that schema, a `WITH` clause in scope, or a
  subquery, optionally with an alias and optionally `LATERAL`. A doubly
  parenthesized source, such as `FROM ((SELECT ...)) s`, is rejected as
  `Only table sources are supported.`, and
  `Only table join sources are supported.` where a join states it.
- A source that calls a function, such as `FROM unnest(:ids::bigint[]) AS u(id)`
  or `FROM pg_catalog.generate_series(1, 3) AS g(n)`, is no modeled source at
  all and is rejected. The rule holds in every source position: a read's `FROM`,
  a `JOIN`, a `LATERAL` call, a `ROWS FROM (...)` list, which names its first
  function, an `UPDATE ... FROM`, a `DELETE ... USING`, and the `FROM` of an
  `INSERT ... SELECT`, inside a `WITH` body and a subquery source as well as at
  the top level. The diagnostic names the function as the query writes it,
  qualifier included, and its advice follows that name, which it recognizes only
  as an unquoted, unqualified name compared ignoring case:

  - `unnest` is rejected as
    `<f>(...) is a function source, which sqlcj does not model; insert many rows
    with a :batchexec INSERT ... VALUES query, or match a list with
    id = ANY(:ids).` To insert many rows, write a `:batchexec` `INSERT` of
    `VALUES`, as [Batch writes](#batch-writes) states; to match a list, write
    `id = ANY(:ids)`, as [Predicates](#predicates) states.
  - `generate_series` is rejected as
    `<f>(...) is a function source, which sqlcj does not model; write the series
    as a recursive WITH query, such as WITH RECURSIVE series (n) AS (SELECT
    1::integer UNION ALL SELECT (n + 1)::integer FROM series WHERE n < 10)
    SELECT n FROM series.` Both terms of that example state `integer`, which
    PostgreSQL requires of a recursive term and sqlcj reads the column's type
    from, so it analyzes and runs as written, as
    [Recursive CTEs](#recursive-ctes) states.
  - Every other function, a qualified or quoted name such as
    `pg_catalog.generate_series` or `"unnest"` included, is rejected as
    `<f>(...) is a function source, which sqlcj does not model; a source must be
    a table, a view, a WITH query, or a subquery.`

  An `unnest(...)` call written in the projection of an `INSERT ... SELECT`, as
  [Writes](#writes) documents for `CreateTeamMemberships`, is no source and
  stays accepted.
- A `FROM` or `JOIN` source whose unqualified name matches a `WITH` clause in
  scope reads that clause and not the table of the same name, as PostgreSQL
  resolves it, matched case-insensitively and taking the innermost declaration
  of that name. A schema-qualified name always names a table.
- A `WITH` clause and a subquery source are **derived sources**: the source's
  columns are the result columns of its own `SELECT`, in order, with the names,
  types, enum types, arrays, and nullability that `SELECT` states. A derived
  source returns no shared `<TableName>Row` record, so `SELECT * FROM <name>`
  over one returns this query's own result record even when the source is named
  like a table, and every column of a null-extended derived source is
  nullable, as it is for a null-extended table.
- The body of a derived source is analyzed exactly like a top-level `SELECT`:
  it is classified inside its own parentheses, so a set operation there is
  analyzed as [Set operations](#set-operations) states and the source's columns
  are the ones those rules resolve, while another statement form is rejected
  with the statement diagnostic; its sources resolve and its joins follow the
  join rules; its projection follows the projection rules,
  including the rejection of a computed item without a cast and an alias; and
  its `ON`, `WHERE`, `LIMIT`, and `OFFSET` placeholders are typed by those
  clause rules, so `WHERE total = $1` inside a `WITH` body needs no cast.
- A subquery source requires an alias,
  `A subquery in FROM requires an alias, such as (SELECT ...) AS recent.`, and
  sees no source of the query around it, as PostgreSQL scopes a subquery that is
  not `LATERAL`.
- A `LATERAL` subquery is that same derived source, with the same alias and
  column-list rules, except that its body reads, as the one level enclosing it,
  the sources of its own clause written before it: the earlier join groups and,
  unless a `RIGHT` or a `FULL` join joins it, the earlier sources of its own
  group, the column a `USING` list or `NATURAL` merged there included; beyond
  that level come the levels enclosing its own query, so a `LATERAL` source
  inside a predicate subquery also reads the outer query. A write's target is in
  no join group, so a `LATERAL` source of an `UPDATE ... FROM` or a
  `DELETE ... USING` clause never reads it. Its correlated columns — in its
  projection, its join conditions, its `WHERE`, and an aggregate — resolve and
  its placeholders are typed through that scope exactly as a correlated
  predicate subquery's are, and a correlated column read from a null-extended
  source is nullable like any other. A `LEFT` or a `FULL JOIN LATERAL` reads its
  body as a row that may be absent, so every column the body exposes is
  nullable. A source the body cannot see is reported as the
  `Unknown source qualifier in query: <q>` or
  `Column not found in sources ...` it is, as PostgreSQL rejects it, and a
  wildcard in the body's projection expands the body's own sources alone, as
  every projection's does. A `WITH` list inside the body keeps the scope every
  `WITH` list has. `LATERAL f(...)`, a function call, is no modeled source at
  all and is rejected as the function source it is, in a `FROM` clause and in a
  join alike.
- A column list on a `WITH` name, such as `WITH recent (n) AS (...)`, renames
  the body's result columns by position, on a read and on a write alike: each
  name renames the column of its own position, which keeps the type, enum type,
  array, blank-padded spelling, and nullability its `SELECT` states, and the
  columns past a shorter list keep the names that `SELECT` states. A position
  the list names takes its name from the list, so a cast written there needs no
  alias of its own, while every later position still requires one, and an
  aggregate past the list keeps the name PostgreSQL gives its column. A list
  that names more columns than its `SELECT` returns is rejected as
  `The column list of <name> names <m> columns, but its SELECT returns only
  <n>.`
- A column list on a subquery alias, such as `(SELECT ...) AS s(n)`, is
  rejected as
  `A column list on <name> is not supported; alias the columns in its SELECT
  instead.`
- A derived source two of whose columns expose one name, compared ignoring case,
  is rejected as
  `Derived source <name> has more than one column named <column>; give each a
  distinct alias.` The renamed columns are the ones this rule reads, so a column
  list may resolve a name its `SELECT` repeats, and may repeat one itself.
- Every `WITH` clause of every statement is analyzed in the order the query
  writes it, whether or not a source reads it, so its placeholders are typed by
  its own clause rules. A clause sees the clauses written before it in its own
  list and those of every enclosing query, so in a list without `RECURSIVE` a
  clause named like a table reads that table inside its own body. In a
  `RECURSIVE` list the clause's own name reads the clause itself, in its
  recursive term, and is rejected everywhere else, as
  [Recursive CTEs](#recursive-ctes) states. `MATERIALIZED` and
  `NOT MATERIALIZED` are accepted, while a `SEARCH` or a `CYCLE` clause is
  rejected as `SEARCH and CYCLE clauses are not supported.` and a
  data-modifying body as
  `A data-modifying statement in WITH is not supported; run it as a query of its
  own.`
- A query group models one namespace, which is the schema
  [`sql[].namespace`](configuration.md#sqlnamespace) names and `public` when it
  names none, so a source resolves by its unqualified name: under the default,
  `users`, `public.users`, and `"public"."users"` are one table, and under
  `namespace: billing`, `invoices`, `billing.invoices`, and
  `"billing"."invoices"` are, each matched without SQL identifier delimiters and
  case-insensitively. A source qualified with any other schema, `public`
  included when the group models another, names a table the group models
  nowhere and is rejected as
  `<schema>.<t> belongs to schema <schema>, which this query group does not
  model; it models schema <modeled>. Set sql[].namespace to <schema> to model
  that schema instead.`, in a `FROM`, a `JOIN`, and the target of an `INSERT`,
  an `UPDATE`, and a `DELETE` alike. `search_path` is not followed while the
  schema is read; see
  [Schema Snapshot Input](postgresql.md#schema-snapshot-input).
- The executable SQL keeps each name as the query writes it, qualified or not,
  so an unqualified name resolves through the `search_path` of the connection
  the application executes it on, as it did for the migrations. A connection
  that reaches the modeled schema is the application's own setting, such as
  pgJDBC's `currentSchema`; see
  [`sql[].namespace`](configuration.md#sqlnamespace).
- A source that names a view or a materialized view the schema source creates
  reads that view, in every position a source is resolved: a `FROM`, a `JOIN`
  of any kind, a subquery source, a `WITH` body, the `SELECT` of an `INSERT`,
  an `UPDATE ... FROM`, and a `DELETE ... USING`, qualified with the modeled
  schema or not and with an alias or not. Its columns are the result columns
  of its own defining query, analyzed against the schema as it stood when the
  view was created, so a column a later statement adds to an underlying table
  is no column of the view, as PostgreSQL fixes a view's columns at creation;
  a view dropped and recreated, or replaced with `CREATE OR REPLACE`, has the
  columns of its newest definition. Two later statements are the exception to
  that schema: an `ALTER COLUMN ... DROP NOT NULL` stated after the view makes
  every one of its columns nullable, and an enum type renamed after it names
  the view's columns of that type by the new name; see
  [Views](postgresql.md#views). A view's query is analyzed in its own
  scope, so none of its wildcards or placeholders belongs to the query that
  names it, and a view over a view resolves the inner view the same way. The
  views sqlcj records are those of the modeled namespace; see
  [Views](postgresql.md#views).
- A view is a derived source, so `SELECT * FROM <v>` and `<v>.*` expand into
  this query's own result columns and a read of a view returns a
  `<QueryName>Result` record, or the value of its one non-null column, as a
  read of a `WITH` clause does. No `<ViewName>Row` record is generated, because
  a shared row record belongs to a table.
- A column list written after a view's name, as in
  `CREATE VIEW v (a, b) AS ...`, renames its leading columns exactly as a
  column list on a `WITH` name does.
- A common table expression in scope is resolved before a view of its name,
  and a modeled table before a view of its name, so a source that resolves to
  either keeps resolving to it. A source that names none of the three is
  rejected as `Table not found in schema: <t>`, which suggests the closest
  modeled table, as in
  `Table not found in schema: author. Did you mean 'authors'?`.
- A view whose defining query sqlcj cannot analyze stays unreadable, and a
  source that names it is rejected as
  `<v> is a view whose query sqlcj cannot analyze: <reason>`, or
  `<v> is a materialized view whose query sqlcj cannot analyze: <reason>`,
  where the reason is the failure's own text: the parse failure of a query the
  SQL parser cannot read, the diagnostic of a clause its own analysis rejects,
  `The column list of <v> names <m> columns, but its SELECT returns only <n>.`,
  `sqlcj does not analyze a view whose query writes a placeholder.`, which
  PostgreSQL does not accept in a view either, and
  `sqlcj does not analyze a recursive view.` for a `CREATE RECURSIVE VIEW`. No
  column is ever guessed, and a view is analyzed only where a query names it,
  so a schema that holds such a view keeps loading.
- An `INSERT`, `UPDATE`, or `DELETE` whose target names a view or a
  materialized view is rejected as
  `<v> is a view, which sqlcj reads but does not write through; write to the
  table it reads instead.`, or `<v> is a materialized view, ...`. A view read
  by a write — an `INSERT ... SELECT` source, an `UPDATE ... FROM`, or a
  `DELETE ... USING` — is a source like any other.
- `ALTER VIEW` and `ALTER MATERIALIZED VIEW`, their `RENAME TO` and
  `RENAME COLUMN` forms included, stay ignored, so a query naming the new name
  of a renamed view, or a renamed column, is rejected rather than read with a
  guessed column, while one naming the old name compiles against a relation the
  database no longer has. A view PostgreSQL drops only through the `CASCADE` of
  another statement stays recorded as well, so a query that names it also
  compiles against a relation the database no longer has. A `pg_dump` snapshot
  writes every view as the database holds it, so a snapshot input models the
  rename and the cascaded drop alike.
- A parenthesized join group that opens a `FROM` or `USING` list, such as
  `FROM (a JOIN b ON ...) JOIN c ON ...`, is read as the same joins
  unparenthesized, at any depth of leading groups, because a join is
  left-associative; `pg_dump` writes every join of a view that way. A
  parenthesized group that writes an alias, that a join joins, or that stands
  after the first item of its list keeps the
  `Only table sources are supported.` or
  `Only table join sources are supported.` its clause states.
- A table or a derived source may be joined with `JOIN` or `INNER JOIN`, with
  `LEFT`, `RIGHT`, or `FULL JOIN` in its bare or `OUTER` spelling, each of them
  written with an `ON` condition, a `USING` list, or `NATURAL`, or with
  `CROSS JOIN`, and the kinds may be chained in any order. A `FROM` clause may
  also write its sources as a comma-separated list.
- The first `FROM` item and each comma-separated item after it start a join
  group, and a `JOIN` of any kind joins the group it is written onto, because
  PostgreSQL binds a `JOIN` more tightly than a comma. `WHERE` and the
  projection read every group of the level as one scope.
- Every other join is rejected: the join kind is classified before its source,
  so every remaining modifier — a bare `OUTER`, `SEMI`, `APPLY`, `STRAIGHT`,
  `GLOBAL`, a join hint, and `NATURAL CROSS JOIN`, which the parser reads and
  PostgreSQL does not have — is rejected as
  `Only INNER, LEFT, RIGHT, FULL, and CROSS JOIN clauses are supported.`,
  whatever source it joins, and a joined source outside the subset is reported
  after it.
- An inner, left, right, and full join each carry exactly one `ON` condition,
  which may be any boolean expression, including `ON TRUE`, or a `USING` list
  or `NATURAL`, which state their join columns instead. A `CROSS JOIN` and a
  comma take none at all, and a condition PostgreSQL does not give a join,
  although the parser reads it, is rejected:
  - `CROSS JOIN takes no ON condition; write JOIN ... ON.`
  - `CROSS JOIN takes no USING list; write JOIN ... USING.`
  - `NATURAL JOIN takes no ON condition or USING list.`

  A `NATURAL INNER JOIN`, which the parser reads as an `INNER JOIN` with no
  condition, keeps the missing-condition rejection
  `A join requires one ON condition.`, as a join written without one does.
- A `JOIN ... USING (...)` and a `NATURAL JOIN` of any of those kinds merge
  their join columns into one column each, as PostgreSQL does. A `USING` list
  merges the names it writes, in its own order; a `NATURAL JOIN` merges the
  names common to both sides, in the left side's order, and with none joins its
  sources as a cross join does.
- The left side of such a join is its group's output so far: the merged columns
  of its latest merge, then the columns no earlier join merged away from each of
  its sources. A merged column is named as the left side declares it, takes the
  type both sides resolve to by the
  [set operation rules](#set-operations), and is nullable only when both sides
  are in an inner and a full join, as the left column in a left join, and as
  the right column in a right join, read before that join null-extends either
  side. No join null-extends the columns it merges itself, while a later
  `RIGHT` or `FULL` join of the same group null-extends them with every other
  source written before it.
- An unqualified reference to a merged name reads the merged column — in a
  later join condition, `WHERE`, the projection, an aggregate, and a write's
  `RETURNING` alike — and a qualified reference reads its own source's column,
  with that source's own type and null extension. `source.*` embeds that
  source's complete row, the merged columns included.
- A join column outside those rules is rejected:
  - `USING column <c> does not exist in the left side of the join.`
  - `USING column <c> does not exist in the right side of the join.`
  - `Join column <c> appears more than once in the left side of the join.`
  - `Join column <c> has types <t1> and <t2>; write the join condition with ON
    and a cast.`, because a merged column takes no cast of its own.
- A condition's column references, qualified or not, resolve against the
  sources of its own join group up to and including its own joined source, so a
  reference to a source joined later, or to another group of the same level, is
  rejected, and its placeholders follow the same rules as a `WHERE` predicate.
  Every join kind uses the same rule.
- A `LEFT JOIN` null-extends its own joined source, a `RIGHT JOIN` every
  earlier source of its group, and a `FULL JOIN` both; a source once
  null-extended stays so. Every column read from a null-extended source is
  nullable, even when the schema declares it `NOT NULL`, because an unmatched
  row reads it as `NULL`. The join kind alone decides this, so a join whose
  `ON` condition filters its rows reads them as nullable too. Every source no
  join null-extends, a cross-joined and a comma-separated one included, keeps
  its schema nullability.
- An alias replaces the table name as the exposed source name, so a qualified
  reference to an aliased table must use the alias and not the table name.
- Two sources may not expose the same name.

### Projections

- A direct column of a source is selected by its own name or qualified with the
  exposed source name.
- A reference written with an array subscript or slice, such as `labels[1]`,
  `labels[1:2]`, or `s.labels[1]`, is not a direct column: it reads one element
  or one range of the array column rather than the column, so it is rejected
  like any other computed projection unless a cast states its type, as in
  `labels[1]::text AS first` or `labels[1:2]::varchar[] AS pair`.
- A wildcard of a table source — `qualifier.*`, or each such source of a bare
  `*` — is one result component holding that table's complete row, typed by the
  table's shared `<TableName>Row` record and named after the name its source
  exposes, which is the source's alias or its table name as written. The row's
  columns are the table's own, in schema column order, with their declared
  nullability.
- The component holding the row of a null-extended source is nullable, and it is
  read as `null` exactly when every column of that embedded row reads `NULL`,
  which is how an unmatched outer join reads. The row's own columns keep their
  declared nullability, so one table's row record is the same record wherever it
  is embedded or returned, and the absence of the whole row is carried by the
  component instead. A component of a source no join null-extends is never
  null, so `SELECT u.*, p.*` over a `FULL JOIN` holds two nullable row
  components while the same projection over an `INNER JOIN` holds none.
- A matched row every column of which is `NULL` therefore reads as an absent
  row. No table with at least one `NOT NULL` column can produce that, because
  such a column reads a value for every matched row.
- A projection that is one wildcard covering exactly one source that is neither
  derived nor null-extended returns that table's shared row itself instead of a
  record holding it, so
  `SELECT u.* FROM users u JOIN profiles p ON p.user_id = u.id` returns
  `UsersRow`, and so does `SELECT p.*` over
  `users u RIGHT JOIN profiles p ON p.user_id = u.id`, whose joined source no
  join null-extends. A lone wildcard of a null-extended source returns a
  `<QueryName>Result` with one nullable row component instead, so a query named
  `ListProfiles` whose projection is `p.*` over
  `users u LEFT JOIN profiles p ON p.user_id = u.id` returns
  `ListProfilesResult`, whose single component `p` is a `ProfilesRow` or
  `null`.
- A wildcard of a derived source — a common table expression or a subquery
  source — expands into that source's own columns in order, because a derived
  source has no row record. A bare `*` therefore holds an embedded row per table
  source and the expanded columns of every derived source, in source order.
- A bare `*` expands each join group of its level in the order the query writes
  it. A group that merges no join column keeps that expansion, while a group
  whose `USING` or `NATURAL` join merges one lists the group's columns flat, as
  PostgreSQL lists them: the merged columns of its latest merge, then the
  merged columns it did not merge again, then the columns each of its sources
  still exposes, in the order the group joins them, each nullable as its null
  extension states. `qualifier.*` keeps the embedded row of its own source, the
  merged columns included, so
  `SELECT * FROM users u JOIN profiles p USING (id)` holds the merged `id`
  followed by the remaining columns of `users` and of `profiles`, and a derived
  source whose body writes such a `*` exposes each merged name once, which is
  how it keeps the distinct-name rule. An insert's `SELECT *` counts the same
  columns, so its column list names the merged columns once.
- A wildcard that expands a column the schema recorded without a mapped type is
  rejected as
  `Column '<c>' has unsupported type <T>; a wildcard selects it, so list the
  columns the query needs instead.`, naming the first such column in the order
  the wildcard expands. A bare `*`, a bare `*` over a `USING` or `NATURAL` join,
  and a `qualifier.*` all report it; a column written directly keeps the shorter
  `Column '<c>' has unsupported type <T>`, as
  [PostgreSQL Support](postgresql.md#unsupported-types-and-ddl) states.
- Selected-column order is the order of the generated result record and of the
  positional row mapper. An embedded row stands in the position its wildcard is
  written at and holds the columns that wildcard selected, so the read order
  stays the selected-column order.
- An unqualified column must be found in exactly one source; an ambiguous or
  unknown column is rejected.
- A result expression that is not a direct column, a wildcard, one of the
  aggregates below, one of the catalogue functions below, the cast projection
  below, the `EXISTS` projection below, or the aliased JSON text path
  [Predicates](#predicates) states — such as a function outside the catalogue,
  an arithmetic expression, or a literal — is rejected as
  `Cannot infer the type of <expression> in SELECT; state it with a cast and an
  alias, such as <expression>::<type> AS <alias>`, naming the expression as the
  query writes it, on one line, twice: once as the rejected item and once as the
  operand of the named cast, bare for a function call and in parentheses for
  every other expression. The example ends with the query's own alias, or
  `<alias>` where the query writes none, and names no type of its own, because
  sqlcj infers none for a result expression.
- An explicit alias names the result column, so `SELECT id AS author_id`
  generates the record component `authorId` while the component's type still
  comes from the column and its nullability from the column and its source.
  sqlcj itself resolves an alias only in the projection; every other clause
  reaches the database as written.

A read may aggregate its matching rows with a `COUNT`, `MIN`, `MAX`, `SUM`, or
`AVG`, none of which needs a cast or an alias:

```sql
-- name: CountAuthors :one
SELECT COUNT(*) AS total
FROM authors;

-- name: CountAuthorsByCountry :many
SELECT country, COUNT(*) AS total
FROM authors
GROUP BY country
ORDER BY country;

-- name: SummarizeRoyaltiesByAuthor :many
SELECT r.author_id,
       COUNT(r.id)              AS payments,
       COUNT(DISTINCT r.period) AS periods,
       MIN(r.paid_at)           AS first_paid_at,
       MAX(r.paid_at)           AS last_paid_at,
       SUM(r.amount)            AS total,
       AVG(r.amount)            AS average
FROM royalties r
GROUP BY r.author_id;
```

- The aggregate name is case-insensitive and must be written unqualified, with
  exactly one argument. `DISTINCT` or `ALL` may stand before the argument,
  except before `*`: `COUNT(DISTINCT *)` and `COUNT(ALL *)` are rejected,
  because PostgreSQL's grammar admits `*` alone.
- An alias may be written with or without `AS`, so both `COUNT(*) AS total` and
  `COUNT(*) total` name the result column `total`, which the `:one` read above,
  whose result is that non-null column alone, returns as a `Long`.
- An aggregate written without an alias takes the name PostgreSQL gives its
  column: the function's own name in lower case, whatever case the query writes
  and with or without `DISTINCT`, `ALL`, or `FILTER`, so `count`, `min`, `max`,
  `sum`, or `avg`. That name is both the Java component name and the name
  PostgreSQL stores, so `SELECT count(*) FROM users` is a `:one` read of one
  non-null `Long` named `count`, `SELECT active, count(*) FROM users GROUP BY
  active` returns an `active` and a `count` component in that order, and a
  derived source exposes the column under that name, as
  `SELECT s.count FROM (SELECT count(*) FROM users) s` and a wildcard of such a
  source both read it.
- An unaliased aggregate whose name another result column of the same
  projection already takes, compared ignoring case and counting the columns a
  wildcard expands, is rejected with `<aggregate> requires a result alias, such
  as <aggregate> AS total.`, naming the first such aggregate the projection
  writes as the query writes it, so `SELECT id AS count, COUNT(*) FROM users
  GROUP BY id` is rejected as
  `COUNT(*) requires a result alias, such as COUNT(*) AS total.` An alias on
  either column resolves it, because PostgreSQL itself returns the repeated
  name.
- A `COUNT` is a non-null `Long` whatever it counts, because `count` returns
  `bigint` and counts `0` rows rather than none, so `COUNT(*)`,
  `COUNT(column)`, `COUNT(DISTINCT column)`, `COUNT(<source>.*)`, and
  `COUNT(lower(name))` each generate a non-null `Long` result column, a count
  of a null-extended column included. A counted column, and the qualifier of
  `COUNT(<source>.*)`, must be found in the query's sources as any other
  reference is, but the column's type is never read, so a column of a type
  sqlcj does not map may be counted. Every other argument reaches the database
  as written, as the operand of a cast projection does.
- `MIN`, `MAX`, `SUM`, and `AVG` take one column written without a subscript,
  and each is nullable, because each reads `NULL` over no row, over a
  `NOT NULL` column included.
- `MIN` and `MAX` take their column's own type, its enum type, its array
  spelling, and its blank-padded spelling included, an `INTERVAL` column
  included, which PostgreSQL 16 orders, except that one of a scalar
  `CIDR` column is an `INET`, because PostgreSQL 16 defines the aggregate over
  `INET` alone and compares a `CIDR` as the `INET` it converts to. PostgreSQL 16
  defines neither for a scalar `BOOLEAN`, `UUID`, `BYTEA`, `JSON`, `JSONB`,
  `MACADDR`, or `MACADDR8` column, so a `MIN` or `MAX` of one is rejected.
- `SUM` and `AVG` take one scalar numeric or `INTERVAL` column and generate
  the type PostgreSQL 16 defines for it:

| Column type | `SUM` | `AVG` |
| --- | --- | --- |
| `SMALLINT`, `INTEGER` | `BIGINT`, a `Long` | `DECIMAL`, a `BigDecimal` |
| `BIGINT`, `DECIMAL` | `DECIMAL`, a `BigDecimal` | `DECIMAL`, a `BigDecimal` |
| `REAL` | `REAL`, a `Float` | `DOUBLE PRECISION`, a `Double` |
| `DOUBLE PRECISION` | `DOUBLE PRECISION`, a `Double` | `DOUBLE PRECISION`, a `Double` |
| `INTERVAL` | `INTERVAL`, an `org.sqlcj.runtime.SqlInterval` | `INTERVAL`, an `org.sqlcj.runtime.SqlInterval` |

- A column of a type sqlcj does not map is rejected as
  `Column '<name>' has unsupported type <type>` when a `MIN`, `MAX`, `SUM`, or
  `AVG` reads it, because each takes its type from the column.
- An aggregate is one result column in its own position, so it may stand beside
  direct columns, a wildcard, a cast projection, or another aggregate, in any
  order, and a derived source exposes an aggregate of its own `SELECT` as a
  column the outer query reads by name. `GROUP BY` itself is not analyzed and
  reaches the database as written, so PostgreSQL rather than sqlcj checks that
  the grouping is valid.
- An aggregate is accepted over any supported source, predicate, ordering, and
  pagination shape, and under any annotation.
- A `COUNT` of one argument written with `FILTER (WHERE ...)` and without
  `OVER` is the non-null `Long` a plain `COUNT` is, under the same argument
  rules and the same naming, so `count(*) FILTER (WHERE active)` is a non-null
  `Long` named `count` while `count(*) FILTER (WHERE active) AS n` names it
  `n`, and `COUNT(DISTINCT name) FILTER (...)` and `COUNT(u.*) FILTER (...)`
  are counted as their plain forms are. The condition is no result expression
  and reaches the database as written, so PostgreSQL rather than sqlcj checks
  it.
- `array_agg` collects one column's values into an array and needs no cast or
  alias either, so
  `SELECT r.author_id, array_agg(DISTINCT r.period ORDER BY r.period) AS periods
  FROM royalties r GROUP BY r.author_id` is a nullable array result column:
  - the name is case-insensitive and must be written unqualified, with exactly
    one argument that is one direct column written without a subscript, with or
    without `DISTINCT`, `ALL`, or an `ORDER BY` inside the call;
  - the column is a nullable array of the collected column's own type, its enum
    type and its blank-padded spelling included, so it generates a list of that
    column's Java type and reads `null` over no row;
  - it names its own result column as every other aggregate does: by its alias,
    and by `array_agg`, the name PostgreSQL gives it, where the query writes
    none, under the same collision rule, so a second unaliased `array_agg` of
    one projection is rejected;
  - an array column stays a computed projection, because PostgreSQL collects it
    into a multidimensional array, and so do a `BYTEA`, `JSON`, or `JSONB`
    column, an array of which sqlcj maps no type of, another argument such as
    `array_agg(lower(name))` or `array_agg(name, ',')`, a qualified
    `pg_catalog.array_agg(name)`, and the `FILTER` and `OVER` forms. A column of
    a type sqlcj does not map is rejected as a `MIN` of one is;
  - it is typed as a projection item only, as the filtered `COUNT` is, so
    `coalesce(array_agg(name), ...)` and an `array_agg` compared in `HAVING`
    still need a cast.
- An uncast placeholder compared with one of the aggregates above in `HAVING`
  takes that aggregate's type, so it needs no cast, as in
  `SELECT r.author_id, COUNT(r.id) AS payments FROM royalties r
  GROUP BY r.author_id HAVING COUNT(r.id) > :least`:
  - the aggregate may stand on either side of `=`, `<>`, `<`, `<=`, `>`, or
    `>=`, and the rule reads through `AND`, `OR`, `NOT`, and parentheses, in the
    `HAVING` of every analyzed `SELECT` level: the top level, a branch of a set
    operation, a `WITH` body, a subquery source, a predicate subquery, and an
    insert's `SELECT`;
  - the parameter takes the aggregate's type and is non-null, as a placeholder
    compared with a column is. A named placeholder keeps its own name and an
    indexed one is named after the aggregate's own column, so `$1` compared with
    a `SUM` is `sum`;
  - the aggregates are the ones a projection types — `COUNT`, `MIN`, `MAX`,
    `SUM`, `AVG`, and the filtered `COUNT`. An aggregate no result type is
    known for states none, so a `MIN(active)` of a `BOOLEAN` column, an
    aggregate of a column whose type sqlcj does not map, an `array_agg`, a
    grouped column, and arithmetic such as `COUNT(*) > :n * 2` each keep
    needing a cast;
  - the clause itself is never rejected for what it reads, because it reaches
    the database as written: a reference the level in scope has states its
    column, while one no source of it exposes — a whole-row reference such as
    `COUNT(u)`, a system column such as `COUNT(xmin)`, an ambiguous reference,
    and the qualifier of a `COUNT(x.*)` no source exposes — states no type, as
    the operand of a cast does, so such a comparison types nothing and
    PostgreSQL rather than sqlcj checks the aggregate;
  - the comparison types the parameter only where no other clause, no cast, and
    no catalogue argument position types an occurrence of it, so a query that
    compiles without this rule keeps the parameter and the written type it has:
    in `HAVING COUNT(*) > :n LIMIT :n` the parameter stays the `INTEGER` its
    `LIMIT` states, in `WHERE code = :n ... HAVING COUNT(*) > :n` the one its
    `WHERE` states, and in
    `SELECT upper(:s) AS u ... HAVING MAX(name) = :s` the `TEXT` its catalogue
    position states, each written at the occurrence standing in `HAVING`. Where
    the comparison does type it, the executed statement writes nothing at the
    `?`, because the comparison itself states the type;
  - everything else in `HAVING` still reaches the database as written.
- Every other aggregate is still an unsupported result expression, including a
  qualified `pg_catalog.count(*)` or `pg_catalog.max(id)`, an aggregate of two
  arguments, a subscripted argument such as `MIN(labels[1])`, a `SUM` or `AVG`
  of a column of any other type or of an array column, a `FILTER` on anything
  but a `COUNT` of one argument, such as `SUM(id) FILTER (WHERE active)` or
  `COUNT(DISTINCT *) FILTER (WHERE active)`, and the `OVER` form, a filtered
  `COUNT` written with `OVER` included. A cast states the type of such a form,
  and a cast over a filtered `COUNT` is non-null as the count itself is, so
  `count(*) FILTER (WHERE active)::bigint AS n` is a non-null `Long`.

A read may also project a call of the built-in PostgreSQL functions sqlcj holds
a catalogue of, which needs no cast either:

```sql
-- name: ListAuthorDays :many
SELECT lower(a.name)                     AS name,
       coalesce(a.country, 'unknown')    AS country,
       date_trunc('day', a.created_at)   AS created_day,
       row_number() OVER (ORDER BY a.id) AS position
FROM authors a;
```

A call is a catalogue call when it is written unqualified, in any case, without
`DISTINCT`, `ALL`, `*`, an `ORDER BY` inside the call, or a named argument and,
for a window function, with `OVER` and without `FILTER` or `IGNORE NULLS`.
Every other spelling, a qualified `pg_catalog.lower(name)` and a function
outside the catalogue such as `initcap(name)` included, stays a computed
projection. The result type and the nullness are the ones PostgreSQL 16
returns:

| Call | Accepted arguments | Result | Non-null when |
| --- | --- | --- | --- |
| `now()` | none | `TIMESTAMPTZ`, an `OffsetDateTime` | always |
| `gen_random_uuid()` | none | `UUID`, a `UUID` | always |
| `nextval(s)` | `s` a string literal | `BIGINT`, a `Long` | `s` is non-null |
| `pg_try_advisory_xact_lock(k)` | `k` a `SMALLINT`, `INTEGER`, or `BIGINT`, or a string literal | `BOOLEAN`, a `Boolean` | `k` is non-null |
| `pg_try_advisory_xact_lock(k1, k2)` | each a `SMALLINT` or `INTEGER`, or a string literal | `BOOLEAN`, a `Boolean` | both are non-null |
| `row_number()`, `rank()`, `dense_rank()` `OVER (...)` | none | `BIGINT`, a `Long` | always |
| `lower(s)`, `upper(s)` | `s` a `TEXT`, `VARCHAR`, `CHAR(n)`, or `CITEXT` column, a string literal, or `NULL` | `TEXT`, a `String` | `s` is non-null |
| `trim(s)`, `trim(s, c)`, `trim(c FROM s)`, `trim([LEADING \| TRAILING \| BOTH] c FROM s)`, `trim([LEADING \| TRAILING \| BOTH] FROM s)` | each as `lower`'s | `TEXT`, a `String` | every argument is non-null |
| `date_trunc(u, v)`, `date_trunc(u, v, z)` | `u` and `z` as `lower`'s; `v` a `TIMESTAMP`, `TIMESTAMPTZ`, `DATE`, or `INTERVAL`, and not an `INTERVAL` beside `z` | `TIMESTAMP`, a `LocalDateTime`, for a `TIMESTAMP` `v` written without `z`; `INTERVAL`, an `SqlInterval`, for an `INTERVAL` `v`; `TIMESTAMPTZ`, an `OffsetDateTime`, otherwise | every argument is non-null |
| `coalesce(v, ...)` | arguments of a common type | the common type | one argument is non-null |
| `greatest(v, ...)`, `least(v, ...)` | as `coalesce`'s, but no `JSON` | the common type | one argument is non-null |
| `lag(v)`, `lag(v, n)`, `lag(v, n, d)`, `lead(...)` `OVER (...)` | `n` a `SMALLINT` or `INTEGER`, or a string literal; `v` and `d` as `coalesce`'s | `v`'s type, or the common type of `v` and `d` | never |
| `first_value(v)`, `last_value(v)` `OVER (...)` | `v` as `coalesce`'s | `v`'s type | never |

- Each argument states a type, or none, and whether it reads no `NULL`:
  - a direct column resolves against the query's sources exactly as a selected
    column does, so an unknown or an ambiguous reference is rejected there, and
    it carries its mapped type, its enum type, and its array and blank-padded
    spellings. It reads no `NULL` when it is a `NOT NULL` column of a source no
    outer join null-extends, written qualified or not;
  - a cast carries the type it states, mapped exactly as a schema column's
    declared type is, and reads no `NULL` where its operand does by these rules
    or by the rule a cast projection's operand follows, which reads a
    `NOT NULL` column of a source no outer join null-extends and a `COUNT`. The
    operand itself reaches the database as written, as a cast projection's
    operand does, so nothing in it is required to resolve: an operand no source
    has, such as the `xmin` of `lower(xmin::text)` or the row reference of
    `lower(e::text)`, leaves the cast nullable rather than rejecting the query;
  - a nested catalogue call and an aggregate above carry their own result type
    and nullness, so `coalesce(SUM(amount), 0)`, `coalesce(COUNT(*), 0)`, and
    `lower(trim(name))` are typed, while an aggregate of a column whose type
    sqlcj does not map has no type here instead of the rejection that aggregate
    reports when the projection writes it on its own, so
    `coalesce(MAX(tags)::text, name)` is a non-null `TEXT` and
    `coalesce(MAX(tags), tags)` needs a cast;
  - an integer literal is the narrowest of `INTEGER`, `BIGINT`, and `NUMERIC`
    that holds it, with or without a leading sign, a literal written with a
    decimal point or an exponent is `NUMERIC`, and `TRUE` and `FALSE` are
    `BOOLEAN`. Each is non-null;
  - a string literal and `NULL` are untyped literals, which take the type their
    position or the other arguments state, and only `NULL` reads `NULL`;
  - a placeholder takes the type its position states in the table above, has
    none at a position that states one for no placeholder, and reads no `NULL`
    unless the query tests its parameter for null, wherever that test is
    written, because a parameter no test makes nullable is non-null. An uncast
    placeholder at a position that states a type is typed by it, as
    [Parameters](#parameters) states, so `SELECT lower(:x) AS y` is a non-null
    `TEXT` of a `String` parameter, while one at a position that states none is
    still rejected unless another occurrence of its parameter types it. A cast
    argument, as in `pg_try_advisory_xact_lock($1::bigint)`, is typed by its own
    cast;
  - every other argument, a column of a type sqlcj does not map and a cast to
    such a type included, has no type. At a position whose result does not
    depend on it — the arguments of `lower`, `upper`, and `trim`,
    `date_trunc`'s unit and time zone, the offset of `lag` and `lead`,
    `nextval`'s argument, and the advisory-lock keys — it is accepted as
    written and read as nullable, and anywhere else it leaves the call untyped.
- A typed argument a position does not accept leaves the call untyped as well,
  so `lower(visits)`, `lower(labels)`, `greatest(payload, payload)`,
  `lag(score, id)`, `nextval(id)`, and `date_trunc('hour', span, 'UTC')`, each
  of which PostgreSQL 16 itself rejects, keep the computed-projection
  rejection, as does a call of another number of arguments, such as `now(id)`
  or `row_number() OVER (...)` written with one.
- The common type is PostgreSQL's own resolution where that resolution does not
  depend on argument order. An untyped literal takes no part in it, and with no
  typed argument at all the type is `TEXT`, except for `lag`, `lead`,
  `first_value`, and `last_value`, which PostgreSQL rejects then, so
  `coalesce('a', 'b')` is a `TEXT` while `lag('x')` is rejected. Typed arguments
  of one type, their enum type, array spelling, and blank-padded spelling
  included, have that type; scalar numeric arguments of different types widen to
  the widest of `SMALLINT`, `INTEGER`, `BIGINT`, `NUMERIC`, `REAL`, and
  `DOUBLE PRECISION`, so `coalesce(score, 0)` of a `smallint` column is an
  `INTEGER` and `coalesce(SUM(total), 0)` of a `bigint` column is a `NUMERIC`;
  every other mix is left untyped, because PostgreSQL resolves it by argument
  order, so `coalesce(nickname, name)` of a `varchar` and a `text` column needs
  a cast.
- The alias is required and may be written with or without `AS`, so both
  `lower(name) AS lowered` and `lower(name) lowered` name the result column
  `lowered`. A missing alias is rejected with
  `<call> requires a result alias, such as <call> AS <alias>.`, naming the call
  as the query writes it, and the type is resolved first, so a call the
  catalogue types no result of says why instead. As a cast's alias is, it is
  required only where the projection names the result columns, so a branch of a
  set operation other than the leftmost and a position a column list on a
  `WITH` name renames may write a catalogue call without one. An aggregate
  needs no alias at all, but a catalogue call still names no result column of
  its own.
- A cast over a catalogue call states the type and keeps the cast's own nullness
  rule, so `nextval('audit_log_id_seq')::bigint AS next_id` stays a nullable
  `Long` while `nextval('audit_log_id_seq') AS next_id` is a non-null `Long`.
- A catalogue call reaches the database exactly as the query writes it, and
  stands in its own result position, so it may stand beside direct columns,
  wildcards, aggregates, casts, and an `EXISTS`, in any order. It is typed
  wherever a projection is analyzed: at the top level, in a `WITH` body, in a
  subquery or `LATERAL` source, and in a branch of a set operation. A
  `RETURNING` item is still a direct column or a wildcard, as
  [`RETURNING`](#returning) states.

A read may also project a computed value by stating its type in a cast:

```sql
-- name: SumRoyaltiesByAuthor :one
SELECT SUM(amount)::numeric AS total
FROM royalties
WHERE author_id = $1;
```

- Both cast spellings are the same projection, so
  `SUM(amount)::numeric AS total` and `CAST(SUM(amount) AS numeric) AS total`
  are equivalent.
- The alias is required and may be written with or without `AS`, so
  `SUM(amount)::numeric total` is equivalent as well. A cast projection without
  an alias is rejected with
  `A cast projection requires a result alias, such as SUM(amount)::numeric AS total.`
- The result column takes the type the cast states, mapped exactly as a schema
  column's declared type is, so a cast may name a declared enum type or a
  one-dimensional array such as `::text[]`. A cast type sqlcj does not map is
  rejected with
  `Result column 'total' has unsupported cast type MONEY`, naming the result
  column and the declared type.
- A cast reads `NULL` exactly where its operand does, so the component is
  non-null where the operand is one sqlcj knows reads no `NULL` and nullable
  wherever that is unknown. sqlcj knows a `NOT NULL` column of a source no
  outer join null-extends, written qualified or not; an unqualified `COUNT` of
  one argument, written with or without `DISTINCT` or `FILTER (WHERE ...)`,
  because `count` counts `0` rows rather than none; and a cast of such an
  operand, so a cast chain such as `COUNT(*)::int::bigint` is non-null too.
  Every other operand leaves the component nullable, including `SUM`, `AVG`,
  `MIN`, `MAX`, a `COUNT` over a window, a qualified `pg_catalog.count(*)`, a
  literal, another function, and a placeholder.
- The operand itself reaches the database as written, so PostgreSQL rather than
  sqlcj checks its column references and its functions. A direct column operand
  is looked up only to decide whether it can read as `NULL`, and is never
  rejected: an operand that resolves against no source, such as a system column
  like `ctid` or a column of an unknown qualifier, keeps the component nullable.
- A placeholder the projection's cast casts directly, as in
  `SELECT $1::text AS label`, is one parameter of the query, typed by that cast
  and named after its own placeholder, so an indexed one is `param<N>` and a
  named one keeps its name. It binds before a `WHERE` placeholder written after
  it, and a named one is also the first logical parameter. An uncast
  placeholder in a projection is still rejected.

A read may also project an existence check with an aliased `EXISTS`, which
needs no cast:

```sql
-- name: ListUserOrderFlags :many
SELECT u.id,
       EXISTS (
           SELECT 1
           FROM orders o
           WHERE o.user_id = u.id AND o.total = :total
       ) AS ordered
FROM users u
WHERE u.name = :name;
```

- The result column is a non-null `BOOLEAN`, because PostgreSQL defines
  `EXISTS` as `true` or `false` and never `NULL`, so no cast states its type
  and no other projection item's nullability changes.
- The alias is required and may be written with or without `AS`, so
  `EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id) ordered` is
  equivalent. An `EXISTS` projection without an alias is rejected with
  `An EXISTS projection requires a result alias, such as EXISTS (SELECT 1 FROM
  ...) AS present.` As a cast's alias is, it is required only where the
  projection names the result columns, so a branch of a set operation other
  than the leftmost and a position a column list on a `WITH` name renames may
  write an `EXISTS` without one.
- The subquery is analyzed exactly as the subquery of an `EXISTS` predicate is,
  as the level inside the level the projection stands in: its own `SELECT` list
  states no result column of the query, its references resolve through its own
  level and then each enclosing one, so it may correlate with the outer
  sources, and a placeholder of its analyzed clauses is one parameter of the
  query. Every rule [Predicates](#predicates) states for that subquery holds
  here, the `FROM` it may omit included.
- A placeholder inside the subquery binds in the textual order the query writes
  it in, as every placeholder does, so `:total` above is the first parameter
  and the outer `:name` the second.
- An `EXISTS` projection stands in its own position, so it may be the only item
  of a `SELECT` without `FROM`, as in
  `SELECT EXISTS (SELECT 1 FROM users WHERE name = :name) AS present`, which
  names no table and no shared row and, as a non-null column alone, returns
  `Boolean` itself, and it may stand beside direct columns,
  wildcards, aggregates, casts, and another `EXISTS`.
- Only an `EXISTS` whose operand is the subquery itself is this projection.
  `NOT EXISTS (SELECT 1 FROM users) AS missing`, which the parser reports as a
  `NOT` of the `EXISTS`, and
  `EXISTS (SELECT 1 FROM users)::boolean AS present`, which it reports as an
  `EXISTS` of a cast, are each still rejected as a computed projection, naming
  the item as the query writes it.

### Wildcards in the executed statement

Every wildcard sqlcj expands is written, in the statement the database
executes, as the columns it was analyzed as, in the order
[Projections](#projections) states, joined by `, `. That is every wildcard of
an analyzed projection — at the top level, in a `WITH` body, in a subquery or
`LATERAL` source, and in a branch of a set operation — a `RETURNING *` and a
`RETURNING <target>.*`, and a wildcard of the `SELECT` an `INSERT` writes its
rows from.

The executed statement therefore selects the columns the analysis resolved, so
a column a later migration adds to a wildcard's table changes no value an older
build reads. The probe

```sql
-- name: ListOrderCustomerEmails :many
SELECT o.*, c.email
FROM orders o
JOIN customers c ON c.id = o.customer_id;
```

executes as

```sql
SELECT "o"."id", "o"."customer_id", "o"."total", c.email
FROM orders o
JOIN customers c ON c.id = o.customer_id;
```

so `c.email` is read from its own position however many columns `orders`
gains, and every item written beside the wildcard reaches the database as
written.

- Each listed column is written `"<qualifier>"."<column>"`. Each name is
  written as PostgreSQL stores it: a delimited name without its delimiters, an
  undelimited name with the ASCII letters `A` to `Z` folded to lower case, and
  any `"` of the name itself doubled. Every name is written delimited, so a
  column named like a keyword or holding a space reads the column it names: an
  `Items` table whose columns are declared `Mixed`, `"Delimited"`,
  `"two words"`, and `"select"` expands `SELECT * FROM Items` to
  `SELECT "items"."mixed", "items"."Delimited", "items"."two words",
  "items"."select" FROM Items`.
- The qualifier is the name the source exposes: its alias where the `FROM` item
  writes one, and otherwise its table or `WITH` name as that item writes it,
  without a schema qualifier, folded by the same rule. The same read written
  `SELECT * FROM "Items"` therefore writes `"Items"` as its qualifier,
  `SELECT I.* FROM Items I` writes `"i"`, and `SELECT "I".* FROM Items AS "I"`
  writes `"I"`. A `RETURNING` wildcard uses the name the write exposes its
  target as, so
  `INSERT INTO users AS u (id, name) VALUES ($1, $2) RETURNING *` executes its
  clause as `RETURNING "u"."id", "u"."name", "u"."active"` while
  `INSERT INTO users (id, name) VALUES ($1, $2) RETURNING *` writes
  `RETURNING "users"."id", "users"."name", "users"."active"`.
- A wildcard of a derived source lists the columns that source exposes under
  the name it is read through, and the body of such a source expands its own
  wildcard where it is written, so
  `WITH recent AS (SELECT * FROM orders) SELECT * FROM recent` executes as
  `WITH recent AS (SELECT "orders"."id", "orders"."user_id", "orders"."total"
  FROM orders) SELECT "recent"."id", "recent"."user_id", "recent"."total" FROM
  recent`, and `SELECT s.* FROM (SELECT * FROM users) s` as
  `SELECT "s"."id", "s"."name" FROM (SELECT "users"."id", "users"."name" FROM
  users) s`.
- An insert's `SELECT` expands the same way, so
  `INSERT INTO memberships (project_id, user_id) SELECT * FROM invitations`
  executes as `INSERT INTO memberships (project_id, user_id) SELECT
  "invitations"."project_id", "invitations"."user_id" FROM invitations`.
- A bare `*` over a `USING` or `NATURAL` join group writes each merged column
  unqualified and delimited, at the position
  [Projections](#projections) lists it, and no `COALESCE`: that unqualified
  name is PostgreSQL's own merged column for every join kind, the `FULL` join
  included, and it reads the merged value there. So
  `SELECT * FROM tasks t JOIN counters c USING (project_id)`, and the same read
  written `FULL JOIN`, each project
  `SELECT "project_id", "t"."id", "t"."owner_id", "t"."sprint_id", "t"."title",
  "c"."owner_id", "c"."sprint_id", "c"."total"`, while
  `SELECT t.* FROM tasks t JOIN counters c USING (project_id)` lists that one
  source's own columns qualified, the merged name included, as
  `SELECT "t"."id", "t"."project_id", "t"."owner_id", "t"."sprint_id",
  "t"."title"`.
- A bare `*` whose merged column another source of the same `FROM` clause also
  has is rejected, because the executed statement can only write that column
  unqualified, which PostgreSQL would read as an ambiguous reference:
  `A bare * cannot list the merged column '<c>' of a USING or NATURAL join,
  because another source of the same FROM clause also has a column '<c>'; list
  the columns the query needs instead.` A further `USING` join on the same
  name merges its own column away instead of exposing it, so
  `SELECT * FROM tasks t JOIN counters c USING (project_id) JOIN sprints s
  USING (project_id)` is accepted and writes the one merged `"project_id"`.
- A wildcard sqlcj does not expand reaches the database as the query writes it,
  as every unanalyzed item does, so the `*` of the predicate subquery in
  `SELECT u.id FROM users u WHERE EXISTS (SELECT * FROM profiles p WHERE
  p.user_id = u.id)` stays written as `*`.
- The SQL text block of a generated method is the executed statement, its `?`
  placeholders, its written `::<type>` hints, and its expanded columns
  included, so it may be copied into `EXPLAIN` to plan the statement that
  actually runs. A doubled JSONB key-existence operator is the driver's own
  escape, so such a copy writes it back as the single `?`, `?|`, or `?&`
  PostgreSQL itself reads.

### Predicates

A `WHERE` clause may combine:

- the comparisons `=`, `<>`, `>`, `>=`, `<`, `<=` between a direct column and a
  `$N` placeholder, in either order,
- `AND`, `OR`, `NOT`, and parentheses,
- `IN` with a fixed list of `$N` placeholders, such as `id IN ($1, $2)`,
- `LIKE` and `ILIKE` between a direct column and a `$N` pattern placeholder,
  such as `name LIKE $1`,
- `IS NULL` and `IS NOT NULL` on a direct column, such as `bio IS NULL`,
- `BETWEEN` and `NOT BETWEEN` on a direct column, such as
  `code BETWEEN $1 AND $2`,
- `= ANY` between a direct column and one `$N` list placeholder, such as
  `id = ANY($1)`,
- `IS DISTINCT FROM` and `IS NOT DISTINCT FROM` between a direct column and a
  `$N` placeholder, in either order, such as `n IS DISTINCT FROM $1`,
- the regular-expression matches `~`, `~*`, `!~`, and `!~*` between a direct
  column and a `$N` pattern placeholder, in either order, such as
  `name ~* $1`,
- the JSONB key-existence operators `?`, `?|`, and `?&` between a direct column
  and a key or a key list, such as `meta ? 'vip'`,
  `meta ?| array['a','b']`, and `meta ?& array['a']`,
- a subquery: `EXISTS (SELECT ...)` and `NOT EXISTS (SELECT ...)`,
  `IN (SELECT ...)` and `NOT IN (SELECT ...)`, whatever the tested value is,
  and a comparison one of whose operands is `(SELECT ...)`.

A direct column is a column reference written without an array subscript or
slice. A subscripted or sliced reference, such as `labels[1]`, `labels[1:2]`, or
`u.labels[1]`, is an expression of the array column, so no placeholder beside
one is typed from that column: `labels[1] = $1` is rejected as an unanalyzed
placeholder location, in a comparison of either order, an `IN` list, a `LIKE`
pattern, a `BETWEEN` bound, an `= ANY` list, a join `ON` condition, and a
write's `WHERE` alike. A cast states the type of such a placeholder, as in
`WHERE labels[1] = $1::text`, and the subscript itself reaches the database as
written.

The JSONB key-existence operators read their operands as a comparison does, so
a direct column on either side names a column of the query's sources. The
executed statement writes each of them doubled, as `??`, `??|`, and `??&`,
which is the escape the PostgreSQL driver reads as the operator itself, so a
`?` written as the operator is not an anonymous placeholder. An uncast
placeholder written as the right operand takes the key type PostgreSQL fixes
for the operator, so it needs no cast: a `String` key for `?`, as in
`meta ? :key`, and a `List<String>` of keys for `?|` and `?&`, as in
`meta ?| $1`. A named placeholder keeps its own name and an indexed one is
named `param<N>`. Every other operand keeps the rules of the expression it is,
so a placeholder written as the left operand still needs a cast.

`IS [NOT] DISTINCT FROM` and the regular-expression matches `~`, `~*`, `!~`,
and `!~*` read their operands as the comparisons do: an uncast placeholder
written beside a direct column takes that column's type and name, so it needs
no cast and an indexed one is named after the column; a cast placeholder states
its own type and keeps the column's name; and an operand that is a subquery is
analyzed as the level inside the one the predicate stands in. Both operands of
`IS [NOT] DISTINCT FROM` are tested for null, so a placeholder typed there is a
nullable parameter, as [Parameter nullness](#parameter-nullness) states, and a
`null` argument matches the rows the operator matches for `NULL`. A match
pattern takes the compared column's own type rather than requiring a text
column, as a `LIKE` pattern does, and PostgreSQL itself checks that the
operator applies to that type.

A placeholder compared with the `text` result of the JSON path operators `->>`
and `#>>` binds `text` without a cast, written on either side of the
comparison, and keeps its own name when it is named and is `param<N>`
otherwise, as in `meta ->> 'k' = :v` and `$1 = meta #>> '{a,b}'`. Both
operators always return `text`, so nothing is inferred. The rule holds under
the comparisons `=`, `<>`, `<`, `<=`, `>`, `>=` and under the five operators
above, and the last step of the path decides it, so
`meta -> 'a' ->> 'b' = :v` types `:v` while `meta ->> 'a' -> 'b' = :v` does
not. A path that ends in `->` or `#>` returns `json` or `jsonb`, which sqlcj
infers no parameter type from, a parenthesized path is another expression, and
`LIKE`, `IN`, `BETWEEN`, and `= ANY` read no such result, so a placeholder in
any of those positions keeps needing a cast.

Such a path is also a projection of its own, so a read may select it without a
cast, as in `SELECT meta ->> 'k' AS k` and
`SELECT meta -> 'a' #>> '{b}' AS p`. The result column is a nullable `TEXT`,
because both operators always return `text` and either may read a key the
document does not hold, and a direct column the path reads resolves against the
query's sources as a selected column does, while its type is not read.
PostgreSQL names such a column `?column?`, so the alias is required exactly
where a catalogue call's is, with or without `AS`, and a path without one is
rejected as
`<path> requires a result alias, such as <path> AS <alias>.`; a branch of a set
operation other than the leftmost and a position a column list on a `WITH` name
renames may omit it, as they may for a catalogue call. The last step decides
here too, so a path that ends in `->` or `#>` and a parenthesized path each stay
computed projections.

A placeholder written as a direct operand of `+`, `-`, `*`, or `/` beside a
direct column of one of the numeric types `SMALLINT`, `INTEGER`, `BIGINT`,
`NUMERIC`, `REAL`, and `DOUBLE PRECISION` takes that column's type and name, as
PostgreSQL types such a placeholder from the other operand, so it needs no cast.
The rule holds in either operand of every analyzed comparison — a read's, a
write's, and a nested query's `WHERE`, a join `ON` condition, and both conflict
predicates — on either side of the operator, and through nested arithmetic and
parentheses:

```sql
-- name: ListUsersWithinBudget :many
SELECT id, name
FROM users
WHERE balance - :amount >= 0
  AND visits + :extra + 1 > 0
  AND (score + :bonus) * 2 < 100
ORDER BY id;
```

`ListUsersWithinBudget` generates
`listUsersWithinBudget(BigDecimal amount, Integer extra, Short bonus)`, each
parameter typed and named from the column its own operator writes it beside.
An indexed placeholder there is named after that column too.

Only the column beside the placeholder types it, so a placeholder written beside
a computed expression, under `%`, inside a function argument or a `CASE`, or
beside a date, time, interval, enum, array, or unmapped column keeps needing a
cast, and so does a placeholder in arithmetic written in an `IN` list, a `LIKE`
pattern, a `BETWEEN` bound, an `= ANY` list, a projection, an `INSERT` value, a
`SELECT` item, `RETURNING`, or pagination. A signed placeholder, such as the
`-:n` of `-:n + visits`, is an unanalyzed placeholder location instead, which a
cast does not resolve: `WHERE -:a::int + visits > 0` is rejected.

A `LIKE` or `ILIKE` pattern placeholder requires a `VARCHAR`, `TEXT`, or
`CITEXT` column and takes that column's type, so it is a `String` method
parameter, and a pattern of a `CITEXT` column matches ignoring case, as
PostgreSQL's own `citext` `LIKE` does. sqlcj passes
the pattern through unchanged, so the caller supplies the `%` and `_` wildcards
in the argument, as in `"Al%"`. A negated `NOT LIKE` or `NOT ILIKE`, another
keyword such as `SIMILAR TO`, an `ESCAPE` clause, a `BINARY` modifier, a
non-text tested column, and a placeholder as the tested value are rejected. A
placeholder inside a computed pattern, such as `'%' || $1 || '%'`, is not typed
by this rule: its type comes from a cast of its own or from another occurrence
of the same parameter, as in
`(:q::text IS NULL OR name ILIKE '%' || :q || '%')`.

`IS NULL` and `IS NOT NULL` over a direct column bind no placeholder, but their
column is resolved against the query sources, so an unknown, ambiguous, or badly
qualified column is rejected. A tested value that is a placeholder rather than a
column names no parameter after the predicate and is typed by its own cast or by
another occurrence of the same parameter, which is how the optional filter tests
whether its criterion was supplied.

A `BETWEEN` or `NOT BETWEEN` bound that is a `$N` placeholder takes the tested
column's type, so `code BETWEEN $1 AND $2` binds two `Integer` parameters named
after `code` and disambiguated as `code1` and `code2`. The bounds are bound in
textual order, the start bound before the end bound, whatever their placeholder
indexes are. A placeholder bound beside a literal bound, as in
`code BETWEEN $1 AND 10`, is typed the same way and binds one parameter. A named
bound such as `code BETWEEN :lo AND :hi` is typed the same way and named after
its placeholder, while a placeholder as the tested value, as in
`$1 BETWEEN code AND code`, and a placeholder inside a computed bound, as in
`code BETWEEN $1 + 1 AND $2`, are rejected as unanalyzed placeholder locations.

`<column> = ANY(<placeholder>)` is the id-list read. The placeholder is one
whole list of the compared column's type, named after that column, so
`WHERE id = ANY($1)` takes a `List<Long> id` and the runtime binds the list as
one PostgreSQL array at one `?` position. An empty list contains no value, so
it matches no row, while the list itself is a non-null parameter, as
[Parameter nullness](#parameter-nullness) states, so a `null` list fails before
the statement runs. A named list keeps its own name, and one name
used by two list predicates, as in
`id = ANY(:ids) OR parent_id = ANY(:ids)`, is one parameter bound at both
positions.

The compared column must be a non-array column of a declared enum type or of a
mapped type other than `BYTEA`, `JSON`, and `JSONB`, which are the element
types sqlcj binds no array of; any other column is rejected. Only this exact
shape is analyzed: the operator is `=`, the column is its left operand, and
`ANY` is written unquoted and unqualified with exactly one placeholder
argument. `id <> ANY($1)`, `id = SOME($1)`, `ANY($1) = id`, and
`id = ANY(ARRAY[$1, $2])` are therefore rejected as unanalyzed placeholder
locations, and sqlcj expands no `IN` list of its own.

A predicate subquery is analyzed by the rules of a read wherever the predicate
rules reach it — through `AND`, `OR`, `NOT`, and parentheses, in a read's
`WHERE`, a join `ON` condition, a write's `WHERE`, a conflict predicate, and the
`WHERE` of another analyzed nested query — so its placeholders are typed from
columns without a cast:

```sql
-- name: ListTeamsOfRole :many
SELECT id, name
FROM teams
WHERE id IN (SELECT team_id
             FROM memberships
             WHERE role = :role)
ORDER BY id;
```

`ListTeamsOfRole` generates `listTeamsOfRole(String role)`, whose one parameter
is typed and named from `memberships.role`.

The subquery sees its own sources first and then the sources of each query
around it, so a correlated predicate such as
`EXISTS (SELECT 1 FROM memberships m WHERE m.team_id = teams.id AND teams.name = :name)`
types `:name` from the enclosing `teams`. An unqualified column resolves in the
innermost level that has it, and a qualified one through the innermost source of
that exposed name, so a subquery source shadows an enclosing source of the same
name. A column two sources of one level expose is ambiguous in that level, while
the same name in an enclosing level never makes a reference ambiguous, and a
column no level exposes is rejected naming every visible source from the
innermost level outward, as in `Column not found in sources p, o, u: missing`.
That rejection suggests the closest column of the sources it lists, as in
`Column not found in sources authors, books: titel. Did you mean 'title'?`, and
a reference qualified with a source that does not have it is rejected as the
`Column not found in table <t>: <c>` it is, which suggests the closest column of
that source alone.

A predicate subquery states no result column of the query, so its `SELECT` list
accepts `SELECT 1`, a wildcard, and a column whose type sqlcj does not map,
while a direct column there still names a column of the sources in scope. Its
own `WITH` list, its sources, its join conditions, and its `WHERE`, `LIMIT`, and
`OFFSET` clauses follow the rules every analyzed nested `SELECT` follows, which
[Sources](#sources) states, and a `WITH` body or a subquery source declared
inside it sees no source of the query around it.

A set operation inside such a predicate is analyzed branch by branch: each
branch follows these same predicate rules against the levels around it, so
`SELECT 1` branches and a correlated `WHERE` are both accepted, `MINUS` is
rejected, and the `LIMIT` and `OFFSET` paging the list are typed `INTEGER`.
Because the predicate states no result column of the query, PostgreSQL alone
checks that the branches pair their columns and that an `ORDER BY` names one of
them.

A subquery in any other location keeps its unanalyzed handling, in which only a
cast types a placeholder: `= ANY (SELECT ...)`, `IN ((SELECT ...))`, a bare
boolean subquery, and a subquery in a projection, `GROUP BY`, `HAVING`,
`ORDER BY`, a written value, `RETURNING`, or a function argument. A placeholder
compared with a subquery, as in `:x = (SELECT ...)`, is not typed from it
either.

A comparison that binds no placeholder, such as `active = TRUE`, contributes no
generated parameter and reaches the database as written.

A placeholder written as the direct operand of `::type` or `CAST(... AS type)`
is typed by that cast instead of by the clause it appears in, anywhere inside
the `WHERE` clause: beside a compared column, as the tested value of `IS NULL`,
inside a concatenation, as a function argument, as an `IN` element, as a range
bound, as a pattern, or as the operand of another operator such as the array
overlap `&&`. This makes the optional filter and the computed pattern idioms
compile:

```sql
-- name: ListUsersByName :many
SELECT id, name
FROM users
WHERE (:name::text IS NULL OR name = :name)
ORDER BY id;

-- name: SearchUsers :many
SELECT id, name
FROM users
WHERE name LIKE '%' || :term::text || '%';
```

`ListUsersByName` generates `listUsersByName(String name)`, which returns every
row for a null argument, and `SearchUsers` generates
`searchUsers(String term)`. The cast itself reaches the database as written.
One cast per parameter is enough, as
[Parameters](#parameters) states, so the same two queries may be written
`WHERE (:name IS NULL OR name = :name)` and
`WHERE (:term::text IS NULL OR name LIKE '%' || :term || '%')`. A
cast pattern states its own type, so the pattern restrictions above apply only
to an uncast pattern: `name NOT LIKE $1::text`, `name SIMILAR TO $1::text`, and
`name LIKE $1::text ESCAPE '!'` are accepted and typed `text`, whatever the
tested column's type is. Such a pattern is named after its placeholder rather
than after the tested column, so an indexed one is `param<N>`, as in `param1`
for `$1`. A cast that is the direct argument of an analyzed `= ANY` list, as in
`id = ANY($1::bigint[])`, `id = ANY(CAST($1 AS bigint[]))`, or
`id = ANY(:ids::bigint[])`, states its own type and keeps the compared column's
name, while a cast under any other operator, such as `id <> ANY($1::bigint[])`
or `tags && $1::varchar[]`, is named `param<N>`.
[Parameters](#parameters) states the accepted cast types and the name a cast
placeholder takes.

### Ordering

`ORDER BY` over direct columns is supported for a stable list order, as in
`ORDER BY id`. The ordering clause is not analyzed: apart from a placeholder it
writes, it reaches JDBC exactly as written, and the four ways the executed
statement differs from the written one at all are listed in
[Parameters](#parameters).

An `ORDER BY` placeholder that states its type with a cast is one parameter of
the query, which is how a sort key chosen by the caller compiles:

```sql
-- name: ListAuthorsSorted :many
SELECT id, name
FROM authors
ORDER BY
    CASE WHEN :sort::text = 'name' THEN name END,
    CASE WHEN :sort::text = 'id' THEN id END;
```

- `ListAuthorsSorted` generates `listAuthorsSorted(String sort)`, whose one
  argument is bound at both of its textual positions, so each accepted value
  returns the rows in its own order.
- The clause itself is still not analyzed: the ordering expression, including
  its column references, reaches the database as written, and sqlcj checks only
  the cast that types the placeholder.
- An uncast `ORDER BY` placeholder, such as `ORDER BY $1`, is still rejected
  unless another occurrence of the same parameter states the type, as
  [Parameters](#parameters) states, because the clause states none itself:
  `WHERE name = :s ORDER BY :s` executes `ORDER BY ?::varchar`. sqlcj never
  pastes a column name or a direction into the SQL, so an ordering column
  chosen at run time stays outside the subset.
- An `ORDER BY` after the last branch of a set operation orders that whole
  result, which PostgreSQL restricts to an output column or a position, so a
  column reference there is checked as
  [Set operations](#set-operations) states.

### Pagination

A read may page its rows with `LIMIT` and `OFFSET`. Each clause takes either a
literal value or a `$N` placeholder:

```sql
-- name: ListAuthorPage :many
SELECT id, name
FROM authors
ORDER BY id
LIMIT $1 OFFSET $2;
```

- A `LIMIT` row count placeholder is an `INTEGER` parameter named `limit`, and an
  `OFFSET` value placeholder is an `INTEGER` parameter named `offset`, so
  `ListAuthorPage` generates `listAuthorPage(Integer limit, Integer offset)`.
- The pagination parameters are bound after every `WHERE` parameter, in the
  textual order of the two clauses, so both `LIMIT $1 OFFSET $2` and
  `OFFSET $2 LIMIT $1` generate the same `(limit, offset)` method parameters
  while the second binds the offset first.
- A value that binds no placeholder contributes no parameter and reaches the
  database as written, so `LIMIT 10 OFFSET 5` binds none, while
  `LIMIT 10 OFFSET $1` and `LIMIT ALL OFFSET $1` each bind one `offset`
  parameter.
- Both values must be non-negative. sqlcj generates no validation, so PostgreSQL
  rejects a negative value when the query executes.
- A named value is named after its placeholder rather than after its clause, so
  `LIMIT :pageSize OFFSET :skip` generates
  `listAuthorPage(Integer pageSize, Integer skip)`.
- A value that is a cast placeholder keeps its clause's name and takes the type
  the cast states, so `LIMIT $1::int OFFSET $2::int` generates the same
  `(Integer limit, Integer offset)` method parameters as the uncast page, while
  `LIMIT $1::bigint` generates `Long limit` and `LIMIT :pageSize::int`
  generates `pageSize`.
- A placeholder in a computed value, as in `LIMIT $1 + 1` or `OFFSET $1 + 1`,
  in the `LIMIT a, b` form, as in `LIMIT 5, $1`, and in a
  `FETCH FIRST $1 ROWS ONLY` clause is rejected as an unanalyzed placeholder
  location unless a cast states its type. A cast placeholder there is one
  parameter named after its own placeholder rather than after a pagination
  clause, so `LIMIT LEAST($1::int, 100)` and `FETCH FIRST $1::int ROWS ONLY`
  each generate `param1`.

### Set operations

A read may combine the rows of several `SELECT`s with `UNION`, `INTERSECT`, or
`EXCEPT`, each written with or without `ALL`:

```sql
-- name: ListContactNames :many
SELECT name AS label
FROM users
UNION
SELECT nickname
FROM profiles
ORDER BY label
LIMIT $1;
```

- A set operation may be the query itself, written directly or inside
  parentheses, the body of a `WITH` clause, a subquery source of a read or of an
  `UPDATE ... FROM` or `DELETE ... USING` clause, or the query of a predicate
  subquery. A `WITH` body and a subquery source expose the result columns these
  rules resolve, as [Sources](#sources) states, and a predicate subquery states
  no result column, so only its branches, its operators, and its own paging are
  analyzed there, as [Predicates](#predicates) states. The row source of an
  `INSERT` is rejected as [Rejected](#rejected) states.
- Each branch is analyzed exactly like a top-level `SELECT`: it is classified
  inside its own parentheses, so a parenthesized branch may hold a set
  operation of its own, which is the grouping the parentheses write, or a
  `SELECT` with a `WITH` list of its own; its sources resolve and its joins
  follow the join rules; and its `ON`, `WHERE`, `LIMIT`, and `OFFSET`
  placeholders are typed by those clause rules, so `WHERE id = $1` in a branch
  needs no cast.
- A `WITH` clause written before the set operation belongs to the whole list,
  so every branch reads it.
- Every branch must select the same number of columns, which a wildcard counts
  as the columns it expands to. Otherwise, the query is rejected as
  `Every branch of a set operation must select the same number of columns; the
  first selects 2 and branch 2 selects 1.`
- The result takes the **leftmost branch's column names**, so only that branch
  must name every component of its own projection: a cast of any other branch
  may be written without an alias, as in
  `SELECT name AS label FROM users UNION SELECT 'unknown'::text FROM profiles`.
  An aggregate needs no alias in any branch, and one in the leftmost branch
  names the result column after the name PostgreSQL gives it, so
  `SELECT COUNT(*) FROM users UNION SELECT visits FROM users` names it `count`.
- Each column's type is the type PostgreSQL resolves the branches' types to
  wherever sqlcj states it exactly:

  | Branch types | Result type |
  | --- | --- |
  | one identical type, its enum type, its array spelling, and its blank-padded spelling included | that type |
  | two scalar numeric types | the wider of `smallint`, `integer`, `bigint`, `numeric`, `real`, `double precision` |
  | two scalar `date`, `timestamp`, or `timestamptz` | the wider, in that order |
  | two scalar character types, blank-padded or not | the first branch's type, as PostgreSQL resolves them |

  Every other pair is rejected as `Set operation column total has types bigint
  and varchar; cast it to one type in every branch, such as total::bigint`, so
  a mixed pair is written with a cast in every branch. A literal and a `NULL`
  need the cast every projection needs.
- A column is nullable by its operators, with `INTERSECT` binding more tightly
  than `UNION` and `EXCEPT` as it does in PostgreSQL: consecutive `INTERSECT`
  branches are one group, which is nullable only when every branch in it is,
  and the groups then fold left to right, where a `UNION` column is nullable
  when either side's is and an `EXCEPT` column takes its left side's
  nullability.
- `MINUS`, which PostgreSQL does not have, is rejected as
  `MINUS is not supported; write EXCEPT.`
- A set operation whose every branch returns one table's complete row returns
  that table's shared `<TableName>Row` record. Any other returns this query's
  own flat columns, as its own result record or, for one column that cannot be
  NULL, as that column's value, and a wildcard written beside another item
  contributes the columns it expands to rather than an embedded row, because a
  set operation's column belongs to no one source.
- An `ORDER BY` after the last branch orders the whole result, so a column
  reference there must be unqualified and name a result column, compared
  ignoring case. Any other item, a position such as `ORDER BY 1` included,
  reaches the database as written, as an ordering item of a plain read does. A
  column that names no result column is rejected as
  `ORDER BY name must name a result column of the set operation, such as
  ORDER BY label.`
- A `LIMIT` and an `OFFSET` after the last branch page the whole result and are
  typed by the [pagination](#pagination) rules. PostgreSQL applies them to the
  whole result whether or not an `ORDER BY` is written between them and the
  last branch.
- A set operation written in parentheses as a branch states those same clauses
  about its own result, so the two rules above hold for every set operation,
  nested or top-level: its `ORDER BY` must name one of that nested list's own
  result columns, and its `LIMIT` and `OFFSET` are typed by the pagination
  rules, as in:

  ```sql
  -- name: ListIds :many
  SELECT id FROM users WHERE name = $1
  UNION
  (SELECT id FROM profiles
   UNION
   SELECT user_id FROM profiles
   ORDER BY id
   LIMIT $2 OFFSET $3);
  ```

  A `LIMIT` or `OFFSET` written after a closing parenthesis that wraps a whole
  query, as in `(SELECT id FROM users UNION SELECT id FROM profiles) LIMIT $1`,
  is not the query's own pagination clause, so an uncast placeholder there is
  rejected as an unanalyzed placeholder location, exactly as it is in
  `(SELECT id FROM users) LIMIT $1`, unless another occurrence of the same
  parameter states the type, as [Parameters](#parameters) states:
  `(SELECT id FROM authors WHERE id = :n) LIMIT :n` executes `LIMIT ?::int8`.
- A placeholder repeated across branches is one parameter whose occurrences
  must agree in type, and every parameter binds in the textual order of the
  statement, branch by branch.

### Recursive CTEs

A `WITH RECURSIVE` list walks a hierarchy or builds a series, on a read and on
a write alike:

```sql
-- name: ListCategoryTree :many
WITH RECURSIVE tree AS (SELECT id, parent_id, name
                        FROM categories
                        WHERE id = :rootId
                        UNION ALL
                        SELECT c.id, c.parent_id, c.name
                        FROM categories c
                                 JOIN tree t ON c.parent_id = t.id)
SELECT id, name
FROM tree
ORDER BY id;
```

- `RECURSIVE` covers the whole list, as it does in PostgreSQL, so a list
  written with it is a **recursive list** wherever the keyword stands. A
  clause of one is **recursive** when its body, inside its parentheses, is a
  set operation whose last operator is `UNION` or `UNION ALL` and whose last
  branch names the clause itself, unqualified, as its `FROM` source or a joined
  source. Every other clause of the list, recursive keyword or not, is analyzed
  exactly as [Sources](#sources) states.
- In a recursive list, a source may read neither the clause's own name, outside
  its own recursive term, nor the name of a clause declared after it. A source
  naming one, at any depth — a subquery, a predicate, or a nested `WITH` body —
  is rejected as
  `WITH RECURSIVE <name> may read itself only as a FROM or JOIN source of the
  branch after its last UNION or UNION ALL.` and
  `WITH clause <name> is read before its declaration; declare it before the
  clause that reads it.`, rather than read as the table of that name. A `WITH`
  list nested inside declares that name anew, so it shadows the clause as it
  shadows any other, and a schema-qualified name still names a table.
- The branches before the last are the clause's **first term**, analyzed by the
  [set operation](#set-operations) rules, and they give the clause's columns,
  which a column list on the `WITH` name renames as [Sources](#sources) states.
  The **recursive term**, the last branch, reads those columns through the
  clause, so a placeholder compared with one of them is typed from it.
- A plain `SELECT` of the first term, written in parentheses or not, may omit
  `FROM`, which is how a series' seed row is written, and is analyzed over no
  source as [Sources](#sources) states every `FROM`-less `SELECT` is.
- Each column of the recursive term must resolve, by the set operation type
  rules, to the type the first term states, as PostgreSQL requires. A column
  that resolves to another type is rejected as
  `Recursive WITH clause levels column level has type integer in its first term
  but bigint overall; cast it in the first term, such as level::bigint`, so the
  cast is written in the first term.
- A column is nullable when either term's is. A column the recursive term alone
  makes nullable makes **every** column of the clause nullable, because the
  recursive term read them all before that was known.
- `SEARCH` and `CYCLE` are rejected on every `WITH` clause, recursive or not,
  as `SEARCH and CYCLE clauses are not supported.`, because each adds a column
  the clause's own `SELECT` does not state.
- The body's branch count, its operators, its `ORDER BY`, and its `LIMIT` and
  `OFFSET` follow the [set operation](#set-operations) rules, `MINUS` included.
  Where the recursive term may read the clause — once, outside a subquery, and
  not on the nullable side of an outer join — and whether a recursive body may
  be ordered or paged stay PostgreSQL's own checks.

## Writes

A write targets exactly one table of its entry's schema, whose rows it changes.
An `UPDATE` and a `DELETE` may read further sources of that schema to select
those rows, as
[Added sources in `UPDATE` and `DELETE`](#added-sources-in-update-and-delete)
states.

| Statement | Accepted shape |
| --- | --- |
| `INSERT` | an explicit column list and a row source — `VALUES` rows or a `SELECT` — writing one value per written column by position, each a placeholder or an expression that binds none, with an optional `ON CONFLICT` clause |
| `UPDATE` | `SET` assignments that each assign one direct column a placeholder, arithmetic that writes a placeholder beside a numeric column, or an expression that binds none, with an optional `FROM` clause of added sources and an optional `WHERE` using the read predicate forms |
| `DELETE` | one target table, with an optional `USING` clause of added sources and an optional `WHERE` using the read predicate forms |

```sql
-- name: CreateAuthor :one
INSERT INTO authors (name, bio)
VALUES ($1, $2)
RETURNING *;

-- name: UpdateAuthorBio :exec
UPDATE authors
SET bio = $2
WHERE id = $1;

-- name: DeleteAuthor :exec
DELETE
FROM authors
WHERE id = $1;
```

An `INSERT` writes its rows either from `VALUES` rows or from a `SELECT`, each
of which may be written inside parentheses, at any depth, as in
`(VALUES ($1))`. Every `VALUES` row pairs with the column list by position and
must write one value per written column, and a placeholder repeated across rows
is one parameter bound at each of its positions:

```sql
-- name: CreateAuthors :exec
INSERT INTO authors (name, bio)
VALUES (:firstName, :bio),
       (:secondName, :bio);

-- name: CreateTeamMemberships :exec
INSERT INTO memberships (team_id, user_id)
SELECT :teamId, unnest(:userIds::bigint[]);
```

`CreateAuthors` generates
`createAuthors(String firstName, String bio, String secondName)` and binds
`(firstName, bio, secondName, bio)`.

The `SELECT` an `INSERT` writes its rows from is analyzed by the rules
[Sources](#sources) states for an analyzed nested read: its sources resolve, its
join conditions, `WHERE`, and pagination placeholders are typed by those clause
rules, and it may declare `WITH` clauses of its own. It may also omit `FROM`,
which writes one row of values, as `CreateTeamMemberships` does, and it sees
no source of the insert, so it cannot read the target table through its name.
Its items pair with the column list by position and must match its count, a
wildcard standing for the columns of its source in schema order:

- a placeholder item is typed by the column it is written into, and an indexed
  one is named after that column, exactly as a `VALUES` value is, so
  `CreateTeamMemberships` generates
  `createTeamMemberships(Long teamId, List<Long> userIds)`;
- a cast placeholder item is typed by its cast and named after that column too;
- a direct column only resolves against the select's own sources, because it
  binds nothing, and so does each column a wildcard expands to;
- every other item reaches the database as written, and a cast placeholder
  inside one is typed by its own cast, as in
  `unnest(:userIds::bigint[])` above.

A written column may carry an array subscript or slice, as in
`SET labels[1] = $1::text` or `INSERT INTO stages (id, labels[1])`. Such a
target is not a direct column: it writes one element or one range, so its value
is not typed from the array column and a placeholder value needs a stated type,
while the array column itself must exist in the written table and the subscript
reaches the database as written. An uncast placeholder written there is rejected
as an unanalyzed placeholder location, in an `UPDATE` or `DO UPDATE` assignment,
in a `VALUES` value, and in an item of an insert's `SELECT` alike, unless
another occurrence of the same parameter states the type, as
[Parameters](#parameters) states: `UPDATE authors SET labels[1] = :l WHERE
name = :l` executes `SET labels[1] = ?::varchar`.

### Added sources in `UPDATE` and `DELETE`

An `UPDATE` may select the rows it writes through an `UPDATE ... FROM` clause,
and a `DELETE` through a `DELETE ... USING` clause. The write still targets one
table, whose rows it changes, while the added sources only decide which of its
rows it writes and what the write may read:

```sql
-- name: SetRoyaltyAmountsByCountry :exec
UPDATE royalties r
SET amount = :amount
FROM authors a
WHERE a.id = r.author_id
  AND a.country = :country;

-- name: DeleteAuthorRoyalties :many
DELETE
FROM royalties r
    USING authors a
WHERE a.id = r.author_id
  AND a.name = :name
RETURNING r.id, a.name;
```

`SetRoyaltyAmountsByCountry` generates
`setRoyaltyAmountsByCountry(BigDecimal amount, String country)`, whose second
parameter is typed and named from `authors.country`, and
`DeleteAuthorRoyalties` returns one record of the deleted royalty's `id` and
its author's `name`.

- An `UPDATE ... FROM` clause takes one source followed by joins of every
  supported kind and by further comma-separated sources, by the join rules
  [Sources](#sources) states.
- A `DELETE ... USING` clause takes a comma-separated list of sources, and no
  join: JSqlParser does not read a join there, so `USING a JOIN b` fails to
  parse.
- Each added source is a table of the entry's schema, a `WITH` clause of the
  write in scope, or an aliased subquery, `LATERAL` or not, resolved exactly as
  a read's source is, so a doubly parenthesized source and a subquery without
  an alias keep their diagnostics. A `LATERAL` source reads the sources of its
  own clause written before it and never the target, which is in no join group,
  so a reference to the target is rejected as
  `Unknown source qualifier in query: <name>`.
- A join condition inside `FROM` sees only the sources of the join group it is
  written onto, up to and including its own joined source, because PostgreSQL
  binds a `JOIN` more tightly than a comma. The target is in no join group, so
  a condition that names it is rejected as
  `Unknown source qualifier in query: <name>`, as PostgreSQL also rejects it.
  Its placeholders are typed by the `WHERE` predicate rules.
- The `WHERE` predicate reads the target and every added source as one level,
  with the write's `WITH` clauses in scope of its predicate subqueries, so a
  placeholder compared with a column of an added source is typed and named from
  that column. `SET` assignments keep reading the target's columns alone.
- The exposed names of the target and of every added source must differ, as the
  sources of a read must, so a repeated name is rejected as
  `Duplicate source name in query: <name>`.
- Every column read from a null-extended source is nullable, in `RETURNING` as
  in a read's projection, and the target, which is in no join group, is never
  null-extended.
- Placeholders bind in the textual order of the query, across the `SET`
  assignments, the added sources and their join conditions, and the `WHERE`
  predicate.

### Values that bind no placeholder

An `INSERT` value or an `UPDATE` assignment that contains no placeholder — such
as `DEFAULT`, a literal, `NULL`, `now()`, or `version + 1` — contributes no
generated parameter and reaches the database exactly as written. Its target
column must exist in the written table, but nothing binds it, so its type need
not be one sqlcj maps. The placeholders beside it keep their own `$N` or `:name`
numbering and textual binding order:

```sql
-- name: TouchAuthor :exec
UPDATE authors
SET bio = $2,
    updated_at = now(),
    version = version + 1
WHERE id = $1;
```

`TouchAuthor` generates `touchAuthor(Long id, String bio)` and binds `(bio, id)`,
exactly as it would without the two non-binding assignments. A write whose every
value binds no placeholder, such as
`UPDATE authors SET version = version + 1`, generates a method without
parameters.

An `INSERT` value or an `UPDATE` assignment may also compute a value from a cast
placeholder, which is typed by its cast wherever it appears inside the value:

```sql
-- name: UpdateAuthorBioOrKeep :exec
UPDATE authors
SET bio = COALESCE(:bio::text, bio)
WHERE id = :id;
```

`UpdateAuthorBioOrKeep` generates `updateAuthorBioOrKeep(String bio, Long id)`
and keeps the assignment bound before the predicate. A cast placeholder that is
the whole value, as in `SET bio = :bio::text`, is typed by its cast as well and
named after its column. A value that contains an uncast placeholder, such as
`COALESCE($2, bio)`, stays rejected unless another occurrence of the same
parameter states the type, as [Parameters](#parameters) states:
`SET bio = COALESCE(:bio, bio) WHERE id = :id AND bio = :bio` executes
`COALESCE(?::text, bio)`.

An assignment may also compute its value from a numeric column and a
placeholder. A placeholder written as a direct operand of `+`, `-`, `*`, or `/`
beside a direct numeric column takes that column's type and name, exactly as
[Predicates](#predicates) states for a comparison operand, through nested
arithmetic and parentheses and on either side of the operator:

```sql
-- name: ReserveStock :exec
UPDATE stock
SET reserved = reserved + :qty
WHERE id = :id;
```

`ReserveStock` generates `reserveStock(Integer qty, Long id)`. An indexed
placeholder is named after the column that types it, so
`SET version = version + $1 WHERE id = $2` binds the parameters `version` and
`id` and executes `SET version = version + ? WHERE id = ?`. The column resolves
against the sources the write's `WHERE` clause reads, and a placeholder beside
a date, time, interval, enum, array, or unmapped column keeps needing a cast:
`SET age = age + :d` on an `INTERVAL` column stays rejected, while
`SET version = version + :n::int` is typed by its own cast.

### Upsert with `ON CONFLICT`

An `INSERT` may end with one conflict clause that names which conflict it
handles, followed by one action:

| Target | Accepted shape |
| --- | --- |
| none | accepted with `DO NOTHING`, which needs no target; `DO UPDATE` requires one |
| a column list | a parenthesized list of plain column names of the inserted table, with an optional predicate, as in `ON CONFLICT (code) WHERE active` |
| `ON CONSTRAINT name` | accepted with either action; the name is resolved by PostgreSQL |

| Action | Accepted shape |
| --- | --- |
| `DO NOTHING` | no assignment, so the statement binds only the rows its row source writes |
| `DO UPDATE SET` | assignments analyzed exactly as `UPDATE` assignments are, where a value may also be `EXCLUDED.column`, with an optional `WHERE` predicate |

```sql
-- name: UpsertAuthor :one
INSERT INTO authors (id, name, bio)
VALUES (:id, :name, :bio)
ON CONFLICT (id) DO UPDATE
SET name = EXCLUDED.name,
    bio = :bio,
    version = authors.version + 1,
    updated_at = now()
RETURNING *;
```

`UpsertAuthor` generates `upsertAuthor(Long id, String name, String bio)` and
returns the `AuthorsRow` it inserted or updated.

A `DO UPDATE` placeholder is written after the `VALUES` placeholders, so it
binds after them: on a two-value insert,
`ON CONFLICT (id) DO UPDATE SET active = $3` binds `$1`, `$2`, and `$3` in that
order, and the repeated `:bio` above is bound at both of its positions. A
`DO UPDATE` placeholder is typed by its assigned column, or by its own cast
wherever a cast appears inside the assigned value.

Arithmetic in a `DO UPDATE` assignment types a placeholder as it does in an
`UPDATE`, but the assignment reads both the stored row and the proposed one, so
qualify the column it is written beside: `SET version = authors.version + $4`
and `SET version = EXCLUDED.version + $4` each type `$4` from `version`, while
an unqualified `SET version = version + $4` is rejected as
`Ambiguous column reference 'version' in sources: authors, EXCLUDED`, as
PostgreSQL also reports it.

`EXCLUDED.column` reads the proposed row, and that column must exist in the
inserted table. An `EXCLUDED` reference inside a larger expression is not
resolved, as no other computed write value is, so PostgreSQL checks it. sqlcj
matches neither the conflict target against a unique index nor a constraint
name against the schema; PostgreSQL resolves both.

Either predicate uses the read predicate forms, and a placeholder in one is
typed exactly as the same comparison types it in a `WHERE` clause:

```sql
-- name: PublishAuthorIfNewer :optional
INSERT INTO authors (id, name, version)
VALUES ($1, $2, $3)
ON CONFLICT (name) WHERE active DO UPDATE
SET version = EXCLUDED.version
WHERE authors.version < EXCLUDED.version
  AND authors.name <> $4
RETURNING id, name, version;
```

The two predicates read different sources:

- a conflict-target predicate reads the inserted table alone, under the name
  that table exposes, which is its alias when the `INSERT` writes one, as in
  `INSERT INTO authors AS a`;
- a `DO UPDATE ... WHERE` predicate reads both the stored row, under the same
  exposed name, and the proposed row as `EXCLUDED`. Both carry the same
  columns, so an unqualified column compared with a placeholder there is
  ambiguous, as PostgreSQL also reports it; write `authors.version` or
  `EXCLUDED.version`. A `DO UPDATE` assignment value reads the same two
  sources, so an unqualified column written beside a placeholder in one is
  ambiguous too.

A placeholder in a conflict-target predicate is typed and bound like any other,
but PostgreSQL chooses the arbiter index when it plans the statement rather than
when it runs it, so a parameterized target predicate stops matching a partial
unique index once the statement is executed under a generic plan and the insert
then fails. Write a target predicate with literals that imply the index's own
predicate, as in `WHERE active` or `WHERE active = TRUE`, and keep the
placeholders in the `DO UPDATE ... WHERE` predicate.

Every conflict placeholder binds in the textual order the query writes it, so
`ON CONFLICT (name) WHERE active DO UPDATE SET bio = $4 WHERE authors.version < $3`
on a two-value insert binds `$1`, `$2`, `$4`, and `$3` in that order, while each
generated method parameter keeps its own index.

A `DO NOTHING` action writes no row when a conflict occurs, so
`DO NOTHING ... RETURNING` returns no row on conflict and suits `:optional` or
`:many` rather than `:one`. A `DO UPDATE ... WHERE` whose predicate does not
hold writes no row either, so it returns none as well. A `DO UPDATE` without a
predicate always returns the row it inserted or updated.

Every other conflict form is rejected on every insert, whether `:exec` or
returning: a `DO UPDATE` without a target, which is rejected naming the two
targets it accepts, and a target element that is an expression or carries a
collation or an operator class.

### `RETURNING`

A supported `INSERT`, `UPDATE`, or `DELETE` declared `:one`, `:optional`, or
`:many` may end with a `RETURNING` clause that lists any of:

- direct columns of the write's sources — the target and, on a joined write,
  every source its `FROM` or `USING` clause adds — in the order they are
  declared,
- an expression with a cast and a result alias, which the cast types, or
- a wildcard of the target, which returns the target table's complete row: a
  bare `*` on a single-table write, and `<target>.*` on any write, written with
  the name the target exposes, which is its alias when the write declares one.
  A clause that is exactly such a wildcard returns the target table's shared
  `<TableName>Row` record; written beside another returned item, the wildcard is
  one component holding that same row, named after the name the target exposes,
  so `RETURNING u.*, p.nickname` returns `UsersRow u` beside `String nickname`
  and `RETURNING *, id` returns `UsersRow users` beside `Long id`.

A returned column may carry an alias, written as `id AS user_id` or `id user_id`,
which names its result component exactly as a `SELECT` item's alias does, while
its type comes from the schema column and its nullability from that column and
its source, so a column of a null-extended source is nullable.

A returned cast is typed and named exactly as a cast
[projection](#projections) is: the result column takes the cast type, which may
be a declared enum type or a one-dimensional array, its component is named after
the required alias, and it is non-null only where the cast's operand is one
sqlcj knows reads no `NULL`, resolved against the write's sources. So an
upsert's `RETURNING id, (xmax = 0)::boolean AS inserted` returns a non-null
`Long id` beside a nullable `Boolean inserted`, while `RETURNING id::text AS v`
of a `NOT NULL` target column is non-null. The operand reaches the database as
written, so PostgreSQL rather than sqlcj checks it, and a placeholder a cast
inside the clause types binds in the statement's textual order like any other.
A cast written beside a target wildcard is one result column after the embedded
row, so `RETURNING *, (xmax = 0)::boolean AS inserted` returns `UsersRow users`
beside `Boolean inserted`.

A returned cast names one result component, so it requires an alias: written
without one it is rejected as
`<cast> requires a result alias, such as <cast> AS <alias>.`, naming the cast as
the query writes it, and a cast type sqlcj does not map is rejected as
`Result column '<name>' has unsupported cast type <T>`, exactly as a cast
projection reports it.

A returning write produces the same result shape, positional row mapper, and
cardinality behavior as a read, so a database-generated `SERIAL` or `BIGSERIAL`
value is read back with its declared type. A clause that is exactly a wildcard
of the target returns the target table's shared `<TableName>Row` record, on a
joined and on a single-table write alike, while a `RETURNING` column list,
including one whose items are a wildcard of the target and another column, keeps
the query's own `<QueryName>Result` record, except that a list of exactly one
column that cannot be NULL returns that column's value, so a `:one`
`RETURNING id` of a `BIGSERIAL`, identity, or primary-key column returns
`Long`, and of a `uuid` key returns `UUID`.

An unknown column and `RETURNING` on `:exec` are rejected, and every other
computed `RETURNING` item, with or without an alias, is rejected as
`Cannot infer the type of <expression> in RETURNING; state it with a cast and an
alias, such as <operand>::<type> AS <alias>`, naming the expression as the query
writes it and the cast that states its type, under the query's own alias where
it writes one, on one line. A reference written with an array subscript or
slice, such as `RETURNING labels[1]` or `RETURNING labels[1:2] AS pair`, is not
a direct column either, so it is rejected as a computed item, with or without an
alias, and `RETURNING labels[1]::text AS first` states its type.

A wildcard returns the complete row of the target alone, so:

- an aliased wildcard, bare or qualified, is rejected as
  `RETURNING <wildcard> must not be aliased.`, and a modified one, such as
  `RETURNING * EXCEPT (id)`, as `RETURNING <wildcard> must not be modified.`;
- a wildcard whose qualifier names no source of the write, the `old` and `new`
  row aliases of a write included, is rejected as
  `Unknown source qualifier in query: <name>`;
- a wildcard of an added source is rejected as
  `RETURNING <name>.* is not supported; return the columns of <name> by name.`;
- a bare `*` on a joined write, which PostgreSQL returns the columns of every
  source for, is rejected as
  `RETURNING * is not supported with UPDATE ... FROM or DELETE ... USING; write
  RETURNING <target>.* for the target's row.`

A returned wildcard reaches the database as the columns it was analyzed as,
written under the name the write exposes its target as, which
[Wildcards in the executed statement](#wildcards-in-the-executed-statement)
states.

`RETURNING *` and `RETURNING <target>.*` expand the target's columns, so a
column the schema recorded without a mapped type is rejected there as
`Column '<c>' has unsupported type <T>; a wildcard selects it, so list the
columns the query needs instead.`, exactly as a `SELECT` wildcard reports it.

A returning insert accepts every accepted row source — several `VALUES` rows, a
parenthesized row source, and a `SELECT` — and a returning `UPDATE` and
`DELETE` accept the added sources
[Added sources in `UPDATE` and `DELETE`](#added-sources-in-update-and-delete)
states. An accepted `ON CONFLICT` clause is analyzed the same way with and
without `RETURNING`.

A write may declare `WITH` clauses of its own, with or without `RETURNING`.
Each body is analyzed by the rules [Sources](#sources) states, so its
placeholders are typed from its own columns, while the returned columns stay
the write target's. Such a clause is read by the `SELECT` an `INSERT` writes
its rows from, which resolves a source named like one of them, and otherwise
only by a predicate subquery of the write's `WHERE` or of a conflict predicate,
which sees the write's `WITH` clauses and the target beside its own sources, as
[Predicates](#predicates) states. An `INSERT` may write its `WITH` clauses
before the statement or after the column list, where they belong to the row
source, and either placement is analyzed and read the same way, on a `SELECT`
and on a `VALUES` row source alike.

### Batch writes

A write without `RETURNING` may be declared `:batchexec` instead of `:exec`, in
order to execute it once per row of one list as a single JDBC batch. Every
statement shape `:exec` accepts is accepted — a single-row, multi-row, and
`SELECT`-sourced `INSERT`, an `ON CONFLICT` upsert, an `UPDATE` with and without
`FROM`, and a `DELETE` with and without `USING` — and the statement is analyzed
exactly as `:exec` analyzes it, so its parameters, their types, and their
binding order are the same.

```sql
-- name: InsertAuthors :batchexec
INSERT INTO authors (name, bio)
VALUES ($1, $2);
```

`InsertAuthors` generates the nested record
`InsertAuthorsParams(String name, String bio)` and the method
`int[] insertAuthors(List<InsertAuthorsParams> batch)`, which executes the
statement once per element of `batch`, in the order of the list, as one JDBC
batch through `QueryExecutor.executeBatch`, and returns the affected-row count
the driver reported for each element, in that order and unchanged. An empty list
executes nothing and returns an empty array.

The record holds one component per parameter, in logical parameter order and
with the Java types and the nullness the `:exec` method's parameters have, so a
repeated placeholder is one component bound at each of its positions and a
query that binds no parameter generates a record without components. A `null`
for a non-null component raises `NullPointerException` where the row is built,
in the record's compact constructor, which
[Parameter nullness](#parameter-nullness) states. A `null` list raises
`NullPointerException` while the method builds its batch, before the executor
runs, and so does a `null` element, so such a call executes nothing.

A record with components is built either through its canonical constructor or
through the builder it nests, as
[One record for a query's parameters](#one-record-for-a-querys-parameters)
shows: `InsertAuthorsParams.builder().name("Ada").bio("Reader").build()` is the
row `new InsertAuthorsParams("Ada", "Reader")`. The one record without
components, which only a query that binds no parameter generates, nests no
builder, because it has no component to set.

What a batch leaves behind when one of its rows fails, which transaction it
runs in, and what the PostgreSQL driver reports when it rewrites batched
inserts are stated in
[PostgreSQL Support](postgresql.md#connection-ownership-and-transactions).

## Parameters

A query writes its parameters either as PostgreSQL `$N` placeholders or as
`:name` placeholders, and one query uses one of the two forms. The compiler
replaces each real placeholder token with a JDBC `?`, so `$1` or `:id` inside a
string literal, a quoted identifier, or a comment is not a parameter. The
executed statement differs from the written one in four ways and nowhere
else: those placeholders, the `::<type>` sqlcj writes directly after the `?` of
an occurrence it types from another occurrence of the same parameter, which the
mixed-occurrence rule below states, the columns of each expanded wildcard,
which
[Wildcards in the executed statement](#wildcards-in-the-executed-statement)
states, and each JSONB key-existence operator `?`, `?|`, and `?&`, which is
written doubled as `??`, `??|`, and `??&`, the escape the PostgreSQL driver
reads as the operator itself rather than as a placeholder.

- Placeholder indexes must be positive and contiguous from `$1`.
- A named placeholder is a colon followed directly by an unquoted name of ASCII
  letters, digits, and underscores that does not start with a digit, such as
  `:userId`. Names are compared exactly as written, so `:term` and `:Term` are
  two parameters, and a name spelled like a SQL keyword, such as `:limit`,
  `:user`, or `:year`, is an ordinary name.
- Each distinct name is one parameter, numbered by its first textual
  occurrence, and every occurrence of that name is bound at its own `?`
  position.
- A named placeholder is accepted wherever a `$N` placeholder is, and names its
  generated method parameter after itself, so `LIMIT :pageSize` generates
  `pageSize` rather than `limit`.
- The Java type of a placeholder is the type of the column it is compared with,
  assigned to, or inserted into.
- The clause rules apply in an analyzed nested `SELECT` — a `WITH` body, a
  subquery source, a predicate subquery, and the `SELECT` an `INSERT` writes
  its rows from — exactly as they do at top level, so a placeholder of such a
  body's `ON`, `WHERE`, `LIMIT`, or `OFFSET` clause is typed and named from its
  own clause without a cast. A predicate subquery also types a placeholder from
  a column of the query around it, as [Predicates](#predicates) states, and an
  item of an insert's `SELECT` is typed and named by the column it is written
  into, as [Writes](#writes) states.
- A placeholder written as the direct operand of `::type` or
  `CAST(... AS type)` is typed by that cast instead, wherever it appears in an
  accepted statement: a projection, a join `ON` condition, `WHERE`, `GROUP BY`,
  `HAVING`, `ORDER BY`, `LIMIT`, `OFFSET`, `FETCH`, an `INSERT` value, an
  `UPDATE` or `DO UPDATE` assignment, a `WITH` body, and a subquery at any
  depth, such as `EXISTS`, `IN (SELECT ...)`, or a scalar subquery. The cast
  type may be any type a column may declare and sqlcj maps, including a declared
  enum name and a declared domain name, which is the type the domain is
  declared over, both written unquoted and matched case-insensitively, and a
  one-dimensional array, which binds a `List`. A cast type sqlcj does not map,
  such as `MONEY`, a multi-dimensional `INT[][]`, or an array of a domain, is
  rejected naming the placeholder and the type.
- A named cast placeholder keeps its own name. An indexed cast placeholder
  keeps the name of the column whose value it is — a compared column, the
  tested column of `IN` or `BETWEEN`, the tested column of a plain `LIKE` or
  `ILIKE` pattern, which is the shape that accepts an uncast pattern, the
  compared column of an analyzed `= ANY` list, or an inserted or assigned
  column — so `name = $1::text` names `name` as
  `name = $1` does. An indexed cast placeholder that is the whole `LIMIT` row
  count or `OFFSET` value is named `limit` or `offset`, as an uncast one is.
  These names come from the clause the placeholder stands in, in an analyzed
  nested `SELECT` as at top level, so `orders.total = $1::numeric` names
  `total` in a `WITH` body and in a predicate subquery alike. Every other
  indexed cast placeholder, including one in a clause or a nested query sqlcj
  does not analyze, is named `param<N>` after its own index, as in `param1` for
  `$1`, and colliding names take the usual numeric suffix.
- A placeholder written as a direct argument of a call of the function
  catalogue that [Reads](#reads) states, at a position that states a
  placeholder type — the string of `lower` and `upper`, every argument `trim`
  writes, the
  unit and the time zone of `date_trunc`, the key or keys of
  `pg_try_advisory_xact_lock`, and the offset of `lag` and `lead` — is typed by
  that position without a cast, in whatever clause the call stands, because
  PostgreSQL 16 infers the same type there. So `email = lower(:email)`,
  `SET name = lower(:name)`, `VALUES (..., lower(:email))`, and
  `SELECT lower(:x) AS y` each bind a `String`, and
  `pg_try_advisory_xact_lock($1)` a `Long`. Such an occurrence keeps its own
  name, which for an indexed placeholder is `param<N>`, is non-null unless the
  query tests its parameter for null, and stays a bare `?`. A position that
  states no placeholder type — the arguments of `coalesce`, `greatest`, and
  `least`, the argument of `nextval`, the value and the default of `lag` and
  `lead`, the argument of `first_value` and `last_value`, and the truncated
  value of `date_trunc` — still needs a cast or another occurrence, so
  `coalesce(:x, name)` is rejected as it was. A cast around the argument states
  the argument itself, so `lower(:x::text)` is typed by that cast rather than by
  the position.
- A clause and a cast type a parameter before its call does, at every
  occurrence of that parameter, so a query that compiles without the call rule
  keeps the parameter and the statement it has:
  `SELECT lower($1) AS n FROM events WHERE label = $1` binds the parameter
  `label` its `WHERE` clause names, of the type that `text` column states, and
  executes `lower(?::text)`. A call-typed
  parameter types an uncast occurrence elsewhere as a clause-typed one does,
  and two positions of one parameter that state different Java types are
  rejected as conflicting, as two clause-typed occurrences are.
- A column written with an array subscript or slice names no parameter, because
  the parameter beside it is one element rather than the column's value, so an
  indexed cast placeholder there is `param<N>` and a named one keeps its own
  name: `labels[1] = $1::text` binds `param1`, where `labels = $1::text` would
  bind `labels`.
- Every placeholder occurrence binds in textual order across the clauses and
  nesting depths above, whatever order sqlcj analyzes those clauses in, so a
  projected placeholder binds before a `WHERE` one and
  `OFFSET $2::int LIMIT $1::int` binds the offset first.
- Occurrences of one placeholder may mix a cast and an uncast location, and the
  parameter keeps the name and type of the first occurrence a clause or a cast
  types, so `(:name::text IS NULL OR name = :name)` is one `String` parameter
  named `name`.
- One typed occurrence types the others, so one cast per parameter is enough.
  An occurrence that neither a clause nor a cast types takes the parameter of
  the first occurrence of the same placeholder, in textual order, that one of
  them types, wherever the two stand — in another clause, inside an expression
  no clause rule analyzes, or in a nested query — and sqlcj writes that
  parameter's PostgreSQL type at it, `?::<type>` in place of `?`, so PostgreSQL
  types the value bound there. The search filter
  `(:q::text IS NULL OR name ILIKE '%' || :q || '%')` therefore executes as
  `(?::text IS NULL OR name ILIKE '%' || ?::text || '%')`, and
  `(:email IS NULL OR email = :email)`, whose type comes from the compared
  column, as `(?::varchar IS NULL OR email = ?)`. A clause- or
  cast-typed occurrence stays a bare `?`, so a query whose every occurrence one
  of them types executes exactly the statement it writes, apart from its
  expanded wildcards and its doubled key-existence operators. The written type
  is PostgreSQL's own name of the parameter's type: `int2`, `int4`, `int8`,
  `bool`, `varchar`, or `bpchar` for a blank-padded character type, `text`,
  `date`, `time`, `timestamp`, `timestamptz`, `numeric`, `float4`, `float8`,
  `uuid`, `bytea`, `json`, `jsonb`, `citext`, `inet`, `cidr`, `macaddr`,
  `macaddr8`, `interval`, an enum type's declared name, or the element name
  followed by `[]` for an array.
- Mixing `$N` and `:name` placeholders in one query is rejected, a
  `:<group>.<field>` placeholder counting as the named form, as are
  anonymous `?` placeholders, a quoted name such as `:"x"`, an `&name`
  placeholder, and a qualified form outside one group and one field, such as
  `:a.b.c`, `: a . b`, or `:"a".b`; the accepted group form is stated in
  [Parameter groups](#parameter-groups). A `?` written as the JSONB
  key-existence operator is that operator rather than an anonymous
  placeholder, as [Predicates](#predicates) states, so only a `?` written where
  a value belongs is rejected: `meta ? $1` is accepted and `meta ? ?` is not.
- A placeholder neither a clause, a cast, nor a catalogue position types, at
  any occurrence of its
  parameter — for example
  `ORDER BY $1`, `lower(name) = :name`, or `(:x)::int`, whose placeholder is not
  the direct operand of its cast — is rejected rather than left unbound, as
  `Cannot infer the type of :name in lower(name) = :name; state it with a cast,
  such as :name::<type>`, which names no type of its own, because sqlcj infers
  none for such a placeholder. The diagnostic writes the placeholder as the
  query spells it, `$1` or `:name`, and names where the query writes it: the
  smallest expression written around the placeholder, on one line, with
  whatever separates two tokens written as one space. A concatenated pattern is
  therefore named in its whole `LIKE` predicate and an `IN` list in its `IN`
  predicate, while a placeholder written inside no expression stands alone in
  its clause and is named by the keyword that opens that clause, in upper case:
  `SELECT`, `DISTINCT ON`, `ON`, `WHERE`, `GROUP BY`, `HAVING`, `ORDER BY`,
  `LIMIT`, `OFFSET`, `FETCH`, `VALUES`, `SET`, or `RETURNING`. One query reports
  the first occurrence, in textual order, of its first such parameter, after the
  rules of its clauses have run, so a clause's own rejection comes first and an
  uncast occurrence another occurrence types is not reported at all.

### Logical order versus textual order

The two orders are distinct and both are observable:

- **Logical order** is placeholder index order. It is the order of the generated
  method parameters: `$1` is the first method parameter, `$2` the second. In a
  named query it is first-occurrence order: the name written first is the first
  method parameter. A query that generates a `<QueryName>Params` record states
  that same order as its components.
- **Textual order** is the order in which placeholder tokens appear in the SQL.
  It is the JDBC binding order of the generated `?` positions.

`UpdateAuthorBio` above reads `$1` in its `WHERE` clause but writes `$2` first
in its `SET` clause, so the generated method takes `(id, bio)` and binds
`(bio, id)`:

```java
public int updateAuthorBio(Long id, @Nullable String bio) {
    Objects.requireNonNull(id, "Parameter 'id' of query 'UpdateAuthorBio' in AuthorRepository must not be null");

    return executor.execute(
            "AuthorRepository",
            "UpdateAuthorBio",
            """
            /* sqlcj AuthorRepository.updateAuthorBio */
            UPDATE authors
            SET bio = ?
            WHERE id = ?;""",
            Arrays.<@Nullable Object>asList(bio, id)
    );
}
```

An index and a name may repeat. A repeated index produces one method parameter,
named and typed from the first occurrence a clause or a cast types, and its
value is bound at every
textual position where the index occurs; a repeated name behaves the same way
and keeps its own name. Occurrences of one index or one name whose inferred Java
types differ are rejected.

`UpdateAuthorBio` written with named placeholders states the same two orders:

```sql
-- name: UpdateAuthorBio :exec
UPDATE authors
SET bio = :bio
WHERE id = :id;
```

The generated method takes `(bio, id)`, because `:bio` occurs first, and binds
`(bio, id)`.

### Parameter nullness

A generated parameter is nullable exactly where the query gives a `null`
argument a meaning. Every other parameter is non-null, and a `null` passed to
one of them raises `NullPointerException` at once, before the statement runs,
with the message
`Parameter '<parameter>' of query '<QueryName>' in <Repository> must not be
null`. The nullable parameters are annotated `@Nullable`, as [Generated
Java](#generated-java) states, so a Kotlin caller and a null checker read the
rule from the class files.

A parameter is nullable when **any** occurrence of it is:

- the tested value of `IS NULL` or `IS NOT NULL`, including the `ISNULL` and
  `NOTNULL` spellings, as `:search` is in
  `(:search::text IS NULL OR title ILIKE '%' || :search || '%')`;
- either side of `IS DISTINCT FROM` or `IS NOT DISTINCT FROM`, as in
  `assignee_id IS NOT DISTINCT FROM :assigneeId::int8`;
- an argument of an unqualified `COALESCE` or `NULLIF`, as in
  `priority = COALESCE(:priority::int2, priority)`;
- the whole value written into a nullable column by `INSERT ... VALUES`,
  `UPDATE ... SET`, or `ON CONFLICT ... DO UPDATE SET`, as `bio` is in
  `INSERT INTO authors (name, bio) VALUES (:name, :bio)`, where `name` is
  `NOT NULL` and `bio` is not.

The tested value is the placeholder itself, a cast chain of it, or a
parenthesized one, so `(:x)::int IS NULL` tests `:x` while `lower(:x) IS NULL`
does not: a placeholder another expression computes with is not the value the
test reads.

Every other position is non-null, including a placeholder:

- compared with `=`, `<>`, `<`, `IN`, `= ANY`, `LIKE`, or `BETWEEN`, or read by
  a `CASE WHEN` comparison, such as the sort key of a criteria query;
- used as the `LIMIT` row count or the `OFFSET` value;
- written into a `NOT NULL` column, whatever default that column declares,
  because the column's own nullability decides alone: a `null` written into a
  column with a default would store SQL `NULL` rather than that default, which
  only a nullable target accepts;
- written as an item of the `SELECT` an `INSERT` reads its rows from.

A list parameter stays non-null while its elements stay nullable, as in
`List<@Nullable Long> ids`, because a SQL array may hold a `NULL` element.

The same rule applies to the components of a `<QueryName>Params` record, whose
compact constructor and whose builder's `build()` both reject a `null` for each
non-null component, with the same message, so a row fails where it is built
rather than where the query binds it. A method that takes such a record rejects
a `null` record itself, with `Parameter 'params' of query '<QueryName>' in
<Repository> must not be null`, before any execution.

```sql
-- name: UpsertAuthor :one
INSERT INTO authors (id, name, bio)
VALUES (:id, :name, :bio)
ON CONFLICT (id) DO UPDATE
    SET name = EXCLUDED.name, bio = EXCLUDED.bio
RETURNING *;
```

`UpsertAuthor` generates
`upsertAuthor(Long id, String name, @Nullable String bio)`,
because `authors.id` and `authors.name` are `NOT NULL` while `authors.bio` is
not, and `upsertAuthor(1L, null, null)` fails with
`Parameter 'name' of query 'UpsertAuthor' in AuthorRepository must not be null`
instead of reaching the database.

Widening a parameter to `@Nullable` later is source-compatible for its callers,
while narrowing one is not, so a position sqlcj does not read as nullable today
may become nullable in a later version.

### Parameter groups

A named placeholder may name one **parameter group** and one field of it,
written `:<group>.<field>`, so that the parameters that belong together are
passed as one object: `LIMIT :page.size OFFSET :page.offset` gives the
generated method one `page` parameter instead of two `Integer` ones.

- The group and the field are unquoted names of ASCII letters, digits, and
  underscores that do not start with a digit, exactly the names a plain `:name`
  placeholder writes, and the colon, the group, the `.`, and the field follow
  each other without a space.
- A group placeholder is a named placeholder, so it may stand beside `:name`
  placeholders of the same query, while a `$N` placeholder beside either is the
  rejected mixing of the two forms.
- A group placeholder stands wherever a plain named one stands and is typed and
  null-marked by the same rules. It may be the operand of a cast, as in
  `:criteria.search::text`, and it may repeat: every occurrence of one
  `:<group>.<field>` is one parameter, bound at each of its own positions, and
  one typed occurrence types the others.
- The name a group placeholder states is the group and the field together, so
  `:criteria.name` and `:name` are two parameters of one query.

Each group a query uses becomes **one** method parameter, named in lower camel
case after the group and typed by a record the repository nests, named in upper
camel case after the group; see
[Generated Java Names](configuration.md#generated-java-names). The record's
components are the group's fields, each named in lower camel case and typed and
null-marked exactly as the plain placeholder of that use would be, so a field a
null test guards is `@Nullable` while a `LIMIT` field is a non-null `Integer`;
see [Parameter nullness](#parameter-nullness).

The method parameters stay ordered by first occurrence, with a group standing at
its first field, so a query whose first placeholder is `:criteria.search` and
whose page follows takes `(criteria, page)`. Binding is unchanged as well: every
occurrence binds at its own `?` in textual order, read from the component of its
group.

One group is one record per repository. Every query of the entry that uses the
group must therefore give it the same fields: they may come in any order, and
each must agree in Java type and in nullness. The record is generated once,
directly before the members of the first query that uses the group, and that
query defines the components and their order. A later query that uses the group
differently is rejected at its own header, naming the defining query and the
line it stands at:

```text
/home/dev/project/sql/queries.sql:7: Invalid query 'ListAuthorNames': parameter group 'page' differs from its use in query 'ListAuthorPage' at line 1: fields (size, offset) there, (size) here; rename one of the two groups
/home/dev/project/sql/queries.sql:7: Invalid query 'FindAuthors': parameter group 'criteria' differs from its use in query 'SearchAuthors' at line 1: field key is Long there, String here; rename one of the two groups
/home/dev/project/sql/queries.sql:7: Invalid query 'FindAuthors': parameter group 'criteria' differs from its use in query 'SearchAuthors' at line 1: field term is nullable there, non-null here; rename one of the two groups
```

A group record is built through the builder it nests: `builder()` opens one,
one setter per component returns the builder, and `build()` returns the record.
A non-null component is checked in `build()` and in the record's own compact
constructor alike, so a field left unset or set to `null` raises
`NullPointerException` where the record is built, with the message
`Field 'size' of AuthorRepository.Page must not be null`, and the generated
method rejects a `null` group itself, with
`Parameter 'page' of query 'ListAuthorPage' in AuthorRepository must not be
null`, before any execution.

A field named `build` or `builder` would take a name its own builder uses, so it
is suffixed as a colliding name is, becoming `build1` and `builder1`.

Two group names are rejected while the repository's names are resolved:

- a group whose record would be `Builder`, the name every group record's builder
  takes, rejected as `Parameter group 'builder' generates the record Builder,
  which every group record's builder is named; rename the group`;
- a group whose record would be equal ignoring case to another type the
  repository names — its own class, a row record it uses, a result record, a
  batch parameter record, or another group's record — rejected as
  `Parameter group 'authorsrow' generates the record Authorsrow, which is equal
  ignoring case to the row record AuthorsRow of table 'authors'; rename the
  group`.

A `:batchexec` query cannot use a group placeholder, because it already takes
one generated record per row; such a query is rejected as
`A :batchexec query cannot use the parameter group placeholder :page.size,
because a batch already takes one record per row; write a plain named
placeholder, such as :size`.

The group form accepts one group and one field and nothing else, so a deeper
chain `:a.b.c`, a spaced `: a . b`, and a quoted group or field `:"a".b` stay
rejected as unsupported named placeholders. The diagnostic names the
placeholder the parser read, which is `:a.b` for the spaced form, as in
`Named placeholder ':a.b.c' is not supported; write an unquoted name of letters,
digits, and underscores directly after ':', such as :userId`.

Over the [Quickstart](quickstart.md) `Author` entry, a search and a page of the
same feed share one `page` group:

```sql
-- name: SearchAuthors :many
SELECT *
FROM authors
WHERE (:criteria.name::text IS NULL OR name ILIKE '%' || :criteria.name || '%')
ORDER BY id
LIMIT :page.size OFFSET :page.offset;

-- name: ListAuthorPage :many
SELECT *
FROM authors
ORDER BY id
LIMIT :page.size OFFSET :page.offset;
```

`SearchAuthors` uses `page` first, so it defines the record, which
`AuthorRepository` declares in full as:

```java
/**
 * The values of the <code>page</code> parameter group.
 *
 * @param size the value of <code>:page.size</code>
 * @param offset the value of <code>:page.offset</code>
 */
public record Page(
    Integer size,
    Integer offset
) {

    public Page {
        Objects.requireNonNull(size, "Field 'size' of AuthorRepository.Page must not be null");
        Objects.requireNonNull(offset, "Field 'offset' of AuthorRepository.Page must not be null");
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private @Nullable Integer size;
        private @Nullable Integer offset;

        private Builder() {
        }

        public Builder size(Integer size) {
            this.size = size;

            return this;
        }

        public Builder offset(Integer offset) {
            this.offset = offset;

            return this;
        }

        public Page build() {
            return new Page(
                    Objects.requireNonNull(size, "Field 'size' of AuthorRepository.Page must not be null"),
                    Objects.requireNonNull(offset, "Field 'offset' of AuthorRepository.Page must not be null")
            );
        }
    }
}
```

`SearchAuthors` also uses a `criteria` group of its own, whose one component is
the `@Nullable String name` its null test marks. The two methods, written
without their Javadoc and bodies, are:

```java
public List<AuthorsRow> searchAuthors(Criteria criteria, Page page);

public List<AuthorsRow> listAuthorPage(Page page);
```

### One record for a query's parameters

A query whose header carries the `params` option takes its parameters as one
record of its own, without rewriting a single placeholder: `$N` and plain
`:name` placeholders alike stay as they are written.

```sql
-- name: CreateAuthor :one params
INSERT INTO authors (name, bio)
VALUES ($1, $2)
RETURNING *;
```

- The method takes one parameter, named `params` and typed by a record the
  repository nests, named `<QueryName>Params`, so `CreateAuthor` generates
  `AuthorsRow createAuthor(CreateAuthorParams params)`.
- The record's components are the query's parameters in logical order, named,
  typed, and null-marked exactly as the positional method's parameters are, so a
  `$N` placeholder keeps the name of the column it is compared with, assigned
  to, or inserted into; see [Parameters](#parameters) and
  [Parameter nullness](#parameter-nullness).
- Binding is unchanged: every occurrence binds at its own `?` in textual order,
  read from the component of its parameter, so a repeated placeholder is one
  component read at each of its positions.
- The record is built through its canonical constructor or through the builder
  it nests, and `build()` and the compact constructor reject a `null` for each
  non-null component with the message the positional method gave,
  `Parameter 'name' of query 'CreateAuthor' in AuthorRepository must not be
  null`. The method rejects a `null` record itself, with
  `Parameter 'params' of query 'CreateAuthor' in AuthorRepository must not be
  null`, before any execution.
- The record takes part in the repository's name collisions as a batch
  parameter record does, and a parameter named `build` or `builder` is suffixed
  as a colliding name is, becoming `build1` or `builder1`.
- The option is rejected on a `:batchexec` query, which already takes one
  record per row, on a query that binds no parameter, and on a query that uses
  a parameter group; [Query Sources](#query-sources) states the three
  diagnostics and their location.

A parameter group and the option solve two different problems, and a query uses
one of them:

- a **group** is for a value several queries share, such as a page or a filter:
  the group names the record, every query of the entry that uses the group takes
  that one record, and the query's other placeholders stay method parameters of
  their own;
- the **option** is for one query's own wide input, such as a 20-column insert:
  the record belongs to that query alone, holds every one of its parameters, and
  is named after it.

`CreateAuthor` generates its record in full as:

```java
/**
 * The parameters of <code>createAuthor</code>.
 *
 * @param name the value of <code>$1</code>
 * @param bio the value of <code>$2</code>
 */
public record CreateAuthorParams(
    String name,
    @Nullable String bio
) {

    public CreateAuthorParams {
        Objects.requireNonNull(
                name,
                "Parameter 'name' of query 'CreateAuthor' in AuthorRepository must not be null"
        );
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private @Nullable String name;
        private @Nullable String bio;

        private Builder() {
        }

        public Builder name(String name) {
            this.name = name;

            return this;
        }

        public Builder bio(@Nullable String bio) {
            this.bio = bio;

            return this;
        }

        public CreateAuthorParams build() {
            return new CreateAuthorParams(
                    Objects.requireNonNull(
                            name,
                            "Parameter 'name' of query 'CreateAuthor' in AuthorRepository must not be null"
                    ),
                    bio
            );
        }
    }
}
```

so the call reads

```java
AuthorsRow author = authors.createAuthor(
        AuthorRepository.CreateAuthorParams.builder()
                .name("Ada")
                .bio("Reader")
                .build()
);
```

## Criteria Queries

A **criteria query** filters its rows by criteria the caller may leave out: one
query serves every combination of them, because a `null` argument switches its
own criterion off. The query stays one static SQL text, so the statement the
database receives is the statement the query file writes, differing from it only
at its placeholders and at the columns of each wildcard it expands, which
`SearchTasks` below writes as `SELECT *`; sqlcj assembles no SQL at run time.

Each criterion is one predicate guarded by a null test of its own parameter,
which a `null` argument makes true:

- an equality criterion is
  `(:assigneeId IS NULL OR assignee_id = :assigneeId)`,
- a list criterion is `(:statuses IS NULL OR status = ANY (:statuses))`, whose
  guard tests the list itself, so a `null` list switches the criterion off
  rather than matching no row, as a bare `= ANY` list does,
- a range criterion is `(:maxPriority IS NULL OR priority <= :maxPriority)`; a
  range with both ends is one guarded bound per end, so the caller may supply
  either end, both, or neither,
- a search criterion is
  `(:search::text IS NULL OR title ILIKE '%' || :search || '%')`, whose cast is
  the one cast such a query needs, because no clause types a placeholder inside
  a computed pattern.

The criteria are combined with `AND`, and a required filter, such as the owning
project, is written unguarded beside them. A sort key, a page, and a matching
count complete the shape:

- The sort key is an `ORDER BY` placeholder cast once and read by a `CASE` per
  accepted value, with a trailing column that gives a stable order, so a key no
  `CASE` accepts leaves the rows in that order. Nothing tests the key for null,
  so it is a non-null parameter; see [Ordering](#ordering) and
  [Parameter nullness](#parameter-nullness).
- The page is a `LIMIT` and an `OFFSET` placeholder; see
  [Pagination](#pagination).
- The count repeats the same `WHERE` text in a query of its own, unsorted and
  unpaged, so both queries take the criteria in one order and the caller passes
  the same arguments to both.

The criteria and the page may each be written as one parameter group instead,
so that both queries take one record per group and the caller builds the
criteria once and passes the same record to both; see
[Parameter groups](#parameter-groups) and the cookbook's
[Criteria Search](cookbook.md#criteria-search).

The reference service writes that shape over its tasks:

```sql
-- name: SearchTasks :many
SELECT *
FROM tasks
WHERE project_id = :projectId
  AND (:search::text IS NULL OR title ILIKE '%' || :search || '%')
  AND (:statuses IS NULL OR status = ANY (:statuses))
  AND (:assigneeId IS NULL OR assignee_id = :assigneeId)
  AND (:maxPriority IS NULL OR priority <= :maxPriority)
ORDER BY CASE WHEN :sort::text = 'title' THEN title END,
         CASE WHEN :sort = 'priority' THEN priority END,
         id
LIMIT :pageSize OFFSET :pageOffset;

-- name: CountSearchedTasks :one
SELECT COUNT(*) AS total
FROM tasks
WHERE project_id = :projectId
  AND (:search::text IS NULL OR title ILIKE '%' || :search || '%')
  AND (:statuses IS NULL OR status = ANY (:statuses))
  AND (:assigneeId IS NULL OR assignee_id = :assigneeId)
  AND (:maxPriority IS NULL OR priority <= :maxPriority);
```

`tasks` declares `project_id bigint NOT NULL`, `title text NOT NULL`,
`status task_status NOT NULL`, `priority smallint NOT NULL`, and a nullable
`assignee_id bigint`, so the list, the equality, and the range criterion are
typed by the columns they compare and the sort key by its own cast. One typed
occurrence types the others, as [Parameters](#parameters) states, which is why
no criterion repeats its cast and `:sort` is cast at its first `CASE` alone.
The two queries therefore generate
`searchTasks(Long projectId, String search, List<TaskStatus> statuses, Long
assigneeId, Short maxPriority, String sort, Integer pageSize, Integer
pageOffset)`, which returns `List<TasksRow>`, and
`countSearchedTasks(Long projectId, String search, List<TaskStatus> statuses,
Long assigneeId, Short maxPriority)`, whose result is the non-null `total`
column alone, so it returns `Long`.

Each guarded criterion is `@Nullable`, because its own null test gives a `null`
argument the meaning of leaving the criterion out, so `search`, `statuses`,
`assigneeId`, and `maxPriority` take a `null` while the required `projectId`,
the `sort` key, and the page's `pageSize` and `pageOffset` do not; see
[Parameter nullness](#parameter-nullness).

At the occurrence that neither a clause nor a cast types, sqlcj writes the
parameter's own PostgreSQL type, so the search executes as `?::text`, the status
list as `?::task_status[]`, the assignee as `?::int8`, and the priority bound as
`?::int2`, while every occurrence a clause or a cast already types, the page's
`LIMIT ? OFFSET ?` included, stays a bare `?`.

### Query planning

A criteria query is one statement whatever criteria it carries, so the database
may plan it once and reuse that plan for another combination. What follows
describes PostgreSQL 16 and pgjdbc 42.7.14 behavior rather than anything sqlcj
guarantees: sqlcj sets no driver or session option.

- pgjdbc prepares a statement on the server at its fifth execution on one
  physical connection. That count is the `prepareThreshold` connection
  property, whose default is `5`, and it counts executions of the same SQL
  across `PreparedStatement` objects. A pooled connection therefore reaches the
  threshold, while a connection opened for one operation does not.
- PostgreSQL plans the first five executions of a server-prepared statement with
  their values, as custom plans, and then uses a generic plan when it estimates
  that plan no costlier.
- A generic plan is planned without the values, so the generic plan of
  `(?::int8 IS NULL OR assignee_id = ?)` cannot drop a switched-off criterion
  and may therefore miss an index the custom plan of the same execution uses.
  `EXPLAIN (GENERIC_PLAN)` shows the generic plan of a statement.
- Which plan PostgreSQL chooses depends on the data: over 500,000 rows it kept
  custom plans for every execution, because the generic plan costs more, while
  over 50 rows it switched to the generic plan after five custom plans, and that
  plan still scanned sequentially once the table had grown to 500,000 rows.
- Two settings keep every execution planned anew, with its own values:
  - `plan_cache_mode = force_custom_plan`, set for the application's
    connections with pgjdbc's
    `options=-c plan_cache_mode=force_custom_plan` connection property or with
    `SET`, or set for a role or a database;
  - `prepareThreshold=0`, which keeps every execution unnamed, so the server
    never caches a plan for it.

## Generated Java

Each configuration entry generates one final repository class in
`<java.package>.repositories`, written to that subpackage's directory under
`java.out` and named `<sql[].name>Repository`. Every named query of that entry
becomes one method of that repository; sqlcj never generates a class per query.
Beside the `repositories` subpackage stand two more: `<java.package>.rows` holds
one `<TableName>Row` record file for each table whose complete row an entry
returns or embeds, and `<java.package>.enums` holds one Java enum file for each
enum type a query of an entry reads or binds, an embedded row's own columns
included. Nothing is generated into `java.package` itself, and the three
subpackage names are fixed.

- Every generated file begins with the fixed notice
  `// Code generated by sqlcj. DO NOT EDIT.`, followed by one blank line and the
  `package` declaration. The notice holds no version, timestamp, or filesystem
  path.
- Every repository class carries the marker annotation `@GeneratedRepository`
  on the line directly above `public final class`. It marks the class as one
  sqlcj generated, which a hand-written class must not carry, and has no effect
  in plain Java, while the Spring Boot starter registers the marked classes of
  the application's packages as beans, as [Spring](spring.md) documents. A row
  record and a generated enum are no repositories and carry no marker.
- The repository has one `QueryExecutor` field and one constructor taking that
  executor.
- Methods appear in query-source order. A method name is the lower camel form
  of the query name, as in `get_author` and `GetAuthor` to `getAuthor`.
- A `:one`, `:optional`, or `:many` query that returns one complete table row — a
  `SELECT *` over one table source, a `SELECT <source>.*` whose source is a
  table no join null-extends, or a write whose `RETURNING` clause is exactly
  a wildcard of its target — returns the `<TableName>Row` record. That record is a
  top-level `public record` in `<java.package>.rows`, generated once per table
  into its own file and imported and shared by every repository of the same
  `java.package` that returns or embeds that row.
  Each repository keeps its own private `RowMapper` field for a row one of its
  queries returns whole, generated after the constructor in the order its
  queries first use it.
- A `:one`, `:optional`, or `:many` query whose result is exactly one column
  that holds no embedded row and cannot be NULL returns that column's own Java
  type, as `T`, `Optional<T>`, and `List<T>`, and generates no
  `<QueryName>Result` record. Its private `RowMapper<T>` field reads that one
  column by its position, as in

  ```java
  private static final RowMapper<Long> countAuthorsRowMapper =
          resultSet -> NotNullColumn.getObject(resultSet, 1, Long.class);
  ```

  so `SELECT COUNT(*) AS total FROM authors` returns `Long` and a `:many` read
  of one `NOT NULL` column returns `List<String>`. A primary-key or identity
  column is non-null however it is declared, so a `:one`
  `INSERT ... RETURNING id` returns that key's value and a `:many` `SELECT id`
  returns a `List` of it. A non-null column of an enum
  type returns the generated Java enum, and a non-null array column returns its
  `List<T>`, each read exactly as the same column of a record is.
  A cast of an operand sqlcj knows reads no `NULL` is non-null too, so a `:one`
  `SELECT count(*) FILTER (WHERE ...)::bigint AS n` returns `Long`.
  Every other result keeps its shape: a single column that can be NULL — a
  nullable column, a column of a null-extended source, an aliased `MIN`,
  `MAX`, `SUM`, or `AVG`, or a cast whose operand sqlcj does not know reads no
  `NULL`, a cast of a scalar subquery included — keeps the `<QueryName>Result`
  record, as does a sole component holding an embedded row and a result of two
  or more columns, while a query that returns one complete table row keeps its
  `<TableName>Row` record.
- Every other `:one`, `:optional`, or `:many` query generates a nested `public record` named
  `<QueryName>Result` in upper camel case, whose components follow the
  selected-column order and are named after each column's projection alias or
  column name, plus a private `RowMapper` field that reads each column by its
  one-based position. That includes an explicit column list, even one naming
  every column, a wildcard combined with another projection item, a bare
  wildcard over joined sources, and a `RETURNING` column list.
- A component that holds one table's complete row is typed by that table's
  `<TableName>Row` record, by its simple name, and is built inside the result's
  own mapper from the consecutive positions its wildcard selected, as in
  `new ListUserProfilesResult(new UsersRow(NotNullColumn.getObject(resultSet, 1, Long.class),
  ...), new ProfilesRow(NotNullColumn.getObject(resultSet, 3, Long.class), ...))`,
  so a row the repository only embeds generates no mapper field of its own.
- A nullable row component, which a null-extended source contributes, is guarded
  by `SqlRow.isNull` over the one-based first and last positions of that row's
  own columns:

  ```java
  private static final RowMapper<ListUserProfilesResult> listUserProfilesRowMapper =
          resultSet -> new ListUserProfilesResult(
                  new UsersRow(
                          NotNullColumn.getObject(resultSet, 1, Long.class),
                          resultSet.getObject(2, String.class)
                  ),
                  SqlRow.isNull(resultSet, 3, 5)
                      ? null
                      : new ProfilesRow(
                              NotNullColumn.getObject(resultSet, 3, Long.class),
                              NotNullColumn.getObject(resultSet, 4, Long.class),
                              resultSet.getObject(5, String.class)
                      )
          );
  ```

  `SqlRow.isNull` reads that range alone, stops at the first column that reads a
  value, and so leaves every other position of the result untouched.
- A `:exec` query generates no result record and returns `int`.
- A `:batchexec` query generates no result record and no `RowMapper` either.
  Where a result record would stand, it generates a nested `public record` named
  `<QueryName>Params` in upper camel case, whose components are the query's
  parameters in logical order, named and typed as the `:exec` method's
  parameters are, and it returns `int[]` from
  `<method>(List<<QueryName>Params> batch)`. The method passes one argument list
  per element to `executor.executeBatch`, built as
  `batch.stream().map(params -> <argument list>).toList()`, where each
  element's argument list is built with `Collections.emptyList`,
  `Collections.singletonList`, or `Arrays.asList` by the number of binding
  positions, as a single execution's list is, and each argument is wrapped
  exactly as the same argument of a single execution is. A query that binds no
  parameter reads no component, so its argument lists are built with an added
  `.map(Objects::requireNonNull)` that rejects a `null` element.
  A component whose name a record cannot declare, because `Object` declares it
  or because its own builder takes it, is disambiguated as a repeated name is,
  so a `hash_code` parameter becomes `hashCode1` and a `build` parameter
  becomes `build1`.
- A query whose header carries the `params` option generates the same nested
  `<QueryName>Params` record, where a batch record would stand, and one method
  that takes it: `<method>(<QueryName>Params params)`, whose return type is the
  one its annotation gives. The method rejects a `null` record, reads each of
  its components at every binding position of that parameter, and wraps each
  argument exactly as a single execution of the same value does; see
  [One record for a query's parameters](#one-record-for-a-querys-parameters).
- Every `<QueryName>Params` record with at least one component nests the
  builder a parameter group's record nests — a static `builder()`, one setter
  per component carrying the component's own type, and a `build()` that
  constructs the record — and checks each non-null component in its compact
  constructor and in `build()` alike, both naming the parameter, the query, and
  the repository. The one record without components, which only a `:batchexec`
  query that binds no parameter generates, stays on one line and nests no
  builder. The nested `Builder` is one declared name however many records of the
  repository nest it.
- Every generated method passes the repository class name and the query name to
  the executor, as the first two arguments of its call, so a runtime failure
  names the query the application called. A `JSON`, `JSONB`, `CITEXT`, `INET`,
  `CIDR`, `MACADDR`, or `MACADDR8` argument is passed as
  `new UntypedText(<parameter>)`, so that the runtime binds its text without a
  declared SQL type; see
  [Supported Column Types](postgresql.md#supported-column-types).
- The bound arguments of one execution are passed as a list of no element,
  built with `Collections.emptyList`, of one, built with
  `Collections.singletonList`, or of two or more, built with `Arrays.asList`.
  Each of the three accepts a null argument, unlike `List.of`, so a nullable
  parameter can be bound. A list of two or more arguments states its element
  type, which is `Object` when no argument can be null and `@Nullable Object`
  when one can, so the list's type follows from the arguments' nullness rather
  than from the Java types they happen to have.
- A column or parameter of a one-dimensional array type is a `List<T>` of the
  element's Java type. Its argument is passed as
  `new SqlArray("<element type>", <parameter>)`, or as
  `SqlArray.of("<enum type>", <parameter>, <EnumType>::value)` for an array of
  an enum. A nullable column is read as
  `SqlArray.getList(resultSet, position, <Type>.class)` and a non-null one as
  `NotNullColumn.getList(resultSet, position, <Type>.class)`, so an empty list
  is preserved in both directions, a `null` list only for a nullable column,
  because the non-null read fails instead, and a `null` element stays `null` in
  both forms; see
  [Array Types](postgresql.md#array-types).
- A column or parameter of an enum type the schema declares uses the Java enum
  `<java.package>.enums` holds for that type, imported by the repository and
  used by its simple name. Its argument is passed as
  `new UntypedText(<parameter> == null ? null : <parameter>.value())`, a
  nullable column is read as
  `<EnumType>.fromValue(resultSet.getString(position))`, and a non-null one as
  `NotNullColumn.getString(resultSet, position, <EnumType>::fromValue)`, so a
  `null` stays `null` in both directions for a nullable column, while the
  non-null read fails on a SQL `NULL`; see
  [Enum Types](postgresql.md#enum-types).
- Every generated type states its nullness with
  [JSpecify](https://jspecify.dev) annotations, which the runtime brings as its
  one dependency. A file that names one imports it and writes its simple name:
  - `@NullMarked` is the line directly above `public final class` of every
    repository, below the repository's own marker, and directly above
    `public record` of every row record and `public enum` of every generated
    enum. Every type those declare is therefore non-null unless it is
    annotated. A nested `<QueryName>Result` or `<QueryName>Params` record, and
    a parameter group's record with the `Builder` it nests, are marked by their
    repository and carry no mark of their own.
  - A result component carries `@Nullable` exactly when its column can be NULL:
    a column the schema models nullable, a column of a null-extended source, an
    aliased `MIN`, `MAX`, `SUM`, or `AVG`, an aliased cast whose operand sqlcj
    does not know reads no `NULL`, and a component holding an embedded row a
    join null-extends. Every other component is unannotated, and therefore
    non-null.
  - A generated method parameter and a component of a `<QueryName>Params` or a
    parameter group's record, with the setter its builder declares for that
    component, carries `@Nullable` exactly when the query gives a `null` bound
    at it a meaning, which [Parameter nullness](#parameter-nullness) states.
    Every other parameter and component is unannotated, and therefore non-null,
    and the generated method, the record's compact constructor, and the
    record's `build()` reject a `null` for each of them with
    `Objects.requireNonNull`, before any execution, naming the parameter, the
    query, and the repository, or the field and the group record; see
    [Parameter groups](#parameter-groups) and
    [One record for a query's parameters](#one-record-for-a-querys-parameters).
  - An array element is always nullable, wherever the list type is written, as
    in `List<@Nullable String>`, because a SQL array may hold a `NULL` element.
    A nullable `BYTEA` is written `byte @Nullable []`, which states that the
    array itself may be null rather than its bytes.
  - A generated enum's `fromValue` accepts and returns `@Nullable`, and its
    constructor, `value()`, and constants stay non-null. An enum or `INTERVAL`
    argument of a non-null parameter is therefore bound as
    `new UntypedText(<parameter>.value())` or
    `new UntypedText(<parameter>.format())`, without the null test a nullable
    one needs.
  - Unannotated, and therefore non-null, are the repository's
    `QueryExecutor` field and constructor parameter, a batch method's
    `List<<QueryName>Params> batch` and its elements, the `Optional` and
    `List` a query returns and their elements, the value a single non-null
    column returns, and an `int` or `int[]` return type.

  So a Kotlin caller sees `AuthorsRow.bio` as `String?` and `AuthorsRow.name`
  as `String`, and an IDE or a null checker reads the same from the class
  files. The generated method bodies read every component and every
  single-column value the model states non-null through `NotNullColumn`:
  `getObject` for a mapped Java type, `getString` for a `JSON`, `JSONB`,
  `CITEXT`, `INET`, `CIDR`, `MACADDR`, or `MACADDR8` column, `getString` with a
  converter for an enum label and for an `INTERVAL`, and both `getList` forms
  for an array column.
  Each of them fails where the database returns SQL `NULL` all the same, rather
  than returning `null`, so a generated body never contradicts the nullness it
  declares. sqlcj's own tests compile every generated tree with
  `javac -Xlint:all -Werror` and NullAway `0.14.3` in JSpecify mode and find
  nothing, so a build that runs a null checker over its own sources need not
  exclude the generated ones.
- A method declaration that has parameters, a null check, a bound-argument list
  built with `Collections.singletonList` or `Arrays.asList`, the construction a
  record's `build()` returns, and a value row
  mapper are written wrapped when one line would pass 120 columns,
  the repository's own formatter limit and an IDE's default right margin,
  counted with the member indentation and the trailing punctuation: the
  declaration puts each parameter, with its annotation, on a line of its own
  and closes with `) {` at the method's column, as a row, result, and
  `<QueryName>Params` record already does; the argument list puts each
  argument on a line of its own, one call continuation past the line that
  opens the list, with its closing parenthesis at that line's column, a batch
  row keeping `batch.stream().map(params -> ...` and `)).toList()` on those
  two lines; a null check writes its parameter and its message that way, in a
  wrapped `build()` construction included, where a checked argument that would
  pass the limit writes its two arguments one per line in the same layout; and a
  value row mapper continues `resultSet -> ...` on the next
  line. A declaration without parameters has nothing to wrap and stays on one
  line; a line inside a SQL text block stays as written, because it is the SQL
  the query source states; and a single parameter or argument that alone
  passes 120 stays on its line. The limit is fixed: sqlcj writes one output
  style and has no formatting setting.
- Every generated file imports each type it names outside `java.lang`, one
  single-type import each, and writes its simple name. That covers the JSpecify
  annotations of `org.jspecify.annotations`, the repository marker and every
  runtime type and helper of `org.sqlcj.runtime`, the JDK types of the mapped
  columns and parameters, an embedded row's own columns included, together with
  the `Objects`, `Arrays`, and `Collections` helpers the generated bodies call,
  and the row records and generated enums of `<java.package>.rows` and
  `<java.package>.enums`.
- `java.lang` is never imported, no import is written that the file does not
  name, and no import is static.
- The imports stand in two groups separated by one blank line: every import
  outside `java.` first, then the `java.` imports, each group sorted by
  qualified name, with an empty group omitted. That is the layout this
  repository's own formatter enforces and IntelliJ IDEA writes by default.
- The runtime artifact stays the only sqlcj dependency a consumer needs: a
  repository names `QueryExecutor`, `RowMapper`, its own marker, the runtime
  helpers its bodies call, and `SqlInterval` for an `INTERVAL` or `INTERVAL[]`
  column or parameter, and nothing else of sqlcj. `SqlInterval` is likewise the
  one sqlcj type a row record names, for such a component, and a generated enum
  names only its JSpecify annotations and `UnmappableValueException`.
- On a simple name two types share, `java.lang` included, the file settles it
  alone. The types the file declares keep the simple name first, its nested
  `<QueryName>Result` and `<QueryName>Params` records and its parameter group
  records with their `Builder` included, and a generated
  row record or enum keeps it next; every other type of that name is written
  fully qualified in that file alone, with a type annotation before the
  simple-name segment, as in `java.math.@Nullable BigDecimal`.
- A `java.lang` type is written qualified in a generated enum's own file as
  well, when the run generates an enum of its simple name.
- So an enum type named `big_decimal` generates the enum `BigDecimal`, and a
  file that names that enum beside a `NUMERIC` column writes
  `java.math.BigDecimal` for the column.
- No generated name changes for such a collision, and no collision with a JDK,
  runtime, or JSpecify type is rejected. Two generated types whose names are
  equal ignoring case are still rejected, as
  [Generated Java Names](configuration.md#generated-java-names) states.

The `Author` entry of the [Quickstart](quickstart.md), which declares
`CreateAuthor`, `GetAuthor`, `FindAuthor`, `ListAuthors`, `UpdateAuthorBio`, and
`DeleteAuthor`, generates the row record of the `authors` table:

```java
// Code generated by sqlcj. DO NOT EDIT.

package com.example.app.db.rows;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.time.LocalDateTime;

/**
 * Generated by sqlcj.
 *
 * <p>Table: authors
 *
 * @param id the <code>id</code> column
 * @param name the <code>name</code> column
 * @param bio the <code>bio</code> column
 * @param createdAt the <code>created_at</code> column
 */
@NullMarked
public record AuthorsRow(
    Long id,
    String name,
    @Nullable String bio,
    @Nullable LocalDateTime createdAt
) {
}
```

and one `AuthorRepository` that uses it:

```java
// Code generated by sqlcj. DO NOT EDIT.

package com.example.app.db.repositories;

import com.example.app.db.rows.AuthorsRow;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.GeneratedRepository;
import org.sqlcj.runtime.NotNullColumn;
import org.sqlcj.runtime.QueryCardinalityException;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.RowMapper;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Generated by sqlcj.
 *
 * <p>Repository: Author
 */
@GeneratedRepository
@NullMarked
public final class AuthorRepository {

    private final QueryExecutor executor;

    public AuthorRepository(QueryExecutor executor) {
        this.executor = executor;
    }

    private static final RowMapper<AuthorsRow> authorsRowMapper =
            resultSet -> new AuthorsRow(
                    NotNullColumn.getObject(resultSet, 1, Long.class),
                    NotNullColumn.getObject(resultSet, 2, String.class),
                    resultSet.getObject(3, String.class),
                    resultSet.getObject(4, LocalDateTime.class)
            );

    /**
     * <pre>
     * INSERT INTO authors (name, bio)
     * VALUES ($1, $2)
     * RETURNING *;
     * </pre>
     *
     * <p>Defined at <code>sql/queries.sql:1</code>.
     *
     * @param name the value of <code>$1</code>
     * @param bio the value of <code>$2</code>
     * @return the one row the query returns
     * @throws QueryCardinalityException if the query returns no row or more than one;
     *         the Spring Boot starter raises Spring's <code>EmptyResultDataAccessException</code>
     *         for no row and <code>IncorrectResultSizeDataAccessException</code> for several in its place
     */
    public AuthorsRow createAuthor(String name, @Nullable String bio) {
        Objects.requireNonNull(name, "Parameter 'name' of query 'CreateAuthor' in AuthorRepository must not be null");

        return executor.queryOne(
                "AuthorRepository",
                "CreateAuthor",
                """
                /* sqlcj AuthorRepository.createAuthor */
                INSERT INTO authors (name, bio)
                VALUES (?, ?)
                RETURNING "authors"."id", "authors"."name", "authors"."bio", "authors"."created_at";""",
                Arrays.<@Nullable Object>asList(name, bio),
                authorsRowMapper
        );
    }

    // getAuthor follows here, in query-source order.

    /**
     * <pre>
     * SELECT *
     * FROM authors
     * WHERE id = $1;
     * </pre>
     *
     * <p>Defined at <code>sql/queries.sql:11</code>.
     *
     * @param id the value of <code>$1</code>
     * @return the row the query returns, or empty when it returns none
     * @throws QueryCardinalityException if the query returns more than one row;
     *         the Spring Boot starter raises Spring's <code>IncorrectResultSizeDataAccessException</code> in its place
     */
    public Optional<AuthorsRow> findAuthor(Long id) {
        Objects.requireNonNull(id, "Parameter 'id' of query 'FindAuthor' in AuthorRepository must not be null");

        return executor.queryOptional(
                "AuthorRepository",
                "FindAuthor",
                """
                /* sqlcj AuthorRepository.findAuthor */
                SELECT "authors"."id", "authors"."name", "authors"."bio", "authors"."created_at"
                FROM authors
                WHERE id = ?;""",
                Collections.singletonList(id),
                authorsRowMapper
        );
    }

    // listAuthors, updateAuthorBio, and deleteAuthor follow here.
}
```

Each text block above is the statement the database executes, so the `*` of
`CreateAuthor` and of `FindAuthor` stands there as the `authors` columns the
analysis resolved, which
[Wildcards in the executed statement](#wildcards-in-the-executed-statement)
states, while each method's documentation shows the query as
`sql/queries.sql` writes it. Every such statement begins with one comment line
naming the repository class and the method that sends it, as in
`/* sqlcj AuthorRepository.createAuthor */`, so a statement PostgreSQL logs or
reports leads back to the method; see
[Finding a Statement's Query](postgresql.md#finding-a-statements-query).

`CreateAuthor`, `GetAuthor`, `FindAuthor`, and `ListAuthors` each return one
complete `authors` row, so all four use the one `AuthorsRow` record and the one
`authorsRowMapper` field. `getAuthor` returns `AuthorsRow`, `findAuthor` returns
`Optional<AuthorsRow>`, and `listAuthors` returns `List<AuthorsRow>`. A second
entry of the same package that returns the full `authors` row returns that same
`AuthorsRow` class.

The application constructs the repository once per execution context:

```java
AuthorRepository authors = new AuthorRepository(new JdbcQueryExecutor(dataSource));

AuthorsRow author = authors.getAuthor(1L);

Optional<AuthorsRow> found = authors.findAuthor(2L);
```

A query name, projection alias, column name, and parameter name becomes a
conventional Java name by one deterministic camel-case rule set, and names that
would collide inside one generated repository are disambiguated in their SQL
order. Those rules, the rejection of two queries of one entry that generate the
same method, the rejection of two entries that define one row record
differently, and the rejection of two entries whose repository files would
collide, are documented in
[Generated Java Names](configuration.md#generated-java-names).

The generated repositories are executed through
`org.sqlcj.runtime.JdbcQueryExecutor` on a `DataSource` or on a caller-owned
`Connection`. Connection ownership, transaction control, and exception
translation are documented in
[Connection Ownership and Transactions](postgresql.md#connection-ownership-and-transactions).

## Unsupported Queries

The supported subset is exactly the shapes described above. sqlcj does not
validate the whole SQL language: a construct outside the subset is either
rejected with a diagnostic or, when it introduces no parameter and no result
column that sqlcj must type, carried into the executable SQL unanalyzed. Only
the documented shapes are contract, tested, and safe to rely on.

### Rejected

A rejected query is reported as one diagnostic line that begins with the
absolute path of the query source and the query's header line, as in
`/home/dev/project/sql/queries.sql:57: Invalid query 'ListAuthorNames': ...`.
Rejection does not stop the run: every query of every configured entry is
analyzed, and every rejected query is reported, in configuration order and then
header-line order, before the run exits with status `1` having written nothing.

- A statement that is not a `SELECT`, an `INSERT`, an `UPDATE`, or a `DELETE`,
  including `VALUES`, `TABLE`, `MERGE`, `TRUNCATE`, `EXPLAIN`, `EXECUTE`, a DDL
  statement such as `CREATE TABLE`, and a `SET` statement, each rejected as
  `Only SELECT, INSERT, UPDATE, and DELETE statements are supported.` before the
  annotation is checked. A parenthesized `SELECT` is the query it encloses, at
  any depth, so it is analyzed as that query.
- A set operation as the row source of an `INSERT`, classified inside its own
  parentheses, which pairs its own branches' columns rather than the insert's
  written column list, rejected as
  `A set operation as the row source of INSERT is not supported; select from it
  as a subquery, such as SELECT * FROM (SELECT ... UNION SELECT ...) AS
  combined.` The named rewrite is analyzed, and another statement form of a row
  source, such as a `VALUES` body of a `WITH` item, keeps the statement
  diagnostic. Every other location of a set operation is analyzed as
  [Set operations](#set-operations) states.
- A set operation whose branches select different numbers of columns, whose
  column types resolve to no single type, whose `ORDER BY` names no result
  column, or which is written with `MINUS`, each with the diagnostic
  [Set operations](#set-operations) states.
- A result expression that is not a direct column, a wildcard, a `COUNT`,
  `MIN`, `MAX`, `SUM`, or `AVG` of one argument, a `COUNT` of one argument
  written with `FILTER (WHERE ...)`, an `array_agg` of one collected column, an
  aliased call of the function catalogue, an aliased cast, an aliased `EXISTS`
  of a subquery, or an aliased JSON path that reads `text`, including a function
  outside the catalogue and a literal. A cast projection without an alias,
  an `EXISTS` projection without an alias, a JSON text path without an alias, a
  cast projection whose type sqlcj does not map, and a `MIN`, `MAX`, `SUM`,
  `AVG`, or `array_agg` of a column whose type
  sqlcj does not map each fail with their own diagnostic, while
  `COUNT(DISTINCT *)`, `COUNT(ALL *)`, `pg_catalog.count(*)`,
  `pg_catalog.max(id)`, `MAX(id, name)`, `MIN(labels[1])`, `MAX(active)`,
  `MIN(external_id)`, `SUM(bio)`, `SUM(labels)`, `initcap(name) AS n`,
  `lower(visits) AS n`, `name || 'x' AS n`, `NOT EXISTS (SELECT 1 FROM users) AS missing`,
  `EXISTS (SELECT 1 FROM users)::boolean AS present`,
  `array_agg(labels) AS l`, `array_agg(document) AS d`,
  `metadata -> 'k' AS k`, `(metadata ->> 'k') AS k`, a `FILTER` on anything
  but a `COUNT` of one argument, and the `OVER` forms are rejected as
  `Cannot infer the type of COUNT(*) OVER () in SELECT; state it with a cast
  and an alias, such as (COUNT(*) OVER ())::<type> AS n`. A branch of a set
  operation other than the leftmost names no result column, and a position a
  column list on a `WITH` name renames is named by that list, so a cast and an
  `EXISTS` in either place may omit the alias each requires elsewhere.
- A word sqlcj's own SQL parser reserves, such as `settings` or `prior`,
  written as a `WITH` name, as a derived table's alias without `AS`, or as a
  column alias without `AS`; and one of `year`, `month`, `day`, `hour`,
  `minute`, and `second` selected or returned with an alias without `AS`, such
  as `SELECT day d`. Each is rejected as
  `Cannot read settings as a name here; quote it as "settings", or qualify a
  column as <table>.settings`, which names the word as the query writes it and
  its quoted form in lower case. Every other unreserved word, such as
  `comment` or `uuid`, is read as a name in those positions too, as
  [Names](#names) states.
- An unaliased aggregate whose column name another result column of the same
  projection takes, rejected as
  `<aggregate> requires a result alias, such as <aggregate> AS total.`, as
  [Aggregates](#aggregates) states.
- An `EXISTS` projection without a result alias, rejected as
  `An EXISTS projection requires a result alias, such as EXISTS (SELECT 1 FROM
  ...) AS present.`
- A top-level `SELECT` that projects an unqualified, unquoted, uncast call of a
  built-in function PostgreSQL declares as returning `void`, under every
  annotation, rejected as
  `<call> returns void, which no result column holds; declare the query :one and
  select the call as text, such as <call>::text AS <alias>`, as
  [Annotations and Cardinality](#annotations-and-cardinality) states.
- A source that calls a function, in every position a source is resolved — a
  read's `FROM`, a `JOIN`, a `LATERAL` call, a `ROWS FROM (...)` list, an
  `UPDATE ... FROM`, a `DELETE ... USING`, and the `FROM` of an
  `INSERT ... SELECT` — rejected with the advice the named function has, as
  [Sources](#sources) states: `unnest` as
  `<f>(...) is a function source, which sqlcj does not model; insert many rows
  with a :batchexec INSERT ... VALUES query, or match a list with
  id = ANY(:ids).`, `generate_series` as
  `<f>(...) is a function source, which sqlcj does not model; write the series
  as a recursive WITH query, such as WITH RECURSIVE series (n) AS (SELECT
  1::integer UNION ALL SELECT (n + 1)::integer FROM series WHERE n < 10) SELECT
  n FROM series.`, and every other function, a qualified or quoted name
  included, as
  `<f>(...) is a function source, which sqlcj does not model; a source must be a
  table, a view, a WITH query, or a subquery.`
- A `FROM` or `JOIN` source otherwise outside the subset: a doubly
  parenthesized source, a subquery source without an alias, a column list on a
  subquery alias, a column list on a `WITH` name that names more columns than
  its body returns, and a derived source two of whose columns expose one name,
  each with the diagnostic [Sources](#sources) states.
- A bare `*` in a `SELECT` without `FROM`, which has no source to expand,
  wherever such a `SELECT` is analyzed, the predicate subqueries included,
  rejected as
  `SELECT * without FROM selects no columns; list each value with a cast and an
  alias, such as SELECT now()::timestamptz AS now.`
- A bare `*` over a `USING` or `NATURAL` join whose merged column another
  source of the same `FROM` clause also has, which the executed statement can
  only write unqualified, rejected as
  `A bare * cannot list the merged column '<c>' of a USING or NATURAL join,
  because another source of the same FROM clause also has a column '<c>'; list
  the columns the query needs instead.`, as
  [Wildcards in the executed statement](#wildcards-in-the-executed-statement)
  states. A source joined into the group on the same name merges its own
  column away instead, so it is accepted.
- A `WITH` clause outside the subset, on a read and on a write alike: a
  data-modifying body and a `SEARCH` or `CYCLE` clause, each with the
  diagnostic [Sources](#sources) states, and, in a recursive list, a read of
  the clause itself outside its recursive term, a read of a clause declared
  later, and a recursive term whose column type the first term does not state,
  each with the diagnostic [Recursive CTEs](#recursive-ctes) states. Each is
  rejected whether or not a source reads the clause, because every body is
  analyzed.
- A join kind outside an inner, left, right, full, and cross join, each with
  the diagnostic [Sources](#sources) states; a `CROSS JOIN` that carries an
  `ON` condition or a `USING` list; a `NATURAL` join that carries either; an
  inner, left, right, or full join that carries neither exactly one `ON`
  condition, a `USING` list, nor `NATURAL`; and a join column one side does not
  expose, the left side exposes twice, or whose two sides state types that
  resolve to none, each with the diagnostic [Sources](#sources) states.
- A column reference of a predicate subquery that no level in scope exposes, or
  that two sources of its own level expose, each with the diagnostic
  [Predicates](#predicates) states.
- A placeholder in a location sqlcj does not analyze, where neither a cast, a
  catalogue position, nor
  another occurrence of the same parameter states its type, including
  `ORDER BY $1`, a projection such as `SELECT $1 AS x`, a grouping list, a
  `HAVING` predicate other than a comparison with a typed aggregate, such as
  `HAVING array_agg(name) > :n`, `HAVING MIN(active) > :n`,
  `HAVING country > :n`, or `HAVING COUNT(*) > :n * 2`, a subquery outside the
  analyzed predicate forms, such as the query of an `= ANY`, a
  named placeholder under a function such as `lower(name) = :name` or
  `initcap(:name)`, where the placeholder is no argument of a catalogue call or
  stands at a position that states no type, a computed
  `LIKE` pattern such as
  `'%' || $1 || '%'`, a placeholder as the
  tested value of a range such as `$1 BETWEEN id AND id`, a computed range
  bound such as `id BETWEEN $1 + 1 AND $2`, a computed pagination value such as
  `LIMIT $1 + 1` or `OFFSET $1 + 1`, a `LIMIT a, b` row count such as
  `LIMIT 5, $1`, a placeholder inside a write value such as
  `COALESCE($2, bio)`, arithmetic beside a column that is not numeric, such as
  `age + :d` on an `INTERVAL` column, `created_at + :d` on a `TIMESTAMP`
  column, and arithmetic beside a column whose type sqlcj does not map, because
  [Predicates](#predicates) types such a placeholder only from a numeric
  column, and a `FETCH FIRST $1 ROWS ONLY` clause, so dynamic `IN`
  expansion is unavailable. Each is rejected as `Cannot infer the type of $1 in
  $1 + 1; state it with a cast, such as $1::<type>`, which names the placeholder
  as the query spells it and, after `in`, the smallest expression the query
  writes around it, on one line, or the upper-case keyword of the clause the
  placeholder stands alone in, such as `ORDER BY` for `ORDER BY $1` and
  `SELECT` for `SELECT $1 AS x`. A cast states the type of such a placeholder in
  every one of those locations, and it does not accept a placeholder that is not
  the direct operand of its cast, such as `(:x)::int`. Another occurrence of the
  same parameter that a clause or a cast types states it as well, in every one
  of those locations except a projection, which states a result column of its
  own: `SELECT :x AS y FROM users WHERE name = :x::text` stays rejected at the
  projection. A direct argument of a catalogue call at a position that states a
  placeholder type is typed there instead, as [Parameters](#parameters) states,
  so `lower(:name)` binds a `String` while `initcap(:name)` and
  `COALESCE($2, bio)` still need a cast.
- A column reference written with an array subscript or slice wherever a direct
  column is required, because it reads one element or one range rather than the
  column: `SELECT labels[1] AS first` and `SELECT labels[1:2] AS pair` are
  rejected as computed projections, `RETURNING labels[1]` as a computed returned
  item, and an uncast placeholder beside one — `labels[1] = $1`,
  `$1 = labels[1]`, `labels[1] IN ($1, $2)`, `labels[1] LIKE $1`,
  `scores[1] BETWEEN $1 AND $2`, `labels[1] = ANY($1)`, a join
  `ON u.labels[1] = $1`, a write's `WHERE labels[1] = $1`, a
  `DO UPDATE ... WHERE stages.labels[1] = $1`, `SET labels[1] = $1`, and
  `INSERT INTO stages (id, labels[1]) VALUES ($1, $2)` — as an unanalyzed
  placeholder location, where neither a cast nor another occurrence of the same
  parameter states its type. A cast states the type in each of those
  locations — in a projection and in `RETURNING` with a result alias — as does
  another occurrence of the same parameter that a clause or a cast
  types, so `WHERE labels[1] = :l AND name = :l` executes
  `labels[1] = ?::varchar`, and the array column of a subscripted write target
  must still exist.
- A cast type sqlcj does not map, such as `$1::money` or a
  multi-dimensional `$1::int[][]`, which is rejected naming the placeholder and
  the declared type, or the result column and the declared type when the cast
  names a result column, as the projection `id::money AS i` and the returned
  `RETURNING id::money AS i` do.
- A `LIKE`-family pattern placeholder that is negated, uses another keyword such
  as `SIMILAR TO`, carries an `ESCAPE` clause or a `BINARY` modifier, tests a
  non-text column, or stands as the tested value. These restrict the uncast
  pattern placeholder; a cast pattern states its own type.
- A `= ANY` list placeholder whose compared column is an array column or a
  `BYTEA`, `JSON`, or `JSONB` column, because sqlcj binds no array of those
  element types. Every form outside the analyzed shape — another operator such
  as `id <> ANY($1)`, another quantifier such as `id = SOME($1)`, a reversed
  `ANY($1) = id`, a quoted or qualified `"ANY"($1)` or `pg_catalog.any($1)`,
  a modifier such as `ANY(DISTINCT $1)`, more than one argument, and an
  argument that is not one placeholder, such as `id = ANY(ARRAY[$1, $2])` —
  keeps the unanalyzed-placeholder rejection. A
  cast does not widen them: `id <> ANY($1::bigint[])` is accepted only as any
  other cast placeholder is, named after its own index.
- Anonymous `?` placeholders, `$N` and `:name` placeholders mixed in one query,
  a qualified form outside one group and one field, such as `:a.b.c`,
  `: a . b`, or `:"a".b`, a quoted name such as `:"x"`, an `&name`
  placeholder, each of them also as the operand of a cast, such as
  `:"x"::text`, `&x::text`, or `:a.b.c::text`, one name whose occurrences have
  conflicting types, and non-contiguous or non-positive placeholder indexes.
- An `INSERT` without an explicit column list; an `INSERT` whose rows come from
  neither parenthesized `VALUES` rows nor a `SELECT`, such as `VALUES ROW(1)`,
  `VALUES (1), 2`, or a column list with `DEFAULT VALUES`, rejected as
  `INSERT requires parenthesized VALUES rows or a SELECT.`; a `VALUES` row or
  an insert `SELECT` that does not write one value per written column, rejected
  as `INSERT column and value counts must match.`; an `UPDATE` assignment that
  sets a column list, such as `SET (name, active) = ('a', TRUE)`; and a written
  column that the table does not declare.
- A conflict clause outside the accepted upsert shape, on an `:exec` and on a
  returning insert alike: a `DO UPDATE` without a conflict target, which is
  rejected naming the two targets it accepts, and a target element that is an
  expression or carries a collation or an operator class. A `DO UPDATE`
  assignment that sets a column list, and an unknown target, assigned, or
  `EXCLUDED` column, are rejected as the write forms above are, and so is an
  unqualified conflict-predicate column that both the inserted table and
  `EXCLUDED` carry, or a predicate column qualified with a name its own
  predicate does not read, such as `EXCLUDED` in a conflict-target predicate.
- An aliased or modified `RETURNING` wildcard, a wildcard of a source other
  than the write target, a bare `*` on a joined write, a returned cast without
  a result alias or of a cast type sqlcj does not map, and a computed or
  unknown `RETURNING` item, and `RETURNING` on `:exec`; each is rejected as
  [`RETURNING`](#returning) states.
- `RETURNING` on `:batchexec`, rejected as
  `Write queries declared as :batchexec cannot use RETURNING, because a batch
  returns no rows; remove RETURNING or declare the query as :one, :optional, or
  :many`, because a batch returns no row at all.
- The write shapes that change rows of more than the one analyzed table, on an
  `:exec` and on a returning write alike: an `UPDATE` that names several
  tables before `SET`, written with a comma or with a join, rejected as
  `UPDATE of several tables is not supported; write the other sources in
  UPDATE ... FROM.`; and a joined `DELETE`, such as
  `DELETE a FROM a JOIN b`, rejected as
  `A joined DELETE is not supported; write the other sources in
  DELETE ... USING.`
- Any annotation other than `:one`, `:optional`, `:many`, `:exec`, and
  `:batchexec`.

An unexpected failure of schema parsing, query analysis, or generation is not a
diagnostic of the compiled input: it is reported as one line that names the
step's own input and ends `; please report this sqlcj defect`, such as
`/home/dev/project/sql/queries.sql:1: Internal error while analyzing query
'GetUser'; please report this sqlcj defect`. The line carries neither the
message nor the class of the failure, because neither describes the compiled
input. Such a failure of one query is that query's rejection, so the run
continues and reports the other rejected queries beside it.

### Not analyzed

These are outside the subset and are not part of the contract. sqlcj neither
models nor rejects them, so a statement that uses one may still compile while
the generated Java describes only the part sqlcj did analyze. Do not rely on
them:

- `DISTINCT` and `GROUP BY`, and every part of `HAVING` other than the
  aggregate a comparison there types a placeholder from, which
  [Aggregates](#aggregates) states: the grouping the clause reads and the
  condition it writes reach the database as written,
- predicate forms other than the listed comparisons, `AND`/`OR`/`NOT`, fixed
  `IN` lists, pattern placeholders, null tests, ranges, list predicates, and
  the analyzed subquery forms, such as `LIKE` with a literal pattern or a range
  whose bounds are both literal such as `id BETWEEN 1 AND 10`,
- subqueries outside a `FROM` or `JOIN` item and the analyzed predicate forms,
  such as `= ANY (SELECT ...)`, `IN ((SELECT ...))`, a bare boolean subquery,
  and one in a projection, `GROUP BY`, `HAVING`, `ORDER BY`, a written value,
  `RETURNING`, or a function argument, whose tables and columns PostgreSQL
  rather than sqlcj checks,
- the unique index an accepted `ON CONFLICT` target matches, the constraint an
  `ON CONSTRAINT` target names, the column references of an `EXCLUDED` value
  that is not exactly `EXCLUDED.column`, and a conflict-predicate column that
  no placeholder is compared with, as in a `WHERE` clause.

A clause that is not analyzed still binds the placeholders a cast types inside
it, in textual order, and nothing else of it is checked. A cast placeholder in a
`GROUP BY`, `HAVING`, `ORDER BY`, or unanalyzed subquery therefore generates one
typed method parameter while PostgreSQL rather than sqlcj checks the surrounding
expression, including its tables and columns, and a `HAVING` placeholder the
aggregate beside it types is the one exception, which
[Aggregates](#aggregates) states.

sqlcj itself provides no macros, dynamic `IN` expansion, or query-building API.
The `= ANY` list predicate is the only analyzed array operator. An array
parameter is one whole list bound at one placeholder, not a placeholder list.

Unsupported schema input and unsupported column types are listed in
[PostgreSQL Support](postgresql.md#unsupported-types-and-ddl).

## Verified by

Query sources and annotations:

- `DefaultQueryParserTest.parsesSingleQuery`,
  `DefaultQueryParserTest.parsesMultipleQueries`,
  `DefaultQueryParserTest.preservesQueryOrder`,
  `DefaultQueryParserTest.parsesHeaderLineOfEachQuery`,
  `DefaultQueryParserTest.parsesOptionalQueryType`,
  `DefaultQueryParserTest.parsesExecQueryType`,
  `DefaultQueryParserTest.rejectsInvalidHeader`,
  `DefaultQueryParserTest.rejectsInvalidQueryType`,
  `DefaultQueryParserTest.rejectsDuplicateQueryNames`, and
  `DefaultQueryParserTest.rejectsQueryWithoutSql` cover the file format;
  `DefaultQueryParserTest.rejectsEveryHeaderItCannotReadBesideAnAcceptedQuery`
  and `DefaultQueryParserTest.rejectsQueryWithoutSqlBesideALaterQuery` cover a
  rejected header ending at the next header, so the queries around it are still
  parsed, and `DefaultSourceLoaderTest.shouldCarryTheRejectedQueriesOfItsSource`
  covers the rejections a loaded entry carries;
  `DefaultQueryParserTest.suggestsClosestAnnotationAtItsHeaderLine`,
  `DefaultQueryParserTest.suggestsAnnotationForDifferentlyCasedAnnotation`,
  `DefaultQueryParserTest.suggestsAnnotationForAnnotationWithoutColon`, and
  `DefaultQueryParserTest.suggestsNoAnnotationForFarAnnotation` cover the
  unknown-annotation diagnostic, its header line, and its suggestion; and
  `SuggestionsTest` covers the suggestion rule itself, including the accepted
  distances, the length bound, a tie, and no candidate.
- `DefaultQueryParserTest.parsesParameterRecordOption`,
  `DefaultQueryParserTest.suggestsClosestOptionAtItsHeaderLine`,
  `DefaultQueryParserTest.suggestsNoOptionForFarOption`,
  `DefaultQueryParserTest.rejectsHeaderOfMoreThanThreeTokens`, and
  `DefaultQueryParserTest.rejectsParameterRecordOptionOnBatchQuery` cover the
  `params` option, the query that carries it and the query that does not, the
  unknown-option diagnostic with and without a suggestion, the four-token
  header, and the option rejected on a `:batchexec` query, each at its own
  header line.
- `DefaultQueryParserTest.parsesCommentBlockUnderHeader`,
  `DefaultQueryParserTest.endsCommentBlockAtABlankLine`,
  `DefaultQueryParserTest.keepsACommentBetweenSqlLinesInTheWrittenSql`,
  `DefaultQueryParserTest.keepsACommentAboveALaterHeaderInTheEarlierQuery`, and
  `DefaultQueryParserTest.keepsTheIndentationOfTheFirstSqlLine` cover the
  comment rule and the SQL as the source writes it;
  `QueryAnalyzerTest.shouldCarryTheCommentWrittenSqlAndLineOfTheQuery` covers
  the analyzed model that carries them;
  `JavaCodeGeneratorTest.shouldGenerateJavaDoc`,
  `JavaCodeGeneratorTest.shouldGenerateJavaDocWithoutACommentOrAQuerySource`,
  and `JavaCodeGeneratorTest.shouldEscapeJavaDoc` cover the documented method,
  with a comment and without, and the escaping of every character that would
  end the comment, open an HTML element, start a Javadoc tag, or be read as a
  Unicode escape; and
  `SqlcjCompilerIntegrationTest.shouldDocumentEachGeneratedMethodWithItsQuery`
  covers one project whose generated tree compiles, passes `javadoc` with no
  error, renders each SQL line as written beside its `<path>:<line>`, and
  generates the same bytes from a second copy in another directory.
- `QueryAnalyzerTest.shouldCarryThePlaceholderOfEachParameterAsTheQueryWritesIt`
  and
  `QueryAnalyzerTest.shouldDefaultThePlaceholderOfEachParameterToItsIndexOrGroupField`
  cover the placeholder the analyzed model carries for an indexed, a named, and
  a group parameter, and the default a model built without them takes;
  `JavaCodeGeneratorTest.shouldGenerateJavaDoc`,
  `JavaCodeGeneratorTest.shouldGenerateJavaDocWithoutACommentOrAQuerySource`,
  `JavaCodeGeneratorTest.shouldEscapeJavaDoc`,
  `JavaCodeGeneratorTest.shouldDocumentTheParametersAndResultOfAWriteABatchAndAParameterRecord`,
  `JavaCodeGeneratorTest.shouldDocumentTheComponentsOfAResultAndAGroupRecord`,
  `JavaCodeGeneratorTest.shouldDocumentTheEmptyBatchRecordWithItsDescriptionAlone`,
  `JavaCodeGeneratorTest.shouldEscapeEveryNameOneTagNames`, and
  `JavaCodeGeneratorTest.shouldQualifyTheRuntimeFailureAGeneratedEnumOfThatNameTakes`
  cover every `@param`, `@return`, and `@throws` form, each record's
  description and components, the escaping of a column name, a placeholder, and
  a group name, and the runtime failure named in full beside a generated enum
  of its simple name, with every generated source compiled; and
  `SqlcjCompilerIntegrationTest.shouldDocumentTheParametersAndResultOfEachGeneratedMethod`
  covers one project of every query form whose generated tree compiles and
  passes `javadoc -Xdoclint:all` with no error and no missing `@param` or
  `@return`, and whose rendered pages show the parameters, the result, the
  cardinality failure, and the record components as written.
- `QueryAnalyzerTest.shouldSuggestTheClosestModeledTable`,
  `QueryAnalyzerTest.shouldSuggestTheClosestColumnOfTheListedSources`,
  `QueryAnalyzerTest.shouldSuggestTheClosestColumnOfTheQualifiedSource`, and
  `QueryAnalyzerTest.shouldSuggestTheClosestColumnOfAnInsertTarget` cover the
  suggested table and column of a query.
- `QueryAnalyzerTest.shouldRejectSelectWithoutResultQueryType`,
  `QueryAnalyzerTest.shouldAnalyzeSelectDeclaredAsOptional`,
  `QueryAnalyzerTest.shouldRejectWriteWithoutExecQueryType`,
  `QueryAnalyzerTest.shouldRejectReturningWriteDeclaredAsExec`,
  `QueryAnalyzerTest.shouldRejectReturningWriteDeclaredAsBatchExec`, and
  `QueryAnalyzerTest.shouldAnalyzeReturningWriteForEveryResultQueryType` cover
  annotation and statement agreement, including the two diagnostics of a write
  without and with `RETURNING`.
- `QueryAnalyzerTest.shouldRejectAProjectedVoidCall` covers the projected
  `void` call rejected before the annotation check, under every annotation, for
  several of the seven functions including a zero-argument and an upper-case
  call, aliased and unaliased, with and without `FROM`, inside parentheses,
  beside a `WITH` list, and named at the first matching item of a projection of
  two; `QueryAnalyzerTest.shouldKeepTheDiagnosticOfEveryOtherVoidCallForm`
  covers the qualified call and the set operation that keep the annotation
  diagnostic and the `WITH` body that keeps the computed-projection one; and
  `QueryAnalyzerTest.shouldAnalyzeTheTextReadTheVoidCallRejectionNames` covers
  the named `::text` read analyzing as one `TEXT` column and one `BIGINT`
  parameter.
- `JdbcQueryExecutorTest.shouldReturnTheRowWhenQueryOneFindsExactlyOneRow`,
  `JdbcQueryExecutorTest.shouldFailWhenQueryOneFindsNoRow`,
  `JdbcQueryExecutorTest.shouldFailWhenQueryOneFindsMoreThanOneRow`,
  `JdbcQueryExecutorTest.shouldReturnTheRowWhenQueryOptionalFindsOneRow`,
  `JdbcQueryExecutorTest.shouldReturnEmptyOptionalWhenQueryOptionalFindsNoRow`,
  `JdbcQueryExecutorTest.shouldFailWhenQueryOptionalFindsMoreThanOneRow`,
  `JdbcQueryExecutorTest.shouldReturnEmptyListWhenQueryManyFindsNoRows`,
  `JdbcQueryExecutorTest.shouldReturnAllRowsForQueryMany`, and
  `JdbcQueryExecutorTest.shouldReturnAffectedRowCountForExecute` cover the
  cardinality results and their exact messages.
- `PostgresIntegrationTest.shouldEnforceResultCardinalitiesAgainstPostgres`
  executes `:one`, `:optional`, and `:many` over zero, one, and two matching
  rows of a non-unique column against PostgreSQL 16, through both executor
  construction paths.
- `JdbcQueryExecutorTest.shouldRaiseTheMappedExceptionOfEverySqlStateOnADataSourceOperation`,
  `JdbcQueryExecutorTest.shouldRaiseTheMappedExceptionOfEverySqlStateOnACallerOwnedConnection`,
  and
  `PostgresIntegrationTest.shouldRaiseTheMappedConstraintViolationsOfGeneratedWritesAgainstPostgres`
  cover the exception each refused statement raises, through a generated
  `:exec` and `:batchexec` method against PostgreSQL 16; the full list is in
  [Connection Ownership and Transactions](postgresql.md#connection-ownership-and-transactions).
- `JavaCodeGeneratorTest.shouldGenerateOptionalExecutionForOptionalQuery`,
  `JavaCodeGeneratorTest.shouldShareOneRowRecordBetweenOptionalAndOtherFullRowQueries`,
  `JavaCodeGeneratorTest.shouldNotImportOptionalWithoutAnOptionalQuery`,
  `JavaCodeGeneratorTest.shouldPassRepositoryAndQueryIdentityToEveryExecutorCall`,
  and
  `JavaCodeGeneratorNamingTest.shouldPassExactRepositoryAndQueryNameToTheExecutor`
  cover the generated calls, return types, imports, and identity literals.
- `JavaCodeGeneratorTest.shouldImportTheRowsAndEnumsOneRepositoryNames`,
  `JavaCodeGeneratorTest.shouldImportCollectionsAndNoListForSingleResultWithoutParameters`,
  `JavaCodeGeneratorTest.shouldImportNoGeneratedTypeForARepositoryNamingNone`,
  `JavaCodeGeneratorTest.shouldQualifyAJdkTypeAnEnumOfTheSameSimpleNameTakes`,
  `JavaCodeGeneratorTest.shouldQualifyAJSpecifyAnnotationAnEnumOfTheSameSimpleNameTakes`,
  `JavaCodeGeneratorTest.shouldQualifyJavaLangStringBesideAGeneratedEnumOfThatName`,
  `JavaCodeGeneratorTest.shouldQualifyTheRuntimeClassARowRecordOfThatNameTakes`,
  and
  `JavaCodeGeneratorTest.shouldQualifyTheRepositoryMarkerARepositoryOfThatNameTakes`
  cover the two sorted import groups, the imports a file writes only for the
  types it names, and each qualified form a shared simple name takes, with the
  generated sources compiled;
  `GeneratedSourceCheckTest.shouldReportNoFindingOnTheShadowedNameFixtureTree`
  compiles the eight-enum fixture tree whose enum names shadow JDK, runtime,
  and JSpecify types with `javac -Xlint:all -Werror` and NullAway, with no
  finding and no import it does not name, and
  `PostgresIntegrationTest.shouldRoundTripEnumTypesNamedLikeTheTypesGeneratedCodeWrites`
  binds and reads those eight enum types against PostgreSQL 16.

Names:

- `KeywordNamesIntegrationTest.shouldGenerateAndCompileEveryPositionOfEveryWord`
  compiles seven queries over every one of PostgreSQL 16's 370 unreserved
  keywords, plus `settings` and `uuid`, which write each word as an unqualified
  and a qualified column, a qualifier, a table, a table a wildcard expands, a
  table alias with and without `AS`, a column alias with `AS`, an `INSERT`
  column, an `ON CONFLICT ... DO UPDATE SET` assignment, an `UPDATE` target, a
  `RETURNING` item, a `GROUP BY`, and an `ORDER BY`, and compiles every
  generated source;
  `KeywordNamesIntegrationTest.shouldApplyTheSchemaAndRunEveryGeneratedMethod`
  runs every one of those methods against PostgreSQL 16, and
  `KeywordNamesIntegrationTest.shouldRunTheKeywordUsesAgainstPostgresql16`
  requires the keyword uses of the same words, such as
  `extract(day FROM at)`, `interval '1' day`, and
  `FETCH NEXT 10 ROWS ONLY`, to keep their meaning there.
- `SqlParserTest.shouldReportHowToWriteAWordItCannotReadAsAName` covers the
  diagnostic of a column alias without `AS`, a derived table's alias without
  `AS` in a `FROM`, a `JOIN`, and a `LATERAL` source, and a `WITH` name, and
  `SqlParserTest.shouldNameTheUnreadableWordAsWrittenAndItsQuotedFormInLowerCase`
  covers a word written in mixed case, whose quoted form is lower-cased.
- `QueryAnalyzerTest.shouldRejectADateUnitWordWrittenWhereANameWas` covers the
  diagnostic of a date-unit word selected and returned with an alias written
  without `AS`, in lower and in mixed case, and
  `QueryAnalyzerTest.shouldAnalyzeTheQuotedAndQualifiedFormsOfAnUnreadableName`
  analyzes both named fixes: the quoted word as a selected column, a returned
  column, a column alias, a derived table's alias, and a `WITH` name, and the
  qualified column reference.
- `SqlParserTest.shouldReportSyntaxFailureWithoutExceptionClassNames`,
  `SqlParserTest.shouldReportSyntaxFailureAtEndOfInput`,
  `SqlParserTest.shouldEscapeLineBreaksOfTheUnexpectedToken`, and
  `SqlParserTest.shouldReportLexicalFailureWithoutExceptionClassNames` cover the
  syntax failures that keep the parser's own token message.

Reads:

- `QueryAnalyzerTest.shouldAnalyzeSelectWithExplicitColumns`,
  `QueryAnalyzerTest.shouldResolveAllColumns`,
  `QueryAnalyzerTest.shouldAnalyzeAliasedSingleTableSelect`,
  `QueryAnalyzerTest.shouldNameSelectedColumnAfterItsAlias`,
  `QueryAnalyzerTest.shouldNameJoinedSelectedColumnsAfterTheirAliases`,
  `QueryAnalyzerTest.shouldAnalyzeSingleInnerJoin`,
  `QueryAnalyzerTest.shouldExpandAllColumnsAcrossJoinedSourcesInOrder`,
  `QueryAnalyzerTest.shouldExpandQualifiedAllColumnsForOneSource`,
  `QueryAnalyzerTest.shouldRejectExcludedJoinReportedAsInnerJoin`,
  `QueryAnalyzerTest.shouldRejectAmbiguousUnqualifiedColumn`,
  `QueryAnalyzerTest.shouldResolveQueryParameterForComparisonOperator`,
  `QueryAnalyzerTest.shouldResolveQueryParametersInsideNestedAndOrExpressions`,
  and `QueryAnalyzerTest.shouldResolveQueryParametersInsideInExpression` cover
  the accepted read shapes.
- `QueryAnalyzerTest.shouldAnalyzeASelectWithoutFrom`,
  `QueryAnalyzerTest.shouldTypeAPlaceholderOfASelectWithoutFrom`,
  `QueryAnalyzerTest.shouldAnalyzeASelectWithoutFromAsAWithBody`,
  `QueryAnalyzerTest.shouldAnalyzeASelectWithoutFromAsASubquerySource`,
  `QueryAnalyzerTest.shouldAnalyzeASelectWithoutFromAsASetOperationBranch`,
  `QueryAnalyzerTest.shouldAnalyzeASelectWithoutFromInsideExists`, and
  `QueryAnalyzerTest.shouldRejectABareWildcardWithoutFrom` cover the `SELECT`
  without `FROM`: the sequence value and the advisory lock whose cast
  placeholder is its parameter, each naming no table and no shared row, such a
  `SELECT` as a `WITH` body, as a subquery source, as a top-level
  set-operation branch, and inside `EXISTS`, and the bare `*` rejection at the
  top level and inside `EXISTS`;
  `JavaCodeGeneratorTest.shouldGenerateJavaDocWithoutACommentOrAQuerySource`
  covers the generated documentation of a query that carries no comment, which
  shows its SQL alone and compiles.
- `QueryAnalyzerTest.shouldAnalyzeAnExistsProjectionWithoutFrom`,
  `QueryAnalyzerTest.shouldAnalyzeACorrelatedExistsProjectionBesideAColumn`,
  `QueryAnalyzerTest.shouldRejectAnExistsProjectionWithoutAnAlias`, and
  `QueryAnalyzerTest.shouldAcceptAnUnaliasedExistsProjectionOutsideTheLeftmostBranch`
  cover the `EXISTS` projection: the aliased non-null `BOOLEAN` column of a
  `SELECT` without `FROM` whose subquery types its own placeholder, the
  correlated `EXISTS` beside a direct column whose inner placeholder binds
  before the outer one, the missing-alias rejection, and the unaliased
  `EXISTS` a non-leftmost set-operation branch may write.
- `QueryAnalyzerTest.shouldEmbedTheRowOfEachQualifiedWildcardOfAJoinedRead`,
  `QueryAnalyzerTest.shouldEmbedOneTableRowUnderEachOfItsAliases`,
  `QueryAnalyzerTest.shouldEmbedTheRowOfAWildcardBesideAScalarCount`,
  `QueryAnalyzerTest.shouldEmbedTheRowOfASingleSourceWildcardBesideAnotherItem`,
  `QueryAnalyzerTest.shouldExpandTheWildcardOfADerivedSourceAsItsOwnColumns`,
  and `QueryAnalyzerTest.shouldResolveRowTableForALoneJoinedWildcard` cover
  the embedded rows of a wildcard: two qualified wildcards and a bare one over
  joined sources, one table under two aliases, a wildcard beside a column and
  beside a count, the shared row of a lone joined wildcard, and the derived
  wildcard that stays expanded columns;
  `JavaCodeGeneratorTest.shouldGenerateResultRecordEmbeddingTheRowOfEachJoinedSource`,
  `JavaCodeGeneratorTest.shouldGenerateRowRecordAndEnumOnlyForAnEmbeddedRow`,
  and
  `JavaCodeGeneratorTest.shouldDisambiguateAnEmbeddedRowComponentFromAColumnOfTheSameName`
  cover the generated record, its inline positional reads and imports, the row
  record and enum an embedded row alone generates, the absent mapper field, and
  the component-name collision;
  `SqlcjCompilerIntegrationTest.shouldGenerateOneSharedRowRecordForAnEmbeddedAndAWholeRowEntry`
  compiles one package whose row record is shared by an entry that embeds the
  table and an entry that returns it whole, and
  `PostgresIntegrationTest.shouldExecuteGeneratedJoinedWildcardReadIntoSharedRowTypesAgainstPostgres`
  executes a joined wildcard read against PostgreSQL 16 whose components are
  instances of the shared row records.
- `QueryAnalyzerTest.shouldEmbedTheRowOfALeftJoinedSourceAsNullable`,
  `QueryAnalyzerTest.shouldEmbedTheRowOfAQualifiedLeftJoinedWildcardAsNullable`,
  and
  `QueryAnalyzerTest.shouldNotResolveRowTableForALoneLeftJoinedWildcard` cover
  the nullable row component of a left-joined source and its declared-nullability
  columns, under a bare `*`, a qualified wildcard beside a column, and a lone
  wildcard that reports no row table;
  `JavaCodeGeneratorTest.shouldGenerateGuardedConstructionForALeftJoinedEmbeddedRow`
  and
  `JavaCodeGeneratorTest.shouldGenerateResultRecordForALoneLeftJoinedWildcard`
  cover the `SqlRow.isNull` guard at the row's own positions,
  the row record generated without a mapper field, and the compiled sources;
  `SqlRowTest.shouldReportAnAllNullRangeAsNull`,
  `SqlRowTest.shouldReportAPartlyNullRangeAsPresent`, and
  `SqlRowTest.shouldReadTheGivenRangeAlone` cover the runtime check over an
  all-`NULL` range, a partly `NULL` range, and a range beside a non-null column
  outside it;
  `SqlcjCompilerIntegrationTest.shouldGenerateOneSharedRowRecordForALeftJoinedAndAWholeRowEntry`
  compiles one package whose one row record is shared by an entry that
  left-joins the table and an entry that returns it whole, and
  `PostgresIntegrationTest.shouldExecuteGeneratedLeftJoinedWildcardAsAnAbsentRowAgainstPostgres`
  executes `c.*, o.*` and a lone `o.*` against PostgreSQL 16, where a customer
  without orders reads a `null` row and a matched order inserted with a `NULL`
  status and `created_at` reads a row whose own components are `null`.
- `QueryAnalyzerTest.shouldResolveAPublicQualifiedSource` covers the
  unqualified, `public`-qualified, quoted, and upper-case qualifier forms of one
  source, and `QueryAnalyzerTest.shouldRejectASourceOfAnotherSchema` covers the
  rejected message of a source of another schema in a `FROM`, an `INNER` and a
  `LEFT JOIN`, and an `INSERT`, an `UPDATE`, and a `DELETE` target.
- `QueryAnalyzerTest.shouldResolveASourceAndACastTypeOfTheConfiguredNamespace`
  covers the unqualified and the `billing`-qualified source and cast type of a
  group that models `billing`, and
  `QueryAnalyzerTest.shouldRejectAPublicSourceUnderAConfiguredNamespace` covers
  the rejected message of a `public` source in such a group.
- `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedAliasedQualifiedQuery`,
  `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedJoinQueryWithDuplicateColumnNames`,
  `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedJoinQueryWithProjectionAliases`,
  and `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedMultipleJoinQuery`
  compile and execute them.
- `PostgresIntegrationTest.shouldExecuteGeneratedOneQueryAgainstPostgres` and
  `PostgresIntegrationTest.shouldExecuteGeneratedManyQueryAgainstPostgres`
  execute an ordered list read against PostgreSQL 16.
- `QueryAnalyzerTest.shouldResolveLikePatternParameterInTextualBindingOrder`,
  `QueryAnalyzerTest.shouldResolveLikePatternParameterFromTextColumn`,
  `QueryAnalyzerTest.shouldNotCreateParameterForLiteralLikePattern`,
  `QueryAnalyzerTest.shouldResolveNullPredicateColumnsWithoutParameters`,
  `QueryAnalyzerTest.shouldRejectUnknownColumnInNullPredicate`,
  `QueryAnalyzerTest.shouldRejectUnsupportedLikePlaceholderForm`, and
  `QueryAnalyzerTest.shouldRejectPlaceholderThatIsNotAnAnalyzedPredicateOperand`
  cover the pattern and null predicates, and
  `PostgresIntegrationTest.shouldExecuteGeneratedTextAndNullPredicatesAgainstPostgres`
  executes `LIKE`, a case-insensitive `ILIKE`, `IS NULL`, and `IS NOT NULL`
  reads against PostgreSQL 16.
- `QueryAnalyzerTest.shouldTypeAnArithmeticPlaceholderFromTheNumericColumnBesideIt`,
  `QueryAnalyzerTest.shouldTypeAnArithmeticPlaceholderInAWritePredicate`, and
  `QueryAnalyzerTest.shouldTypeAnArithmeticPlaceholderThroughNestedArithmetic`
  cover the placeholder arithmetic types in a comparison operand: either
  operand of a read's `WHERE`, a write's `WHERE` whose occurrence stays a bare
  `?`, and the nested and parenthesized forms.
- `QueryAnalyzerTest.shouldTypeAComparisonParameterOfACitextOrNetworkColumn`,
  `QueryAnalyzerTest.shouldTypeAnInListOfACitextColumn`,
  `QueryAnalyzerTest.shouldTypeALikePatternOfACitextColumn`,
  `QueryAnalyzerTest.shouldTypeAListParameterOfACitextOrNetworkColumn`,
  `QueryAnalyzerTest.shouldTypeACitextOrNetworkCast`,
  `QueryAnalyzerTest.shouldTypeExtremumAggregateOfACitextOrNetworkColumn`,
  `QueryAnalyzerTest.shouldRejectExtremumAggregateOfAMacAddressColumn`,
  `QueryAnalyzerTest.shouldResolveOneCitextOrNetworkTypeWithItself`,
  `QueryAnalyzerTest.shouldMergeAJoinColumnOfOneCitextType`, and
  `QueryAnalyzerTest.shouldRejectACitextOrNetworkTypePairedWithAnotherType`
  cover a `citext` and a network address column in a comparison, an `IN` list, a
  `LIKE` pattern, an `= ANY` list, a cast, a `MIN` and a `MAX`, a set operation,
  and a merged join column, with the `MIN` and `MAX` of `macaddr` and
  `macaddr8` and the pairs with another type that stay rejected.
- `QueryAnalyzerTest.shouldTypeAScalarPlaceholderOfAnIntervalColumn`,
  `QueryAnalyzerTest.shouldTypeAListParameterOfAnIntervalColumn`,
  `QueryAnalyzerTest.shouldTypeAnIntervalCast`,
  `QueryAnalyzerTest.shouldTypeACastIntervalPlaceholderInATimestampExpression`,
  and `QueryAnalyzerTest.shouldTypeAggregatesOfAnIntervalColumn` cover an
  `INTERVAL` column in a comparison, an `IN` list, a `BETWEEN` range, an
  `= ANY` list, a cast of every spelling of the fields and precision, a cast
  placeholder inside `now() - :age::interval`, and a `MIN`, `MAX`, `SUM`, and
  `AVG`, and
  `PostgresIntegrationTest.shouldRoundTripIntervalValues` executes the round
  trip and the `now() - :age::interval` filter against PostgreSQL 16.
- `QueryAnalyzerTest.shouldResolveRangeBoundParametersFromTestedColumn`,
  `QueryAnalyzerTest.shouldResolveNegatedRangeBoundParameters`,
  `QueryAnalyzerTest.shouldResolveRangeBoundParametersInTextualBindingOrder`,
  `QueryAnalyzerTest.shouldResolveRangeBoundParameterBesideLiteralBound`,
  `QueryAnalyzerTest.shouldNotCreateParameterForLiteralRange`,
  `QueryAnalyzerTest.shouldRejectUnknownColumnInRangePredicate`, and
  `QueryAnalyzerTest.shouldResolveNamedRangeBoundParameters` cover the range
  predicates, and
  `PostgresIntegrationTest.shouldExecuteGeneratedRangePredicatesAgainstPostgres`
  executes a `BETWEEN` read and a `NOT BETWEEN` read whose bounds use
  out-of-order placeholder indexes against PostgreSQL 16.
- `QueryAnalyzerTest.shouldResolveListParameterOfAnyFromItsComparedColumn`,
  `QueryAnalyzerTest.shouldResolveNamedListParameterOfAnyAtEveryOccurrence`,
  `QueryAnalyzerTest.shouldCarryTheEnumTypeAndBlankPaddingOfAListParameterOfAny`,
  `QueryAnalyzerTest.shouldResolveListParameterOfAnyInWrites`,
  `QueryAnalyzerTest.shouldNameTheCastArgumentOfAnyAfterItsComparedColumn`,
  `QueryAnalyzerTest.shouldNameACastArgumentOutsideTheListPredicateAfterItsPlaceholder`,
  `QueryAnalyzerTest.shouldRejectAListParameterOfAColumnWithoutAnArrayBinding`,
  `QueryAnalyzerTest.shouldRejectAPlaceholderOutsideTheListPredicateShape`, and
  `QueryAnalyzerTest.shouldRejectANameUsedAsBothAListAndItsElement` cover the
  list predicate, its naming, its cast argument, and the forms that stay
  rejected,
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableRepositoryForAListPredicate`
  compiles its `List` method parameter and its array binding, and
  `PostgresIntegrationTest.shouldExecuteGeneratedListPredicateAgainstPostgres`
  and
  `PostgresIntegrationTest.shouldExecuteGeneratedEnumListPredicateAgainstPostgres`
  execute an id list of no, one, and several ids and an enum-column list
  against PostgreSQL 16.
- `QueryAnalyzerTest.shouldResolvePaginationParametersAfterPredicateParameters`,
  `QueryAnalyzerTest.shouldResolvePaginationParametersInTextualBindingOrder`,
  `QueryAnalyzerTest.shouldResolveOffsetParameterBesideUnanalyzedRowCount`,
  `QueryAnalyzerTest.shouldNotCreateParametersForLiteralPagination`,
  `QueryAnalyzerTest.shouldNameNamedPaginationParameterAfterItsPlaceholder`,
  `QueryAnalyzerTest.shouldResolveCastPaginationParameters`,
  `QueryAnalyzerTest.shouldResolveCastPaginationParametersInTextualBindingOrder`,
  `QueryAnalyzerTest.shouldTypeCastPaginationParameterByItsCast`, and
  `QueryAnalyzerTest.shouldRejectPlaceholderInUnsupportedPaginationValue` cover
  pagination, including the cast values and their clause names, and
  `PostgresIntegrationTest.shouldExecuteGeneratedPaginationAgainstPostgres` and
  `PostgresIntegrationTest.shouldExecuteGeneratedCastPaginationAgainstPostgres`
  execute a `LIMIT ... OFFSET ...` page and the same page written as
  `OFFSET ... LIMIT ...`, uncast and cast, against PostgreSQL 16.
- `QueryAnalyzerTest.shouldResolveCastPlaceholdersOfOrderBy`,
  `QueryAnalyzerTest.shouldNameIndexedCastPlaceholderOfOrderByAfterItsIndex`,
  `QueryAnalyzerTest.shouldResolveCastPlaceholderOfEveryReadClause`,
  `QueryAnalyzerTest.shouldNameIndexedCastPlaceholderOfGroupPredicateAfterItsIndex`,
  `QueryAnalyzerTest.shouldResolveCastPlaceholderOfSubquery`,
  `QueryAnalyzerTest.shouldResolveCastPlaceholderOfWithBody`,
  `QueryAnalyzerTest.shouldShareOneParameterBetweenAgreeingCastsOfDifferentClauses`,
  `QueryAnalyzerTest.shouldRejectConflictingCastsOfDifferentClauses`,
  `QueryAnalyzerTest.shouldRejectUncastPlaceholderOutsideTheAnalyzedClauses`, and
  `QueryAnalyzerTest.shouldRejectUnsupportedCastTypeOutsideTheAnalyzedClauses`
  cover the cast placeholders of the ordering, grouping, group-predicate,
  pagination, `FETCH`, `WITH`, and subquery clauses, their names, their shared
  and conflicting repetitions, and the uncast, indirect, and unmapped forms that
  stay rejected, while
  `SqlParserTest.shouldReportPlaceholderOccurrencesInTextualOrder` and
  `SqlParserTest.shouldReportTheCastThatCastsAPlaceholderDirectly` cover the
  syntax-level occurrence order and the cast each occurrence carries,
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableRepositoryForCastPlaceholdersOfEveryClause`
  compiles a repository generated from those clauses, and
  `PostgresIntegrationTest.shouldExecuteGeneratedDynamicSortAgainstPostgres` and
  `PostgresIntegrationTest.shouldExecuteGeneratedExistsSubqueryAgainstPostgres`
  execute a dynamic sort over two sort keys and an `EXISTS` membership check
  against PostgreSQL 16.
- `QueryAnalyzerTest.shouldResolveScalarCountColumnFromItsAlias`,
  `QueryAnalyzerTest.shouldResolveScalarCountBesidePredicateParameter`,
  `QueryAnalyzerTest.shouldResolveScalarCountBesideDirectColumn`,
  `QueryAnalyzerTest.shouldResolveScalarCountBeforeDirectColumn`,
  `QueryAnalyzerTest.shouldResolveGroupedCountBesidePredicateParameter` cover
  the aliased `COUNT(*)` alone and beside a grouped column in either position,
  `QueryAnalyzerTest.shouldTypeCountOfOneArgumentAsANonNullBigint`,
  `QueryAnalyzerTest.shouldTypeCountOfALeftJoinedColumnAsNonNull`,
  `QueryAnalyzerTest.shouldTypeExtremumAggregateFromItsColumn`,
  `QueryAnalyzerTest.shouldTypeExtremumAggregateOfAnEnumColumn`,
  `QueryAnalyzerTest.shouldTypeExtremumAggregateOfAnArrayColumn`,
  `QueryAnalyzerTest.shouldTypeSumAndAverageByTheirColumnType`,
  `QueryAnalyzerTest.shouldReadAnAggregateColumnThroughADerivedSource`, and
  `QueryAnalyzerTest.shouldRejectUnsupportedAggregateProjectionForm` cover a
  count of a column, a `DISTINCT`, an `ALL`, a qualified wildcard, an unmapped
  column, and an expression argument, a count of a left-joined column, every
  `MIN` and `MAX` input including an enum, an array, and a blank-padded
  column, every `SUM` and `AVG` mapping, an aggregate read through a `WITH`
  body and through a subquery source, and the aggregate forms that stay
  rejected,
  `QueryAnalyzerTest.shouldNameAnUnaliasedAggregateAfterItsFunction`,
  `QueryAnalyzerTest.shouldNameAnUnaliasedAggregateBesideAGroupedColumn`,
  `QueryAnalyzerTest.shouldExposeAnUnaliasedAggregateUnderItsStoredName`,
  `QueryAnalyzerTest.shouldNameAnUnaliasedAggregatePastAShorterColumnList`,
  `QueryAnalyzerTest.shouldNameAnUnaliasedAggregateInTheLeftmostBranch`, and
  `QueryAnalyzerTest.shouldRejectAnUnaliasedAggregateWhoseNameAnotherColumnTakes`
  cover each unaliased aggregate's name, type, and nullness, its position
  beside a grouped column, the stored name a subquery source and a `WITH`
  wildcard read it under, a position past a shorter column list, the leftmost
  branch of a set operation, and the name a direct column, another aggregate,
  or a derived source's wildcard already takes, in either order and compared
  ignoring case,
  `QueryAnalyzerTest.shouldTypeAFilteredCountAsANonNullBigint` covers the
  filtered `COUNT` with and without an alias, of a `DISTINCT` column, of a
  column, and of a qualified wildcard,
  `QueryAnalyzerTest.shouldTypeAProjectedArrayAggregateAsANullableArray`,
  `QueryAnalyzerTest.shouldCarryTheEnumTypeAndTheModifiersOfAProjectedArrayAggregate`,
  `QueryAnalyzerTest.shouldRejectUnsupportedArrayAggregateForm`, and
  `QueryAnalyzerTest.shouldNameAnUnaliasedArrayAggregateAfterItsFunction` cover
  an `array_agg`'s type, nullness, name, and alias forms, its enum type and its
  `DISTINCT`, `ALL`, and inner `ORDER BY` spellings, the array, `BYTEA`,
  `JSON`, `JSONB`, subscripted, computed, two-argument, qualified, `FILTER`,
  and `OVER` forms that stay computed, the unmapped column it rejects, a second
  unaliased one of the same projection, and the stored name a `WITH` wildcard
  reads it under,
  `QueryAnalyzerTest.shouldTypeAHavingPlaceholderFromTheAggregateItIsComparedWith`,
  `QueryAnalyzerTest.shouldCarryTheAggregateSpellingInAHavingPlaceholder`,
  `QueryAnalyzerTest.shouldTypeAHavingPlaceholderThroughConnectivesAndEveryLevel`,
  `QueryAnalyzerTest.shouldKeepTheParameterAnotherClauseOrACastStatesBesideAHavingComparison`,
  `QueryAnalyzerTest.shouldKeepTheParameterACataloguePositionStatesBesideAHavingComparison`,
  `QueryAnalyzerTest.shouldTypeNothingFromAHavingAggregateOfAnUnresolvedReference`,
  and `QueryAnalyzerTest.shouldRejectAHavingPlaceholderNoAggregateTypes` cover
  an uncast placeholder compared with each typed aggregate and with the
  filtered `COUNT` in `HAVING`, on either side, named and indexed, the enum,
  blank-padded, and array spellings it carries, the boolean connectives,
  parentheses, and every `SELECT` level it is read in, the parameter another
  clause, a cast, or a catalogue argument position keeps together with the type
  written at the `HAVING` occurrence, a whole-row reference, a system column,
  and a counted wildcard of an unexposed qualifier that state no type on both
  the plain and the filtered path, and the comparisons that stay rejected, and
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForUnaliasedAggregateProjections`
  compiles a `:one` count, a `:one` filtered count, and a grouped count into
  the `Long` return and the `count` component they name, while
  `PostgresIntegrationTest.shouldExecuteGeneratedScalarCountAgainstPostgres`
  compiles a `:one` count into a result record with one `Long` component and
  executes it against PostgreSQL 16 for a matching and a non-matching pattern,
  while
  `PostgresIntegrationTest.shouldExecuteGeneratedGroupedCountAgainstPostgres`
  executes a `:many` grouped count whose result record carries the grouped
  `Boolean` column and the `Long` count in projection order, and
  `PostgresIntegrationTest.shouldExecuteGeneratedAggregatesAgainstPostgres`
  executes an uncast `COUNT`, `COUNT(DISTINCT ...)`, `MIN`, `MAX`, `SUM`, and
  `AVG` read into its `Long`, `LocalDateTime`, and `BigDecimal` components and
  reads the counts as `0` and every other component as `null` over no matching
  row, and
  `PostgresIntegrationTest.shouldExecuteGeneratedUnaliasedAggregatesAgainstPostgres`
  executes an unaliased `count`, `max`, `avg`, and filtered count read through
  a `WITH` body's wildcard, and a `:one` unaliased count of its own, against
  PostgreSQL 16, so the names PostgreSQL gives those columns are the names the
  statement reads them under, and
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForHavingAggregatesArraysAndJsonText`
  and
  `PostgresIntegrationTest.shouldExecuteGeneratedHavingAggregatesArraysAndJsonTextAgainstPostgres`
  compile and then execute, against PostgreSQL 16 and a schema of their own
  with an enum and a `JSONB` column, a `HAVING` comparison with a `COUNT` and
  with a `SUM`, an `array_agg` of the enum column, and a projected `->>` and
  `#>>` path, so each binds its typed argument and reads its list, its
  `String`, and the `null` a JSON `null` key, an absent document, and a group
  of no row produce.
- `QueryAnalyzerTest.shouldTypeACatalogueCallOfAFixedResultType`,
  `QueryAnalyzerTest.shouldTypeATextCatalogueCallFromItsArguments`,
  `QueryAnalyzerTest.shouldTypeDateTruncFromItsValueAndItsTimeZone`,
  `QueryAnalyzerTest.shouldTypeACommonTypeCatalogueCallFromItsArguments`,
  `QueryAnalyzerTest.shouldTypeAWindowValueCatalogueCallFromItsArguments`,
  `QueryAnalyzerTest.shouldTypeACatalogueCallFromItsNestedCallAndAggregateArguments`,
  `QueryAnalyzerTest.shouldKeepTheEnumTypeAndArraySpellingOfACommonType`,
  `QueryAnalyzerTest.shouldReadACatalogueCallOfAPlaceholderArgument`,
  `QueryAnalyzerTest.shouldRejectAnUnknownColumnArgumentOfACatalogueCall`,
  `QueryAnalyzerTest.shouldKeepTheComputedProjectionRejectionForAnUntypedCall`,
  `QueryAnalyzerTest.shouldRequireAResultAliasForATypedCatalogueCall`,
  `QueryAnalyzerTest.shouldTypeACatalogueCallWhereverAProjectionIsResolved`,
  `QueryAnalyzerTest.shouldKeepTheCastTypeAndNullnessOverACatalogueCall`, and
  `QueryAnalyzerTest.shouldWriteACatalogueCallIntoTheExecutableStatementAsWritten`
  cover every catalogue row's type and nullness with a non-null and a nullable
  argument, each argument fact including the literal types, the numeric
  widening, a nested call, an aggregate, a cast, and a placeholder the query
  tests for null, the enum and array common types, the unknown column
  argument, every call the catalogue leaves untyped and its unchanged
  computed-projection rejection, the missing-alias diagnostic and that the type
  is checked before it, a call in a `WITH` body, a subquery source, and a set
  operation branch, a cast over a catalogue call keeping its own type and
  nullness, and the executable statement that writes the call as the query
  does, while
  `FunctionCatalogueIntegrationTest.shouldGenerateTheAnalyzedJavaTypeAndNullnessOfEachResult`,
  `FunctionCatalogueIntegrationTest.shouldReadTheAnalyzedTypeFromPostgresForEachResultColumn`,
  and `FunctionCatalogueIntegrationTest.shouldExecuteEachCatalogueQuery` cover
  one query per catalogue row and form, each `date_trunc` overload, the
  widening `coalesce`, and a `lag` with a default among them, generating a
  repository that compiles, whose Java result type and nullness are asserted
  per column, for each of which PostgreSQL 16 reports the analyzed type, and
  every query of which runs against PostgreSQL 16 with each nullable form
  reading `null` for the row whose columns are `NULL`.
- `SqlParameterCompilerTest.shouldReportTheCallAPlaceholderIsAnArgumentOf`,
  `SqlParameterCompilerTest.shouldReportTheWindowCallOfAnOffsetPlaceholder`,
  `SqlParameterCompilerTest.shouldReportNoCallForAPlaceholderThatIsNoDirectArgument`,
  `QueryAnalyzerTest.shouldTypeAnUncastPlaceholderFromItsCataloguePosition`,
  `QueryAnalyzerTest.shouldExecuteACallArgumentWithoutAWrittenType`,
  `QueryAnalyzerTest.shouldTypeACallArgumentOnlyWhereNoClauseOrCastTypesItsParameter`,
  `QueryAnalyzerTest.shouldRejectTwoCataloguePositionsOfConflictingTypes`,
  `QueryAnalyzerTest.shouldRejectAPlaceholderAtACataloguePositionThatStatesNoType`,
  and `QueryAnalyzerTest.shouldReadATrimWrittenWithoutCharacters` cover the
  call and the argument position the SQL layer reports for a plain call, a
  nested call, a `trim` written with and without characters, and a `lag`
  offset, which reports the window call rather than the plain call the parse
  tree also holds, and no call for a cast, a parenthesized, and a
  `PARTITION BY` or `ORDER BY` placeholder; every position that types an uncast
  placeholder, in `WHERE`, a join `ON` condition, `SET`, `VALUES`, and a
  projection, with the indexed placeholder's own name; the bare `?` such an
  occurrence executes and the type written at an uncast occurrence elsewhere;
  the clause and the cast that type a parameter before its call does; two
  positions of one parameter rejected as conflicting; every position that
  states no placeholder type keeping its diagnostic; and a `trim` written
  without characters read as a column, in a join `ON` condition, and as a typed
  placeholder, while
  `FunctionCatalogueIntegrationTest.shouldGenerateTheAnalyzedJavaTypeOfEachParameter`
  asserts the generated Java type of every parameter of the fixture, whose
  uncast one- and two-argument lock keys, `lower(label) = lower($1)` filter,
  `date_trunc` unit, `lag` offset, and `trim(BOTH FROM ...)` arguments
  PostgreSQL 16 reads and runs with the other catalogue queries.
- `QueryAnalyzerTest.shouldResolveCastProjectionColumnFromItsAlias`,
  `QueryAnalyzerTest.shouldResolveEnumCastProjectionColumn`,
  `QueryAnalyzerTest.shouldResolveArrayCastProjectionColumn`,
  `QueryAnalyzerTest.shouldRejectUnsupportedCastProjectionForm`,
  `QueryAnalyzerTest.shouldResolveCastPlaceholderProjection`,
  `QueryAnalyzerTest.shouldNumberNamedProjectionPlaceholderBeforeThePredicateOne`,
  `QueryAnalyzerTest.shouldResolveCastOfKnownNonNullOperandAsNonNull`,
  `QueryAnalyzerTest.shouldLeaveCastOfAnyOtherOperandNullable`, and
  `QueryAnalyzerTest.shouldLeaveCastOfNullExtendedColumnNullable`
  cover both cast spellings and both alias spellings, the nullable column of
  the cast type including a declared enum and an array, the missing alias and
  the unmapped cast type, the projected cast placeholder, its name, and its
  logical and binding positions, and the operands that decide nullness: a
  `NOT NULL` column qualified and unqualified, a `COUNT`, a
  `COUNT(DISTINCT ...)`, a filtered `COUNT` in both cast spellings, and a cast
  chain of one as non-null beside a nullable column, a column of a
  null-extended source, a `SUM`, a windowed `COUNT`, a qualified
  `pg_catalog.count(*)`, and the unresolved `ctid` and unknown-qualifier
  operands as nullable, and
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForNonNullCastProjections`
  compiles a `:one` filtered `COUNT` cast as a `Long` without a result record
  beside a cast of a nullable column as a record with a `@Nullable`
  component, and
  `PostgresIntegrationTest.shouldExecuteGeneratedCastProjectionAgainstPostgres`
  executes a `:one` cast `SUM` against PostgreSQL 16 whose `BigDecimal`
  component is the sum and `null` when no row matches.
- `QueryAnalyzerTest.shouldTypeAProjectedJsonTextPathAsNullableText`,
  `QueryAnalyzerTest.shouldRejectAProjectedJsonTextPathWithoutAResultAlias`,
  and `QueryAnalyzerTest.shouldRejectAProjectedJsonPathThatReadsNoText` cover a
  projected `->>` and `#>>` path as a nullable `TEXT` column, both alias
  spellings, the path written beside a direct column, the unknown base column
  it rejects, the missing-alias diagnostic and the set-operation branch that
  needs none, and the `->`, `#>`, chained, and parenthesized paths that stay
  computed projections.
- `QueryAnalyzerTest.shouldAnalyzeLeftJoinWithNullableJoinedColumns`,
  `QueryAnalyzerTest.shouldEmbedTheRowOfALeftJoinedSourceAsNullable`,
  `QueryAnalyzerTest.shouldEmbedTheRowOfAQualifiedLeftJoinedWildcardAsNullable`,
  `QueryAnalyzerTest.shouldAnalyzeLeftJoinAfterInnerJoin`,
  `QueryAnalyzerTest.shouldAnalyzeInnerJoinAfterLeftJoin`,
  `QueryAnalyzerTest.shouldResolveLeftJoinedParametersInTextualBindingOrder`,
  and `QueryAnalyzerTest.shouldRejectUnsupportedJoinModifier` cover both
  left-join spellings, the nullable columns of a left-joined source, the
  chained join orders, the unchanged parameters, and the join kinds that stay
  rejected, and
  `PostgresIntegrationTest.shouldExecuteGeneratedLeftJoinAgainstPostgres`
  executes a left join against PostgreSQL 16 whose unmatched row reads the
  joined columns as `null`.
- `QueryAnalyzerTest.shouldAnalyzeRightJoinWithNullableEarlierColumns`,
  `QueryAnalyzerTest.shouldNullExtendEveryEarlierSourceOfARightJoinedGroup`,
  `QueryAnalyzerTest.shouldAnalyzeFullJoinWithNullableColumnsOnBothSides`,
  `QueryAnalyzerTest.shouldEmbedTheRowOfEachFullJoinedSourceAsNullable`,
  `QueryAnalyzerTest.shouldResolveRowTableOfALoneRightJoinedWildcard`,
  `QueryAnalyzerTest.shouldExposeEveryColumnOfAFullJoinedDerivedSourceAsNullable`,
  `QueryAnalyzerTest.shouldNullExtendOnlyTheGroupOfARightJoinedCommaItem`,
  `QueryAnalyzerTest.shouldAnalyzeCommaSeparatedReadSources`,
  `QueryAnalyzerTest.shouldAnalyzeCrossJoinInsideItsOwnGroup`,
  `QueryAnalyzerTest.shouldRejectAReadJoinConditionOutsideItsJoinGroup`,
  `QueryAnalyzerTest.shouldAnalyzeACorrelatedCommaSeparatedListInsideExists`,
  `QueryAnalyzerTest.shouldTypeJoinConditionPlaceholdersOfEveryJoinKindInTextualBindingOrder`,
  `QueryAnalyzerTest.shouldResolveNullabilityOfARightJoinedUpdateFromClause`,
  and `QueryAnalyzerTest.shouldResolveCrossAndCommaJoinedUpdateFromSources`
  cover the outer, cross, and comma joins: both right-join and both full-join
  spellings, the null-extension of every earlier source of a group and of both
  sides of a full join, the nullable embedded rows of a full join, the shared
  row of a lone right-joined wildcard beside the result of a lone
  null-extended one, a full-joined derived source, the group a comma starts and
  the group a cross join joins, the condition scope across groups and into an
  enclosing level, the placeholder types and binding order of every kind, and
  the same rules inside `UPDATE ... FROM`;
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForOuterCrossAndCommaJoins`
  compiles a repository over all four, and
  `PostgresIntegrationTest.shouldExecuteGeneratedOuterCrossAndCommaJoinsAgainstPostgres`
  executes them against PostgreSQL 16, where a right join reads a `null`
  column for an unmatched row, a full join reads an absent embedded row on each
  side, a cross join returns every pair, and a comma-separated list followed by
  a join runs with that join's condition scoped to its own group.
- `QueryAnalyzerTest.shouldWidenTheTypeOfAMergedJoinColumn`,
  `QueryAnalyzerTest.shouldRejectMergedJoinColumnOfTypesThatResolveToNoType`,
  `QueryAnalyzerTest.shouldResolveMergedJoinColumnNullabilityOfEachJoinKind`,
  `QueryAnalyzerTest.shouldNullExtendMergedColumnsOfALaterOuterJoin`,
  `QueryAnalyzerTest.shouldResolveUnqualifiedMergedColumnInALaterJoinCondition`,
  `QueryAnalyzerTest.shouldTypeAPlaceholderFromAMergedColumn`,
  `QueryAnalyzerTest.shouldResolveAMergedColumnInsideAnAggregate`,
  `QueryAnalyzerTest.shouldReadQualifiedJoinColumnsThroughTheirOwnSources`,
  `QueryAnalyzerTest.shouldRejectAmbiguousReferenceBetweenAMergedColumnAndAnotherGroup`,
  `QueryAnalyzerTest.shouldMergeChainedUsingLists`,
  `QueryAnalyzerTest.shouldKeepOneMergedColumnWhenALaterJoinMergesItAgain`,
  `QueryAnalyzerTest.shouldMergeTheCommonColumnsOfANaturalJoin`,
  `QueryAnalyzerTest.shouldJoinANaturalJoinOfNoCommonColumnAsACrossJoin`,
  `QueryAnalyzerTest.shouldExpandAMergingGroupFlatBesideANonMergingGroup`,
  `QueryAnalyzerTest.shouldExpandASourceJoinedAfterAMergingJoinFlat`,
  `QueryAnalyzerTest.shouldExpandANullExtendedSourceJoinedAfterAMergingJoinFlat`,
  `QueryAnalyzerTest.shouldEmbedTheRowOfAQualifiedWildcardOfAMergingGroupSource`,
  `QueryAnalyzerTest.shouldExposeTheMergedColumnsOfADerivedSourceOverAMergingWildcard`,
  `QueryAnalyzerTest.shouldCountTheMergedColumnsOfAnInsertSelectWildcard`,
  `QueryAnalyzerTest.shouldRejectAnInsertSelectWildcardCountOverAMergingGroup`,
  `QueryAnalyzerTest.shouldReadAMergedColumnOfAnUpdateFromClause`,
  `QueryAnalyzerTest.shouldRejectAUsingColumnMissingFromOneSide`, and
  `QueryAnalyzerTest.shouldRejectAJoinColumnRepeatedInTheLeftSide` cover the
  `USING` and `NATURAL` joins: the merged column's widened type and the pair
  that resolves to none, its nullability under each join kind and under a later
  `RIGHT` or `FULL` join, its unqualified reads in a later condition, a
  `WHERE` placeholder, a projection, and an aggregate, the qualified reads of
  each source's own column, the ambiguity against another group, a chained
  `USING` list and one that merges a merged column again, a `NATURAL` join with
  and without common columns, the flat bare `*` beside a non-merging group and
  over a source an `ON` join adds to the group after its latest merge, whether
  that join null-extends it or not, a
  `source.*` embedding, a derived source over a merging `*`, the shared
  `INSERT ... SELECT *` count, `UPDATE ... FROM ... USING`, and each rejected
  join column, while
  `QueryAnalyzerTest.shouldRejectUnsupportedJoinModifier` covers
  `NATURAL CROSS JOIN`, `CROSS JOIN ... USING`, and a `NATURAL` join with an
  `ON` condition or a `USING` list;
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForUsingAndNaturalJoins`
  compiles a repository over a `USING` join, a `NATURAL` join, and a flat
  bare `*`, and
  `PostgresIntegrationTest.shouldExecuteGeneratedMergedJoinColumnsAgainstPostgres`
  executes them against PostgreSQL 16, where a bare `*` over a `USING` join
  reads the merged column first and in its wider type and a
  `FULL JOIN ... USING` reads the present side's value for an unmatched row on
  each side.
- `QueryAnalyzerTest.shouldWriteTheColumnsOfASingleSourceWildcard`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfAJoinedWildcard`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfAWildcardBesideAColumnOfAnotherSource`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfAWildcardOverAMergingGroup`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfABareWildcardOverTwoMergingJoinsOfOneName`,
  `QueryAnalyzerTest.shouldRejectABareWildcardWhoseMergedColumnIsAmbiguous`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfAWildcardOfADerivedSource`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfEachSetOperationBranchWildcard`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfAReturnedWildcard`,
  `QueryAnalyzerTest.shouldWriteTheColumnsOfAReturnedWildcardBesideAnotherItem`,
  `QueryAnalyzerTest.shouldCountOneInsertSelectItemPerWildcardColumn`,
  `QueryAnalyzerTest.shouldLeaveTheWildcardOfAPredicateSubqueryAsWritten`,
  `QueryAnalyzerTest.shouldWriteTypeHintsAroundAnExpandedWildcard`, and
  `QueryAnalyzerTest.shouldWriteTheStoredNameOfEachExpandedColumn` pin the
  executed statement of each expanded wildcard: a single-source and a joined
  one, qualified and bare, the wildcard beside a column of another source, a
  merging group's unqualified merged column under each join kind and the
  qualified columns of one of its sources, two merging joins of one name, the
  rejection of the ambiguous merged column, a `WITH` body and a subquery
  source with its own wildcard, each branch of a set operation, every
  `RETURNING` form and one beside another item, an insert's `SELECT`, the
  predicate subquery's `*` that stays as written, the type hints and binding
  order around an expanded wildcard, and the stored name of every folded,
  delimited, spaced, and keyword name;
  `DefaultSchemaParserTest.shouldStoreTheFoldedNameOfEachCreatedColumn`,
  `DefaultSchemaParserTest.shouldStoreTheFoldedNameOfAnAddedColumn`,
  `DefaultSchemaParserTest.shouldStoreTheFoldedNameOfARenamedColumn`, and
  `DefaultSchemaParserTest.shouldKeepTheStoredNameOfEachChangedColumn` cover
  the stored name each `CREATE TABLE`, `ADD COLUMN`, and `RENAME COLUMN`
  records and the type, nullability, and enum-rename changes that keep it;
  `SqlcjCompilerIntegrationTest.shouldGenerateTheAnalyzedColumnsOfAWildcard`
  pins the generated text block of the wildcard beside another source's column
  and compiles its repository; and
  `PostgresIntegrationTest.shouldReadTheWildcardColumnsAfterTheDatabaseGainsAColumn`,
  `PostgresIntegrationTest.shouldReadTheWildcardColumnsOfATableWithAnUnmodeledColumn`,
  and
  `PostgresIntegrationTest.shouldReadTheWildcardColumnsOfFoldedAndDelimitedNames`
  execute them against PostgreSQL 16, where the probe still reads the email
  after `orders` gains a column, `SELECT *` and `RETURNING *` read the
  analyzed columns of a table whose database copy holds an unmodeled column
  between two of them, and the folded and delimited names of a wildcard's
  source and columns read their own columns.
- `QueryAnalyzerTest.shouldAnalyzeAnInnerLateralBodyCorrelatedToAnEarlierSource`,
  `QueryAnalyzerTest.shouldReadAnEarlierGroupAndItsOwnGroupInsideALateralBody`,
  `QueryAnalyzerTest.shouldRejectALeftSideReferenceInsideARightOrFullJoinedLateralBody`,
  `QueryAnalyzerTest.shouldAnalyzeAnUncorrelatedRightOrFullJoinedLateralSource`,
  `QueryAnalyzerTest.shouldAnalyzeAFirstItemLateralSourceInsideExists`,
  `QueryAnalyzerTest.shouldAnalyzeALateralSourceOfAnUpdateFromClause`,
  `QueryAnalyzerTest.shouldAnalyzeALateralSourceOfADeleteUsingClause`,
  `QueryAnalyzerTest.shouldRejectAWriteTargetReferenceInsideALateralSource`,
  `QueryAnalyzerTest.shouldTypeALateralBodyPlaceholderFromAnOuterColumn`,
  `QueryAnalyzerTest.shouldBindLateralBodyParametersInTextualOrder`,
  `QueryAnalyzerTest.shouldReadColumnsOfALeftJoinedLateralBodyAsNullable`,
  `QueryAnalyzerTest.shouldReadANullExtendedOuterColumnOfALateralBodyAsNullable`,
  and `QueryAnalyzerTest.shouldAnalyzeACorrelatedSetOperationLateralBody` cover
  the `LATERAL` scope rule: the body of an inner, a comma-separated, and a
  joined `LATERAL` source reading the earlier groups and the earlier sources of
  its own group, the left side of a `RIGHT` or a `FULL` join it cannot see
  beside the uncorrelated form of each, the enclosing query a `LATERAL` first
  `FROM` item of a predicate subquery reads, the `UPDATE ... FROM` and
  `DELETE ... USING` clauses whose sources it reads and whose target it never
  does, a placeholder typed from an outer column, the textual binding order
  across an outer condition, the body, its own condition, and `WHERE`, the
  nullability a `LEFT JOIN LATERAL` and a null-extended outer source state, and
  a correlated set-operation body, while
  `QueryAnalyzerTest.shouldRejectExcludedDerivedSourceForm` covers the missing
  alias and the alias column list of a `LATERAL` source;
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForLateralJoins`
  compiles a repository over an inner, a left, a comma-separated, an
  `UPDATE ... FROM`, and a `DELETE ... USING` `LATERAL` source, and
  `PostgresIntegrationTest.shouldExecuteGeneratedLateralJoinsAgainstPostgres`
  executes an inner and a left `LATERAL` join with a body placeholder against
  PostgreSQL 16, where a team the body matches no row of is absent from the
  inner join and reads `null` columns in the left one.
- `QueryAnalyzerTest.shouldAnalyzeJoinConditionOfAnyBooleanExpression`,
  `QueryAnalyzerTest.shouldReadFilteredLeftJoinedColumnsAsNullable`,
  `QueryAnalyzerTest.shouldResolveJoinConditionParameterInTextualBindingOrder`,
  `QueryAnalyzerTest.shouldResolveNamedJoinConditionParameter`,
  `QueryAnalyzerTest.shouldTypeCastJoinConditionPlaceholderFromItsCast`,
  `QueryAnalyzerTest.shouldRejectJoinConditionReferenceToLaterSource`,
  `QueryAnalyzerTest.shouldRejectUnknownJoinConditionColumn`, and
  `QueryAnalyzerTest.shouldRejectJoinWithoutOneOnCondition` cover a composite
  key, a comparison other than equality, a condition over one source alone, an
  unqualified reference, `ON TRUE`, the nullability of a filtered left join,
  the uncast, named, and cast placeholder forms and their binding order, the
  join scope, and the joins that carry no single `ON` condition;
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForJoinConditions`
  compiles a repository over them, and
  `PostgresIntegrationTest.shouldExecuteGeneratedFilteredLeftJoinAgainstPostgres`
  executes a filtered left join against PostgreSQL 16 whose filtered-out and
  unmatched rows read the joined components as `null`.
- `QueryAnalyzerTest.shouldResolveCommonTableExpressionSource`,
  `QueryAnalyzerTest.shouldResolveChainedCommonTableExpressions`,
  `QueryAnalyzerTest.shouldReadTheSchemaTableInsideACommonTableExpressionNamedLikeIt`,
  `QueryAnalyzerTest.shouldResolveCommonTableExpressionDeclaredInsideASubquerySource`,
  `QueryAnalyzerTest.shouldResolveSubquerySourceOfAJoin`,
  `QueryAnalyzerTest.shouldReadColumnsOfALeftJoinedDerivedSourceAsNullable`,
  `QueryAnalyzerTest.shouldResolveCountAndCastColumnsThroughADerivedSource`,
  `QueryAnalyzerTest.shouldResolveQuerySpecificResultForAllColumnsOfADerivedSource`,
  `QueryAnalyzerTest.shouldBindDerivedSourceParametersInTextualOrder`,
  `QueryAnalyzerTest.shouldAnalyzeACommonTableExpressionReadOnlyInsideAPredicateSubquery`,
  `QueryAnalyzerTest.shouldAcceptMaterializedCommonTableExpression`,
  `QueryAnalyzerTest.shouldRenameCommonTableExpressionColumnsByItsColumnList`,
  `QueryAnalyzerTest.shouldRenameOnlyTheLeadingColumnsOfAShorterColumnList`,
  `QueryAnalyzerTest.shouldNameAnUnaliasedAggregatePastAShorterColumnList`,
  `QueryAnalyzerTest.shouldNameAnUnaliasedAggregateAndCastFromTheColumnList`,
  `QueryAnalyzerTest.shouldResolveARepeatedBodyColumnNameWithAColumnList`,
  `QueryAnalyzerTest.shouldRejectAnOuterSourceReferenceInsideASubquerySource`, and
  `QueryAnalyzerTest.shouldRejectExcludedDerivedSourceForm` cover the derived
  sources: a `WITH` source whose placeholder is typed and named from its own
  column, chained clauses, a clause named like a table whose body reads that
  table, a clause declared inside a subquery source, a joined subquery, the
  nullable columns of a left-joined derived source selected by name and by
  wildcard, an aliased `COUNT(*)` and an aliased cast read through a derived
  source, the query-specific result of `SELECT *` over one, the textual binding
  order across a `WITH` body, a subquery source, and the outer query, a clause
  read only inside a predicate subquery, the accepted `MATERIALIZED` spellings,
  a column list that renames a `WITH` name's columns by position, a shorter one
  that renames the leading column alone, an unaliased aggregate past such a
  list read under the name PostgreSQL gives it, an unaliased aggregate and cast
  named by the list, a repeated body name the list resolves, the outer source a
  subquery body does not see, and every rejected derived-source and `WITH`
  form, including a list longer than its body, a repeated name the list itself
  states, and a data-modifying body reported without an internal error;
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForDerivedSources`
  compiles a repository over a left-joined `WITH` report and a paged subquery
  source, and
  `PostgresIntegrationTest.shouldExecuteGeneratedDerivedSourcesAgainstPostgres`
  executes both against PostgreSQL 16, reading the unmatched report row's
  derived column as `null`;
  `PostgresIntegrationTest.shouldExecuteGeneratedWithColumnListsAgainstPostgres`
  executes a joined `WITH` clause whose column list renames its grouped column
  and names an unaliased `count(*)`, and a shorter list, where a column the
  list does not name keeps its body's name.
- `QueryAnalyzerTest.shouldRejectAFunctionSource` covers the three
  function-source texts per position: `unnest` in a read's `FROM`, a join, a
  `LATERAL` call, a `ROWS FROM` list, an `INSERT ... SELECT`, and an
  `UPDATE ... FROM`, `generate_series` in a `FROM`, a `LATERAL` call, and at
  the head of a `ROWS FROM` list, upper-cased as well, and `jsonb_each` and
  `pg_catalog.generate_series`, which name only what a source may be;
  `QueryAnalyzerTest.shouldAnalyzeTheSeriesTheFunctionSourceRejectionNames`
  takes the example out of the `generate_series` diagnostic itself and covers
  it analyzing as one nullable `INTEGER` column `n`; and
  `PostgresIntegrationTest.shouldExecuteTheGeneratedFormsTheRejectionsNameAgainstPostgres`
  generates, compiles, and executes that series against PostgreSQL 16, reading
  `1` through `10`, beside the `::text` read of the `void`-call rejection, whose
  advisory lock reads back as the empty string.
- `QueryAnalyzerTest.shouldAnalyzeARecursiveCommonTableExpression`,
  `QueryAnalyzerTest.shouldNameRecursiveCommonTableExpressionColumnsByItsColumnList`,
  `QueryAnalyzerTest.shouldAnalyzeARecursiveFirstTermWithoutFrom`,
  `QueryAnalyzerTest.shouldResolveARecursiveFirstTermOfSeveralBranches`,
  `QueryAnalyzerTest.shouldAcceptARecursiveTermNarrowerThanItsFirstTerm`,
  `QueryAnalyzerTest.shouldReadARecursiveColumnNullableInEitherTerm`,
  `QueryAnalyzerTest.shouldMakeEveryRecursiveColumnNullableWhenTheRecursiveTermAddsOne`,
  `QueryAnalyzerTest.shouldAnalyzeAnItemOfARecursiveListThatDoesNotReadItself`,
  `QueryAnalyzerTest.shouldAnalyzeARecursiveCommonTableExpressionOfAWrite`,
  `QueryAnalyzerTest.shouldAnalyzeARecursiveListInsideASubquerySource`,
  `QueryAnalyzerTest.shouldRejectARecursiveTermOutsideItsFirstTermType`, and
  `QueryAnalyzerTest.shouldRejectAnExcludedRecursiveForm` cover the recursive
  clauses: a hierarchy walk whose recursive term joins the clause and types a
  placeholder from one of its columns in textual binding order, a column list
  naming an unaliased cast of the first term, a first term without `FROM`, a
  first term of several branches, a recursive term narrower than its first
  term, a column nullable in either term and the recursive term's own nullable
  column that makes every column nullable, the items of a recursive list that
  read themselves not at all, a recursive `DELETE` and `UPDATE`, a recursive
  list inside a subquery source, and every rejection: the clause read in its
  first term, in a plain body, in a subquery of the last branch, and in an
  `INTERSECT`-ended body, a clause read before its declaration, `SEARCH`,
  `CYCLE`, `MINUS`, a recursive term of another column count, and the
  first-term type diagnostic;
  `PostgresIntegrationTest.shouldExecuteGeneratedRecursiveCtesAgainstPostgres`
  executes a hierarchy walk over a self-referencing table and a `FROM`-less
  seed series against PostgreSQL 16 and confirms that PostgreSQL itself rejects
  an `integer` first term with a `bigint` recursive term, and
  `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedRecursiveQuery`
  executes the reference service's recursive level series against its migrated
  database.
- `QueryAnalyzerTest.shouldTypePredicateSubqueryPlaceholderFromItsOwnColumn`,
  `QueryAnalyzerTest.shouldTypePredicateSubqueryPlaceholderOfAJoinCondition`,
  `QueryAnalyzerTest.shouldTypePredicateSubqueryPlaceholderOfAnUpdate`,
  `QueryAnalyzerTest.shouldTypePredicateSubqueryPlaceholderOfADelete`,
  `QueryAnalyzerTest.shouldTypePredicateSubqueryPlaceholderOfAConflictPredicate`,
  `QueryAnalyzerTest.shouldTypeCorrelatedPlaceholderFromAnEnclosingSource`,
  `QueryAnalyzerTest.shouldTypeNestedPredicateSubqueryPlaceholdersFromEveryLevel`,
  `QueryAnalyzerTest.shouldResolveAnUnqualifiedColumnInTheInnermostLevelThatHasIt`,
  `QueryAnalyzerTest.shouldResolveAReusedAliasInTheInnermostLevel`,
  `QueryAnalyzerTest.shouldAcceptOneColumnNameExposedByTwoLevels`,
  `QueryAnalyzerTest.shouldRejectAnUnknownColumnNamingEveryVisibleSource`,
  `QueryAnalyzerTest.shouldRejectAnAmbiguousColumnWithinOnePredicateSubqueryLevel`,
  `QueryAnalyzerTest.shouldShareOneParameterBetweenTwoLevelsOfOneName`,
  `QueryAnalyzerTest.shouldBindPredicateSubqueryParametersInTextualOrder`,
  `QueryAnalyzerTest.shouldTypePlaceholderOfANegatedPredicate`,
  `QueryAnalyzerTest.shouldAcceptPredicateSubquerySelectItems`,
  `QueryAnalyzerTest.shouldAcceptAnUnmappedColumnOfAPredicateSubquerySelectList`,
  `QueryAnalyzerTest.shouldRejectAnUnknownColumnOfAPredicateSubquerySelectList`,
  `QueryAnalyzerTest.shouldAnalyzeASetOperationInsideAPredicateSubquery`, and
  `QueryAnalyzerTest.shouldResolveAWriteCommonTableExpressionInsideItsPredicateSubquery`
  cover the predicate subqueries: each analyzed form in a read's `WHERE`, a
  join `ON` condition, an `UPDATE`, a `DELETE`, and a `DO UPDATE` predicate,
  with the executable SQL unchanged; a correlated placeholder typed from a
  qualified and an unqualified outer column and from every level of a nested
  subquery; an unqualified column and a reused alias resolved in the innermost
  level; one column name exposed by two levels accepted; an unknown column
  naming every visible source innermost outward and an ambiguous column of one
  level rejected; one name shared by two levels as one parameter; the textual
  binding order across levels; the placeholder of a negated predicate; the
  select-list items a subquery accepts, an unmapped column included, and the
  unknown one it rejects; a set operation analyzed branch by branch inside an
  `EXISTS`, an `IN`, and a scalar comparison of a read and inside a `DELETE`
  predicate, with its own paging typed; and a write's `WITH` clause read by its
  own predicate subquery;
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForPredicateSubqueries`
  compiles a repository over uncast `EXISTS`, `NOT EXISTS`, and `IN` membership
  checks, and
  `PostgresIntegrationTest.shouldExecuteGeneratedUncastPredicateSubqueriesAgainstPostgres`
  executes an uncast membership check and a correlated `NOT EXISTS` filter
  against PostgreSQL 16.
- `QueryAnalyzerTest.shouldResolveRowTableForFullRowSelect`,
  `QueryAnalyzerTest.shouldNotResolveRowTableForQuerySpecificResult`,
  `QueryAnalyzerTest.shouldNotResolveRowTableForJoinedWildcard`, and
  `QueryAnalyzerTest.shouldNotResolveRowTableForExecWrite` cover which reads
  return one complete table row.
- `QueryAnalyzerTest.shouldAnalyzeEachSetOperator`,
  `QueryAnalyzerTest.shouldGroupIntersectBranchesBeforeTheOtherOperators`,
  `QueryAnalyzerTest.shouldResolveSetOperationColumnTypeAcrossBranches`,
  `QueryAnalyzerTest.shouldResolveOneSetOperationColumnTypeToItself`,
  `QueryAnalyzerTest.shouldRejectUnresolvableSetOperationColumnType`,
  `QueryAnalyzerTest.shouldRejectDifferentSetOperationColumnCounts`,
  `QueryAnalyzerTest.shouldRejectMinus`,
  `QueryAnalyzerTest.shouldAcceptAnUnaliasedCastOrAggregateOutsideTheLeftmostBranch`,
  `QueryAnalyzerTest.shouldNameAnUnaliasedAggregateInTheLeftmostBranch`,
  `QueryAnalyzerTest.shouldRequireAResultAliasInTheLeftmostBranch`,
  `QueryAnalyzerTest.shouldReturnTheSharedRowRecordWhenEveryBranchReturnsOneTablesRow`,
  `QueryAnalyzerTest.shouldReturnFlatColumnsWhenABranchReturnsItsOwnResult`,
  `QueryAnalyzerTest.shouldResolveTheExpandedColumnsOfAWildcardBesideAnotherItem`,
  `QueryAnalyzerTest.shouldBindSetOperationParametersInTextualOrder`,
  `QueryAnalyzerTest.shouldShareOneNamedParameterAcrossSetOperationBranches`,
  `QueryAnalyzerTest.shouldAcceptASetOperationOrderingOfItsResultColumns`,
  `QueryAnalyzerTest.shouldRejectASetOperationOrderingOutsideItsResultColumns`,
  `QueryAnalyzerTest.shouldAnalyzeACommonTableExpressionBeforeASetOperation`,
  `QueryAnalyzerTest.shouldAnalyzeAParenthesizedSetOperationBranch`,
  `QueryAnalyzerTest.shouldResolveTheOwnClausesOfANestedSetOperationBranch`,
  `QueryAnalyzerTest.shouldRejectANestedSetOperationOrderingOutsideItsResultColumns`,
  `QueryAnalyzerTest.shouldRejectASetOperationWithoutResultQueryType`,
  `QueryAnalyzerTest.shouldAnalyzeASetOperationAsACommonTableExpressionBody`,
  `QueryAnalyzerTest.shouldAnalyzeASetOperationAsASubquerySource`, and
  `QueryAnalyzerTest.shouldRejectAnExcludedNestedSetOperation` cover the
  set operations: each operator with and without `ALL`, the nullability of its
  own operator and of `INTERSECT` grouped before `UNION` and `EXCEPT`, every
  widening rule in both branch orders, one identical enum and array type, every
  type and column-count rejection with its spelled types, `MINUS`, the
  unaliased cast and aggregate of a later branch beside the cast alias the
  leftmost branch still requires and the name an unaliased aggregate takes
  there, the shared row record of whole-row branches and the
  flat columns of every other result, the textual binding order across branches
  and the trailing page, the orderings named by column, by position, and by an
  unknown or qualified reference, the `WITH` clause every branch reads, a
  parenthesized and a nested branch, the ordering and the paging a nested
  branch carries itself, the result annotation such a read requires, and the
  nested locations: the names, the widened type, the operator nullability, and
  the outer placeholder of a `WITH` body and of a subquery source, the textual
  binding order across their branches and the query reading them, and the
  column-count, `MINUS`, nested `ORDER BY`, and distinct-name rejections those
  locations keep, while
  `QueryAnalyzerTest.shouldRejectASetOperationAsAnInsertRowSource` and
  `QueryAnalyzerTest.shouldAnalyzeAnInsertSelectFromASetOperationSubquerySource`
  cover the rejection of a set operation as an `INSERT` row source and the
  subquery rewrite that diagnostic names;
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForSetOperations`
  compiles a repository over an ordered and paged `UNION`, an `EXCEPT ALL` of a
  parenthesized `INTERSECT`, and a `UNION` of whole-row branches that returns
  the shared row record;
  `PostgresIntegrationTest.shouldExecuteGeneratedSetOperationsAgainstPostgres`
  executes `UNION`, `UNION ALL`, `INTERSECT`, `EXCEPT`, and a trailing `LIMIT`
  against PostgreSQL 16,
  `PostgresIntegrationTest.shouldExecuteGeneratedNestedSetOperationsAgainstPostgres`
  executes a `UNION` as a `WITH` body, a `UNION ALL` subquery source filtered
  through its resolved column, and a `UNION` inside an `IN` predicate, and
  `PostgresIntegrationTest.shouldResolveSetOperationColumnTypesAsPostgresDoes`
  confirms every widening rule and both character orders against the column
  type PostgreSQL 16 itself reports for the same query; and
  `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedSetOperationQueries`
  executes the reference service's `UNION` and `UNION ALL` title reads against
  its migrated database.

Writes and `RETURNING`:

- `QueryAnalyzerTest.shouldAnalyzeInsert`, `QueryAnalyzerTest.shouldAnalyzeUpdate`,
  `QueryAnalyzerTest.shouldAnalyzeDelete`,
  `QueryAnalyzerTest.shouldAnalyzeInsertReturningColumnsInDeclaredOrder`,
  `QueryAnalyzerTest.shouldExpandInsertReturningAllColumnsInSchemaOrder`,
  `QueryAnalyzerTest.shouldAnalyzeDeleteReturningAllColumns`,
  `QueryAnalyzerTest.shouldRejectUnsupportedReturningItem`,
  `QueryAnalyzerTest.shouldRejectUnknownReturningColumn`, and
  `QueryAnalyzerTest.shouldRejectExcludedReturningWriteForm` cover the write
  shapes, and
  `QueryAnalyzerTest.shouldAnalyzeReturningWriteWithACommonTableExpression`,
  `QueryAnalyzerTest.shouldAnalyzeCommonTableExpressionOfAWriteWithoutReturning`,
  and
  `QueryAnalyzerTest.shouldRenameColumnsOfAWriteCommonTableExpressionByItsColumnList`
  cover the `WITH` clause of a returning and of an `:exec` write, whose body
  types its own placeholders while the returned columns stay the target's, and
  the column list that renames such a clause's columns.
- `QueryAnalyzerTest.shouldTypeUpdateWhereParameterFromAnAddedSourceColumn`,
  `QueryAnalyzerTest.shouldTypeDeleteWhereParameterFromAUsingSourceColumn`,
  `QueryAnalyzerTest.shouldTypeJoinConditionParameterOfAnUpdateFromClause`,
  `QueryAnalyzerTest.shouldResolveCommaSeparatedUpdateFromSources`,
  `QueryAnalyzerTest.shouldResolveSubquerySourceOfAnUpdateFromClause`,
  `QueryAnalyzerTest.shouldResolveCommonTableExpressionSourceOfADeleteUsingClause`,
  `QueryAnalyzerTest.shouldRejectAnUpdateFromJoinConditionOutsideItsJoinGroup`,
  `QueryAnalyzerTest.shouldResolveNullabilityOfJoinedWriteReturningColumns`,
  `QueryAnalyzerTest.shouldResolveRowTableForATargetWildcardOfAWrite`,
  `QueryAnalyzerTest.shouldNotResolveRowTableForATargetWildcardBesideAnotherColumn`,
  `QueryAnalyzerTest.shouldEmbedTheTargetRowOfABareReturningWildcardBesideAnotherColumn`,
  `QueryAnalyzerTest.shouldRejectAnUnsupportedJoinedWriteReturningWildcard`,
  `QueryAnalyzerTest.shouldRejectAnUnknownReturningWildcardQualifier`,
  `QueryAnalyzerTest.shouldRejectARepeatedJoinedWriteSourceName`,
  `QueryAnalyzerTest.shouldBindJoinedUpdateParametersInTextualOrder`, and
  `QueryAnalyzerTest.shouldShareOneNamedParameterAcrossAJoinedUpdate` cover
  `UPDATE ... FROM` and `DELETE ... USING`: a `WHERE` placeholder typed from a
  column of an added source, a join condition's own placeholders, a
  comma-separated list, a subquery and a common table expression as sources
  with their bodies' placeholders typed, a join condition that names the
  target or an earlier comma-separated source rejected as an unknown
  qualifier, the nullability of a returned column of a null-extended source, the
  target's shared row returned by `RETURNING <target>.*` on a joined and on a
  single-table write, the query-specific result in which a qualified and a bare
  target wildcard beside another column embeds the target's row, the bare `*`,
  other-source wildcard, aliased wildcard, unknown
  qualifier, and repeated source-name rejections, and the textual binding
  order across `SET`, the added sources, and `WHERE`, with indexed and named
  placeholders, while the executable SQL stays the query's own.
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForJoinedWrites`
  compiles the generated sources of a joined update, a left-joined update, and
  a `USING` delete, and
  `PostgresIntegrationTest.shouldExecuteGeneratedJoinedWritesAgainstPostgres`
  executes a joined update returning the target's shared row and a `USING`
  delete returning a column of each source against PostgreSQL 16.
- `QueryAnalyzerTest.shouldAnalyzeInsertWithSeveralValuesRows`,
  `QueryAnalyzerTest.shouldAnalyzeIndexedInsertWithSeveralValuesRows`,
  `QueryAnalyzerTest.shouldAnalyzeInsertSelectWithoutFrom`,
  `QueryAnalyzerTest.shouldNameAnInsertSelectCastItemAfterItsTargetColumn`,
  `QueryAnalyzerTest.shouldNotTypeAnInsertSelectItemOfASubscriptedTarget`,
  `QueryAnalyzerTest.shouldAnalyzeInsertSelectFromATable`,
  `QueryAnalyzerTest.shouldCountOneInsertSelectItemPerWildcardColumn`,
  `QueryAnalyzerTest.shouldAnalyzeInsertSelectReadingACommonTableExpressionOfTheInsert`,
  `QueryAnalyzerTest.shouldAnalyzeACommonTableExpressionOfAnInsertSelect`,
  `QueryAnalyzerTest.shouldAnalyzeACommonTableExpressionOfAValuesSource`,
  `QueryAnalyzerTest.shouldAnalyzeParenthesizedValuesRowsAtAnyDepth`,
  `QueryAnalyzerTest.shouldAnalyzeSeveralValuesRowsWithConflictAndReturningAllColumns`,
  `QueryAnalyzerTest.shouldAnalyzeInsertSelectWithConflictUpdateAndReturningColumns`,
  `QueryAnalyzerTest.shouldBindInsertSelectParametersInTextualOrder`,
  `QueryAnalyzerTest.shouldRejectAnInsertRowSourceOutsideTheSubset`,
  `QueryAnalyzerTest.shouldRejectInsertColumnAndValueCountMismatch`,
  `QueryAnalyzerTest.shouldRejectASetOperationAsAnInsertRowSource`, and
  `QueryAnalyzerTest.shouldRejectAnInsertSelectItemOutsideItsSources` cover the
  multi-row and `SELECT`-sourced inserts: several rows with a repeated named
  placeholder and with repeated indexed placeholders beside a `DEFAULT`; the
  `FROM`-less `SELECT` of an `unnest` bulk insert; a cast item typed by its
  cast and named after its target column; a subscripted target that types
  nothing; a `SELECT` over joined tables whose `ON`, `WHERE`, and `LIMIT`
  placeholders are typed by the clause rules; the wildcard items counted per
  source column; both `WITH` placements and a `WITH` on a `VALUES` source;
  parenthesized rows at any depth, with and without `RETURNING`;
  `ON CONFLICT DO NOTHING` with `RETURNING *` on several rows and
  `DO UPDATE ... WHERE` with a returned column list on a `SELECT` source; the
  textual binding order across the insert's `WITH` body, its items, its
  `WHERE`, and its conflict clause; and the row-source, count-mismatch,
  set-operation, unknown-column, and target-qualifier rejections. The
  generated sources of these inserts are compiled by
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForMultiRowAndSelectSourcedInserts`,
  and
  `PostgresIntegrationTest.shouldExecuteGeneratedMultiRowAndSelectSourcedInsertsAgainstPostgres`
  executes a multi-row insert, an `unnest` bulk insert with
  `ON CONFLICT DO NOTHING RETURNING *`, and a table-sourced insert with a
  `WHERE` placeholder against PostgreSQL 16.
- `QueryAnalyzerTest.shouldNameInsertReturningColumnsFromTheirAliases`,
  `QueryAnalyzerTest.shouldNameUpdateReturningColumnFromABareAlias`,
  `QueryAnalyzerTest.shouldNameDeleteReturningColumnQualifiedThroughTheTargetAlias`,
  and `QueryAnalyzerTest.shouldNameReturningColumnFromAQuotedAlias` cover an
  aliased returned column on each write statement, both alias spellings, a
  quoted alias, a column qualified through the target alias, and the schema
  type, nullability, parameters, and binding order an alias leaves unchanged,
  while `QueryAnalyzerTest.shouldRejectUnsupportedReturningItem` covers the
  aliased `*` and aliased computed items that stay rejected.
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForAliasedReturningWrites`
  compiles result records named from the aliases, and
  `PostgresIntegrationTest.shouldExecuteGeneratedAliasedReturningWritesAgainstPostgres`
  executes the three aliased returning writes against PostgreSQL 16 and reads
  the aliased components.
- `QueryAnalyzerTest.shouldTypeACastReturningItemByItsCast`,
  `QueryAnalyzerTest.shouldEmbedTheTargetRowBesideACastReturningItem`,
  `QueryAnalyzerTest.shouldResolveNullnessOfACastReturningItem`,
  `QueryAnalyzerTest.shouldResolveEnumCastReturningItem`,
  `QueryAnalyzerTest.shouldResolveArrayCastReturningItem`, and
  `QueryAnalyzerTest.shouldRejectUnsupportedCastReturningItem` cover the
  returned cast: both cast spellings and both alias spellings beside a direct
  column, the target wildcard whose row is embedded before it, the nullness read
  from a `NOT NULL` target column, an added source's column, a null-extended
  source's column, and a nullable column, the enum and array cast types, and the
  missing alias and unmapped cast type that are rejected, while
  `QueryAnalyzerTest.shouldRejectUnsupportedReturningItem` and
  `QueryAnalyzerTest.shouldRejectASubscriptedReturningItem` cover the
  arithmetic, function-call, subscripted, and sliced items that are rejected
  naming the cast that states their type, with and without an alias, and
  `PostgresIntegrationTest.shouldExecuteGeneratedCastReturningItemsAgainstPostgres`
  executes an upsert's `RETURNING id, (xmax = 0)::boolean AS inserted` and
  `RETURNING *, (xmax = 0)::boolean AS inserted` against PostgreSQL 16, over a
  new row and then a conflicting one, and reads the generated signature, the
  embedded row record, and the flag.
- `QueryAnalyzerTest.shouldAnalyzeInsertWithNonBindingValues`,
  `QueryAnalyzerTest.shouldAnalyzeNamedInsertWithNonBindingValues`,
  `QueryAnalyzerTest.shouldAnalyzeReturningInsertWithNonBindingValues`,
  `QueryAnalyzerTest.shouldAnalyzeUpdateWithNonBindingAssignments`,
  `QueryAnalyzerTest.shouldAnalyzeWriteWithoutAnyPlaceholder`,
  `QueryAnalyzerTest.shouldAnalyzeNonBindingValueOnAnUnsupportedTypeColumn`,
  `QueryAnalyzerTest.shouldRejectAnUnknownNonBindingTargetColumn`,
  `QueryAnalyzerTest.shouldRejectAPlaceholderInsideAnInsertValue`,
  `QueryAnalyzerTest.shouldRejectAPlaceholderInsideAnUpdateAssignment`, and
  `QueryAnalyzerTest.shouldRejectExcludedWriteValueForm` cover the values that
  bind no placeholder, their numbering and binding order, and the nearby
  rejections.
- `QueryAnalyzerTest.shouldTypeAnAssignedPlaceholderFromTheNumericColumnBesideIt`,
  `QueryAnalyzerTest.shouldNameAnIndexedAssignedPlaceholderAfterItsNumericColumn`,
  `QueryAnalyzerTest.shouldKeepTheCastTypeOfAnAssignedPlaceholderInArithmetic`,
  `QueryAnalyzerTest.shouldRejectAnArithmeticPlaceholderBesideATemporalColumn`,
  and
  `QueryAnalyzerTest.shouldRejectAnArithmeticPlaceholderBesideAnUnmappedColumn`
  cover the placeholder arithmetic types in an assignment: each of the six
  numeric types on either side of the operator, the indexed placeholder named
  after its column whose occurrence stays a bare `?`, the cast that keeps
  stating its own type, and the interval, timestamp, and unmapped columns that
  type nothing.
- `QueryAnalyzerTest.shouldAnalyzeUpsertThatUpdatesOnConflict`,
  `QueryAnalyzerTest.shouldAnalyzeReturningUpsertThatUpdatesOnConflict`,
  `QueryAnalyzerTest.shouldAnalyzeNamedUpsertThatUpdatesOnConflict`,
  `QueryAnalyzerTest.shouldAnalyzeUpsertThatDoesNothingOnConflict`,
  `QueryAnalyzerTest.shouldResolveRowTableForUpsertThatDoesNothingOnConflict`,
  `QueryAnalyzerTest.shouldRejectAConflictTargetThatIsNotColumnNames`,
  `QueryAnalyzerTest.shouldRejectExcludedConflictForm`,
  `QueryAnalyzerTest.shouldTypeAnArithmeticPlaceholderInAConflictUpdateValue`,
  `QueryAnalyzerTest.shouldRejectAnAmbiguousColumnInsideAConflictUpdateValue`,
  and `QueryAnalyzerTest.shouldRejectAnUnknownConflictColumn` cover the accepted
  conflict target, both actions, the `EXCLUDED`, placeholder, cast, and
  computed assignments, the binding order after the `VALUES` placeholders, the
  arithmetic that types a placeholder from a qualified stored-row or
  `EXCLUDED` column after the `VALUES` parameters and the ambiguity of an
  unqualified one, the returning row type, and the conflict forms and
  unknown target, assigned, and `EXCLUDED` columns that are rejected on an
  `:exec` and on a returning insert alike, and
  `PostgresIntegrationTest.shouldExecuteGeneratedUpsertsAgainstPostgres`
  executes a `DO NOTHING` and a `DO UPDATE` action, each with and without
  `RETURNING`, over a new row and then a conflicting one against
  PostgreSQL 16.
- `QueryAnalyzerTest.shouldAnalyzeUpsertWithoutAConflictTarget`,
  `QueryAnalyzerTest.shouldAnalyzeUpsertOnANamedConstraint`,
  `QueryAnalyzerTest.shouldAnalyzeAPlaceholderInAConflictTargetPredicate`,
  `QueryAnalyzerTest.shouldAnalyzeANamedPlaceholderInAConflictTargetPredicate`,
  `QueryAnalyzerTest.shouldAnalyzePlaceholdersInAConflictUpdatePredicate`,
  `QueryAnalyzerTest.shouldAnalyzeAConflictUpdatePredicateThroughTheInsertedTableAlias`,
  `QueryAnalyzerTest.shouldBindConflictPredicatesInTextualOrder`, and
  `QueryAnalyzerTest.shouldRejectAConflictPredicateColumnOutsideItsScope` cover
  the conflict forms that name no column target: a targetless `DO NOTHING`, a
  named constraint with either action, both predicates and the scope each one
  reads, their placeholder types and names, their textual binding order, and
  the ambiguous and out-of-scope predicate columns, and
  `PostgresIntegrationTest.shouldExecuteGeneratedConflictClausesAgainstPostgres`
  executes each of those forms against PostgreSQL 16, including a target
  predicate that selects a partial unique index and a `DO UPDATE ... WHERE`
  that updates once and then skips the row.
- `QueryAnalyzerTest.shouldResolveRowTableForReturningAllColumns` covers the
  returning writes that produce a complete table row.
- `PostgresIntegrationTest.shouldExecuteGeneratedWriteAgainstPostgres`,
  `PostgresIntegrationTest.shouldExecuteGeneratedInsertReturningAgainstPostgres`,
  `PostgresIntegrationTest.shouldExecuteGeneratedUpdateReturningAgainstPostgres`,
  whose no-row returning update fails its `:one` cardinality check,
  and
  `PostgresIntegrationTest.shouldExecuteGeneratedDeleteReturningAgainstPostgres`
  execute them against PostgreSQL 16.
- `PostgresIntegrationTest.shouldExecuteGeneratedNonBindingWriteValuesAgainstPostgres`
  executes `DEFAULT`, a literal, `NULL`, `now()`, and `code + 1` in an `:exec`
  insert, a returning named insert, and an `:exec` update against
  PostgreSQL 16.
- `QueryAnalyzerTest.shouldAnalyzeWriteWithoutReturningDeclaredAsBatchExec`
  covers the batch writes the analyzer accepts: a single-row, multi-row, and
  `SELECT`-sourced insert, an upsert, an update with and without `FROM`, and a
  delete with and without `USING`, each analyzing to the model `:exec` gives
  apart from its declared type.
- `JavaCodeGeneratorTest.shouldGenerateBatchExecMethodForWriteQuery`,
  `JavaCodeGeneratorTest.shouldGenerateParamsRecordWithoutComponentsForBatchQueryWithoutParameters`,
  `JavaCodeGeneratorTest.shouldRejectANullRowOfABatchQueryWithoutParametersBeforeTheExecutor`,
  `JavaCodeGeneratorTest.shouldRepeatABatchParamsComponentAtEveryBindingPosition`,
  `JavaCodeGeneratorTest.shouldWrapBatchArgumentsLikeSingleExecutionArguments`,
  `JavaCodeGeneratorTest.shouldDisambiguateABatchParamsComponentFromAnInheritedMemberName`,
  and
  `JavaCodeGeneratorTest.shouldRejectAnEnumTypeThatCollidesWithAGeneratedParamsRecord`
  cover the generated parameter record and batch method, the record without
  components and the `null` row it rejects before the executor is called, the
  repeated component, the enum, `JSONB`, interval, and array arguments, the
  component `Object` reserves, and the enum-name collision, each compiling the
  generated source.
- `JavaCodeGeneratorTest.shouldGenerateABuilderForABatchParamsRecord`,
  `JavaCodeGeneratorTest.shouldGenerateNoCompactConstructorForNullableBatchComponentsAlone`,
  `JavaCodeGeneratorTest.shouldDisambiguateAParamsComponentFromABuilderMemberName`,
  `JavaCodeGeneratorTest.shouldRejectAnEnumTypeThatCollidesWithTheBuilderOfABatchParamsRecord`,
  and
  `JavaCodeGeneratorTest.shouldAcceptAnEnumNamedBuilderBesideAParamsRecordWithoutComponents`
  cover the builder a batch record nests, its checks and the row it builds, the
  record of nullable components alone, the `build1` and `builder1` a component
  of those names takes, and the `Builder` name a generated enum is rejected
  against and the record without components that declares none.
- `PostgresIntegrationTest.shouldExecuteGeneratedBatchWritesOfThousandsOfRowsAgainstPostgres`,
  `PostgresIntegrationTest.shouldReturnTheDriverCountsOfRewrittenBatchedInsertsAgainstPostgres`,
  `PostgresIntegrationTest.shouldLeaveNoRowWhenAGeneratedBatchRowFailsAgainstPostgres`,
  `PostgresIntegrationTest.shouldExecuteNothingWhenAGeneratedBatchHoldsANullRowAgainstPostgres`,
  and
  `SpringTransactionIntegrationTest.shouldRollBackAGeneratedBatchWithTheDataSourceTransactionManager`
  execute the generated batches against PostgreSQL 16: 5,000-row insert,
  update, and delete batches with their exact counts, the counts a rewriting
  driver reports, a failing row and a `null` row that leave no row, and a batch
  rolled back with the Spring-managed transaction it ran in.

Unsupported queries and internal errors:

- `SqlcjCompilerIntegrationTest.shouldRejectUnsupportedQueryBeforeWriting`
  covers the whole located diagnostic line, and the absence of generated
  output, of each rejected input: the `VALUES`, `TABLE`, `MERGE`, `TRUNCATE`,
  `EXPLAIN`, `EXECUTE`, `CREATE TABLE`, and `SET` statements, a window and a
  concatenation projection, a computed `RETURNING` item, a
  `CROSS JOIN` with an `ON` condition and one with a `USING` list, a `NATURAL`
  join with an `ON` condition, a bare `OUTER JOIN`, a column list on a
  subquery alias, a subquery source without an alias, a recursive `WITH` clause
  read in its own first term, a data-modifying `WITH` body, a set operation as
  an insert's row source, an insert whose `SELECT` writes fewer values than its
  column list, a comma-joined and a join-joined multi-table `UPDATE`, a joined
  `DELETE`, and a bare `RETURNING *` on a joined update, while
  `QueryAnalyzerTest.shouldRejectUnsupportedAggregateProjectionForm`,
  `QueryAnalyzerTest.shouldRejectUnsupportedJoinModifier`,
  `QueryAnalyzerTest.shouldRejectUnsupportedReturningItem`,
  `QueryAnalyzerTest.shouldRejectExcludedReturningWriteForm`,
  `QueryAnalyzerTest.shouldRejectExcludedDerivedSourceForm`,
  `QueryAnalyzerTest.shouldRejectAnExcludedRecursiveForm`, and
  `QueryAnalyzerTest.shouldRejectAnInsertRowSourceOutsideTheSubset` cover the
  projection, join, derived-source, recursive, and write rejections per form,
  including the modifiers that keep the general join rejection, and
  `QueryAnalyzerTest.shouldAnalyzeParenthesizedSelectAsTheQueryItEncloses`,
  `QueryAnalyzerTest.shouldAnalyzeInsertWhoseValuesRowIsParenthesized`, and
  `QueryAnalyzerTest.shouldAnalyzeParenthesizedValuesRowsAtAnyDepth` cover
  the doubly parenthesized read that analyzes like the query it encloses and
  the parenthesized `VALUES` rows that analyze like the rows they write.
- `SqlcjCompilerIntegrationTest.shouldReportAnUnexpectedSchemaFailureAsAnInternalError`,
  `SqlcjCompilerIntegrationTest.shouldReportAnUnexpectedAnalysisFailureAsAnInternalError`,
  `SqlcjCompilerIntegrationTest.shouldReportAnUnexpectedGenerationFailureAsAnInternalError`,
  and
  `SqlcjCompilerIntegrationTest.shouldReportAnUnexpectedSharedGenerationFailureAsAnInternalError`
  inject an unexpected failure into the schema, analysis, repository
  generation, and shared row-record steps and cover the exact internal-error
  line of each, that it carries neither the failure's message nor its class,
  including a blank-message unsupported-operation failure and a
  `NumberFormatException`, and that no file is written.
- `SqlcjCompilerIntegrationTest.shouldReportEveryRejectedQueryOfOneSourceInHeaderOrder`
  covers two rejected queries of one source with a rejected header between
  them, in header order,
  `SqlcjCompilerIntegrationTest.shouldReportTheRejectedQueriesOfEveryEntry`
  covers the rejected queries of two entries in configuration order beside
  untouched earlier output,
  `SqlcjCompilerIntegrationTest.shouldNotReportAGenerationCollisionWhileAQueryIsRejected`
  covers the repeated repository method that is not reported while a query is
  rejected, and
  `SqlcjCompilerIntegrationTest.shouldReportAnUnexpectedAnalysisFailureBesideARejectedQuery`
  covers an unforeseen failure of one query reported as that query's rejection
  beside another rejected query, in header order.
- `GenerateCommandTest.shouldReportEveryRejectedQueryOfOneSource` and
  `GenerateCommandTest.shouldReportTheRejectedQueriesOfBothEntries` run the CLI
  and cover one located line of standard error per rejected query, their order,
  status `1`, and the absent output directory.

Parameters:

- `QueryAnalyzerTest.shouldResolveBindingIndexesInTextualOrder`,
  `QueryAnalyzerTest.shouldRetainOneParameterForRepeatedIndex`,
  `QueryAnalyzerTest.shouldRejectRepeatedIndexWithConflictingType`,
  `QueryAnalyzerTest.shouldRejectGappedParameterIndexes`,
  `QueryAnalyzerTest.shouldRejectZeroParameterIndex`,
  `QueryAnalyzerTest.shouldRejectPlaceholderInUnsupportedLocation`,
  `QueryAnalyzerTest.shouldRejectAnonymousParameter`, and
  `QueryAnalyzerTest.shouldKeepPlaceholderTextThatIsNotAParameter` cover
  ordering, repetition, and rejection.
- `QueryAnalyzerTest.shouldRejectAnUntypedPlaceholder`,
  `QueryAnalyzerTest.shouldRejectAnUntypedPlaceholderOfAConcatenatedPattern`,
  `QueryAnalyzerTest.shouldRejectTheFirstUntypedPlaceholderOfAQuery`,
  `SqlParserTest.shouldReportTheEnclosingExpressionOfAPlaceholder`,
  `SqlParserTest.shouldReportTheClauseOfAPlaceholderThatStandsAlone`, and
  `SqlcjCompilerIntegrationTest.shouldRejectUntypedPlaceholderBeforeWriting`
  cover the untyped-placeholder diagnostic, in both placeholder forms, with the
  enclosing expression and the clause keyword it names, the first occurrence it
  reports, and the whole located line of a compiled source.
- `SqlParserTest.shouldCompileNamedParametersByFirstOccurrence`,
  `SqlParserTest.shouldCompileNamesThatDifferInCaseAsDistinctParameters`,
  `SqlParserTest.shouldReportBothPlaceholderFormsOfOneSource`,
  `SqlParserTest.shouldNotCompileUnsupportedNamedPlaceholderForms`,
  `SqlParserTest.shouldPreserveNamedPlaceholderTextThatIsNotAParameter`,
  `SqlParameterCompilerTest.shouldReplaceReportedNamedParameterSpans`,
  `SqlParameterCompilerTest.shouldIgnoreNameSeparatedFromItsColon`, and
  `SqlParameterCompilerTest.shouldRejectNamedSpanThatDoesNotHoldTheParameterImage`
  cover the compiled named form, its numbering, and its span guards.
- `QueryAnalyzerTest.shouldResolveNamedParameter`,
  `QueryAnalyzerTest.shouldNumberNamedParametersByFirstOccurrence`,
  `QueryAnalyzerTest.shouldResolveNamedParametersOfUpdate`,
  `QueryAnalyzerTest.shouldResolveNamedParametersOfInsert`,
  `QueryAnalyzerTest.shouldResolveNamedParametersInInList`,
  `QueryAnalyzerTest.shouldResolveNamedLikePatternParameter`,
  `QueryAnalyzerTest.shouldResolveNamedParametersSpelledLikeKeywords`,
  `QueryAnalyzerTest.shouldRejectMixedPlaceholderForms`,
  `QueryAnalyzerTest.shouldRejectUnsupportedNamedPlaceholderForm`,
  `QueryAnalyzerTest.shouldRejectNamedPlaceholderInUnanalyzedLocation`, and
  `QueryAnalyzerTest.shouldRejectNamedPlaceholderWithConflictingTypes` cover the
  analyzed named locations, the generated parameter names, and the named
  rejections.
- `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedQueryWithNamedPlaceholders`
  and
  `PostgresIntegrationTest.shouldExecuteGeneratedNamedPlaceholdersAgainstPostgres`
  compile and execute a named query that repeats a name and orders its
  parameters by first occurrence.
- `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedQueryWithOutOfOrderPlaceholders`,
  `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedQueryWithRepeatedPlaceholder`,
  `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedUpdateWithOutOfOrderPlaceholders`,
  and
  `SqlcjCompilerIntegrationTest.shouldExecuteGeneratedQueryWithProtectedPlaceholderText`
  execute the compiled binding order.
- `QueryAnalyzerTest.shouldResolveNamedCastParameterOfOptionalFilter`,
  `QueryAnalyzerTest.shouldResolveNamedCastParameterInsideComputedLikePattern`,
  `QueryAnalyzerTest.shouldResolveNamedCastParameterInsideUpdateAssignment`,
  `QueryAnalyzerTest.shouldResolveCastKeywordParameterNamedAfterItsComparedColumn`,
  `QueryAnalyzerTest.shouldNameCastParameterAfterItsColumn`,
  `QueryAnalyzerTest.shouldNameCastPatternAfterItsPlaceholderInAnUntypedPatternShape`,
  `QueryAnalyzerTest.shouldNameNamedCastPatternAfterItsPlaceholder`,
  `QueryAnalyzerTest.shouldResolveEnumCastParameter`,
  `QueryAnalyzerTest.shouldResolveArrayCastParameterNamedAfterItsPlaceholder`,
  `QueryAnalyzerTest.shouldResolveBlankPaddedCastParameter`,
  `QueryAnalyzerTest.shouldNameIndexedCastParameterAfterItsIndex`, and
  `QueryAnalyzerTest.shouldResolveCastParametersOfInsertValues` cover the cast
  types, the analyzed cast locations, and the name a cast placeholder takes,
  while `QueryAnalyzerTest.shouldRejectUnsupportedCastType`,
  `QueryAnalyzerTest.shouldRejectCastOccurrenceWithConflictingType`, and the
  cast rows of
  `QueryAnalyzerTest.shouldRejectUnsupportedNamedPlaceholderForm` cover the
  cast rejections.
- `SqlParameterCompilerTest.shouldReportNamedParametersThatAreCastOperands` and
  `SqlParameterCompilerTest.shouldNotReportCompiledNamedParameterThatIsACastOperand`
  cover the cast operand the parser reports without a parse-tree node of its
  own.
- `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForCastPlaceholders`
  compiles a repository whose cast and uncast placeholders of one column
  generate two disambiguated parameters, and
  `PostgresIntegrationTest.shouldExecuteGeneratedCastTypedOptionalFilterAgainstPostgres`
  executes a named cast-typed optional filter against PostgreSQL 16 with a null
  and a non-null argument.
- `QueryAnalyzerTest.shouldTypeTheUncastOccurrenceOfAComputedSearchPattern`,
  `QueryAnalyzerTest.shouldTypeAnUncastNullTestFromTheOccurrenceAfterIt`,
  `QueryAnalyzerTest.shouldTypeAnUncastNullTestFromTheOccurrenceBeforeIt`,
  `QueryAnalyzerTest.shouldTypeARepeatedIndexFromTheOccurrenceItsColumnTypes`,
  `QueryAnalyzerTest.shouldTypeAnUncastEnumOccurrenceFromItsComparedColumn`,
  `QueryAnalyzerTest.shouldTypeAnUncastListOccurrenceFromItsComparedColumn`,
  `QueryAnalyzerTest.shouldTypeUncastOccurrencesOfACastTypedAndAClauseTypedParameter`,
  `QueryAnalyzerTest.shouldTypeAnUncastOccurrenceOfANestedQueryFromAnOuterOccurrence`,
  and
  `QueryAnalyzerTest.shouldKeepTheCompiledSqlOfAQueryWhoseEveryOccurrenceIsTyped`
  cover the parameter and the executable SQL of an occurrence typed from another
  occurrence: the computed search pattern, the uncast null test before and
  after the occurrence that types it, the repeated `$1` named after its typing
  column, the enum and array type names, a cast-typed and a clause-typed
  parameter in one query, a nested occurrence typed from an outer one, and the
  unchanged SQL of a query whose every occurrence a clause or a cast types.
  `QueryAnalyzerTest.shouldRejectTheFirstOccurrenceOfAParameterNoOccurrenceTypes`
  and
  `QueryAnalyzerTest.shouldRejectAProjectedPlaceholderTypedByAnotherOccurrence`
  cover the kept rejections of a parameter no occurrence types and of a
  projected placeholder,
  `SqlParameterCompilerTest.shouldReportTheOffsetOfEachCompiledMarker` covers
  the compiled `?` offsets the type is written at, and
  `PostgresIntegrationTest.shouldExecuteGeneratedCriteriaFiltersTypedByAnotherOccurrenceAgainstPostgres`
  executes a computed search pattern, an uncast null test, and an uncast list
  criterion against PostgreSQL 16, each with a null argument and with a value.
- `QueryAnalyzerTest.shouldRejectASubscriptedProjection`,
  `QueryAnalyzerTest.shouldAnalyzeACastSubscriptedProjection`,
  `QueryAnalyzerTest.shouldRejectASubscriptedReturningItem`,
  `QueryAnalyzerTest.shouldRejectAnUncastPlaceholderBesideASubscriptedColumn`,
  `QueryAnalyzerTest.shouldNameACastPlaceholderBesideASubscriptedColumnAfterItself`,
  `QueryAnalyzerTest.shouldNameACastPlaceholderOfASubscriptedWriteTargetAfterItself`,
  `QueryAnalyzerTest.shouldRejectAnUnknownSubscriptedWriteTarget`, and
  `QueryAnalyzerTest.shouldAnalyzeALiteralAssignedToASubscriptedColumn` cover a
  subscripted and a sliced reference in qualified and unqualified spellings:
  the projection and `RETURNING` rejections, each naming the cast that states
  the type, the cast projection that states it,
  the untyped-placeholder diagnostic in each typing location, the name a
  cast placeholder keeps beside one, the write target whose array column must
  exist, and the non-binding value assigned to one, and
  `PostgresIntegrationTest.shouldReadAndFilterASubscriptedArrayElement` executes
  a cast subscript projection and a cast subscript filter against PostgreSQL 16
  as one `String` component and one `String` method parameter.
- `SqlParserTest.shouldCompileParameterGroupPlaceholders`,
  `SqlParserTest.shouldNotCompileADeeperChainAsAParameterGroup`,
  `SqlParserTest.shouldCompileAGroupFieldAndAPlainNameAsDistinctParameters`,
  `SqlParameterCompilerTest.shouldReplaceReportedParameterGroupSpans`,
  `SqlParameterCompilerTest.shouldIgnoreParameterGroupFieldSeparatedFromItsSeparator`,
  and `SqlParameterCompilerTest.shouldIgnoreADeeperChainAsAParameterGroup`
  cover the compiled `:<group>.<field>` form, its cast and its repetition, the
  four tokens it replaces, and the deeper chain and the spaced form it does not
  compile.
- `QueryAnalyzerTest.shouldResolveParameterGroupPlaceholders`,
  `QueryAnalyzerTest.shouldResolveAGroupFieldAndAPlainNameAsDistinctParameters`,
  and `QueryAnalyzerTest.shouldRejectAParameterGroupInABatchQuery` cover the
  analyzed group parameter with its type, its nullness, and its binding order,
  the group field beside a plain name of the same spelling, and the
  `:batchexec` rejection.
- `SqlcjCompilerIntegrationTest.shouldCompileQueriesThatShareOneParameterGroup`,
  `SqlcjCompilerIntegrationTest.shouldRejectQueriesThatGiveOneParameterGroupDifferentFields`,
  and
  `SqlcjCompilerIntegrationTest.shouldRejectQueriesThatGiveOneParameterGroupFieldAnotherTypeOrNullness`
  cover the one record two queries of a repository share and the located
  conflict diagnostics of differing fields, types, and nullness.
- `JavaNamesTest.shouldNameOneRecordPerParameterGroup`,
  `JavaNamesTest.shouldResolveGroupComponentNamesReservedByItsBuilder`,
  `JavaNamesTest.shouldOrderMethodParametersByFirstOccurrence`,
  `JavaNamesTest.shouldRejectGroupRecordEqualIgnoringCaseToAnotherRepositoryType`,
  `JavaNamesTest.shouldRejectTwoGroupRecordsEqualIgnoringCase`,
  `JavaNamesTest.shouldRejectGroupRecordEqualIgnoringCaseToABatchParameterRecord`,
  and `JavaNamesTest.shouldRejectGroupRecordEqualIgnoringCaseToARowRecord`
  cover the record and component names of a group, the `build1` and `builder1`
  its builder reserves, the method parameters ordered by first occurrence with
  a group at its first field, and the rejected group names.
- `JavaCodeGeneratorTest.shouldGenerateOneRecordPerParameterGroupSharedByItsQueries`,
  `JavaCodeGeneratorTest.shouldFailWhenANonNullFieldOfAGroupRecordIsNotSet`,
  `JavaCodeGeneratorTest.shouldBindGroupFieldsThroughTheirOwnWrappers`, and
  `JavaCodeGeneratorTest.shouldRejectAnEnumTypeThatCollidesWithTheBuilderOfAGroupRecord`
  cover the generated record with its builder and its null checks, the message
  a missing non-null field raises, the wrappers a group field binds through,
  and the enum rejected against a group record's `Builder`, with the generated
  sources compiled, and
  `PostgresIntegrationTest.shouldExecuteGeneratedParameterGroupsAgainstPostgres`
  executes two queries that share a `page` group, one of them taking a
  `criteria` group of optional filters, against PostgreSQL 16, and fails a
  record built without one of its non-null fields.

One record for a query's parameters:

- `QueryAnalyzerTest.shouldRejectAParameterGroupInAQueryWithTheParameterRecordOption`,
  `QueryAnalyzerTest.shouldRejectTheParameterRecordOptionOnAQueryWithoutParameters`,
  and `QueryAnalyzerTest.shouldCarryTheParameterRecordOptionOfTheQuery` cover
  the group and the no-parameter rejections and the analyzed model that carries
  the option beside the parameters it analyzes without it.
- `SqlcjCompilerIntegrationTest.shouldCompileAQueryThatTakesItsParametersAsOneRecord`
  and
  `SqlcjCompilerIntegrationTest.shouldReportTheLocatedDiagnosticsOfTheParameterRecordOption`
  cover one query compiled end to end from its header to its generated record,
  builder, and method, and the located diagnostics of an unknown option and of
  the two rejections analysis reports, with nothing written.
- `JavaNamesTest.shouldNameOneParameterRecordForAQueryWithTheParameterRecordOption`,
  `JavaNamesTest.shouldResolveParameterRecordComponentNamesReservedByItsBuilder`,
  and `JavaNamesTest.shouldRejectGroupRecordEqualIgnoringCaseToAnOptionParameterRecord`
  cover the one `params` method parameter and the components the query's
  parameters name, the `build1` and `builder1` a batch record and the option's
  record both reserve, and the group record rejected against the option's.
- `JavaCodeGeneratorTest.shouldGenerateOneParameterRecordForAQueryWithTheParameterRecordOption`
  and `JavaCodeGeneratorTest.shouldRepeatAParameterRecordComponentAtEveryBindingPosition`
  cover the generated record with its builder and its checks, the method's
  `params` parameter, its null check and the message it raises, the components
  it binds, and the repeated placeholder read at each of its positions, each
  compiling the generated source.
- `GeneratedSourceCheckTest.shouldReportNoFindingOnTheEveryTypeFixtureTree`
  compiles one option query whose components cover an enum, an `INTERVAL`, an
  array, and a `BYTEA` of each nullness under NullAway in JSpecify mode with no
  finding, and
  `PostgresIntegrationTest.shouldExecuteGeneratedParameterRecordsAgainstPostgres`
  executes a wide `$N` insert and a `:name` update, each with the option, and a
  batch row built through its builder beside one built through its constructor
  against PostgreSQL 16, and fails a record built without one of its non-null
  components.

Parameter nullness:

- `SqlParameterCompilerTest.shouldReportTheNullTestedPositionsOfAPlaceholder`,
  `SqlParameterCompilerTest.shouldReportOnlyTheTestedValueItselfAsNullTested`,
  and `SqlParameterCompilerTest.shouldReportANullTestAtEveryNestingDepth` cover
  the null-testing positions the SQL layer reports: both spellings of
  `IS [NOT] NULL`, both sides of `IS [NOT] DISTINCT FROM`, an argument of an
  unqualified `COALESCE` or `NULLIF`, the cast chain and the parentheses that
  keep the tested value, the computed and the compared positions that are no
  test, and a test inside an `OR` guard, a subquery, and a write.
- `QueryAnalyzerTest.shouldMakeANullTestedParameterNullable`,
  `QueryAnalyzerTest.shouldKeepAParameterThatIsOnlyReadNonNull`,
  `QueryAnalyzerTest.shouldMakeAValueOfANullableTargetColumnNullable`,
  `QueryAnalyzerTest.shouldKeepAnInsertSelectItemNonNull`, and
  `QueryAnalyzerTest.shouldMakeARepeatedParameterNullableWhenAnyOccurrenceIs`
  cover the analyzed rule: each tested position, each read position, the
  nullable and `NOT NULL` write targets of `INSERT ... VALUES`,
  `UPDATE ... SET`, and `ON CONFLICT DO UPDATE SET`, the item of an insert's
  `SELECT`, and the merge of one parameter's occurrences.
- `JavaCodeGeneratorTest.shouldCheckEveryNonNullParameterOfAQueryMethod`,
  `JavaCodeGeneratorTest.shouldCheckEveryNonNullParameterOfAnExecMethod`,
  `JavaCodeGeneratorTest.shouldCheckNothingWhenNoParameterIsNonNull`,
  `JavaCodeGeneratorTest.shouldWrapANullCheckThatPassesTheLimit`,
  `JavaCodeGeneratorTest.shouldCheckEveryNonNullComponentOfABatchParamsRecord`,
  `JavaCodeGeneratorTest.shouldGenerateNoCompactConstructorForNullableBatchComponentsAlone`,
  `JavaCodeGeneratorTest.shouldCheckNothingInTheMethodOfAnUnsupportedQueryType`,
  `JavaCodeGeneratorTest.shouldBindANonNullEnumAndIntervalArgumentWithoutANullTest`,
  and `JavaCodeGeneratorTest.shouldStateTheElementTypeOfABoundArgumentList`
  cover the generated annotations, the checks and their order, their wrapped
  form, the parameter record's compact constructor and its absence, the
  unsupported query type that checks nothing, the enum and `INTERVAL` arguments
  of a non-null parameter, and the stated element type of a bound-argument
  list.
- `SqlcjCompilerIntegrationTest.shouldStateParameterNullnessFromItsUseInTheClassFiles`
  reads every rule back from compiled generated code — each tested position,
  the cast and the uncast guard, the nullable, `NOT NULL`, and
  `NOT NULL DEFAULT` write targets of an insert, an update, and an upsert, an
  item of an insert's `SELECT`, the `LIMIT` and `OFFSET` values, the `= ANY`
  list and its nullable elements, and the batch record's components — and
  asserts the message of the `NullPointerException` a `null` raises in a
  generated method and in a parameter record, with an executor that fails if it
  is called, while
  `SqlcjCompilerIntegrationTest.shouldStateTheNullnessOfTheGeneratedApiInTheClassFiles`
  covers the other nullness the class files carry.
- `GeneratedSourceCheckTest.shouldReportNoFindingOnTheEveryTypeFixtureTree`
  compiles a fixture whose parameters are an enum and an `INTERVAL` of each
  nullness, bound by one read and by one `:batchexec`, under NullAway in
  JSpecify mode with no finding, and
  `PostgresIntegrationTest.shouldExecuteGeneratedListPredicateAgainstPostgres`,
  `PostgresIntegrationTest.shouldRoundTripEnumValues`, and
  `PostgresIntegrationTest.shouldRoundTripJsonValues` execute a non-null list
  and a non-null compared value against PostgreSQL 16 and assert the message a
  `null` raises instead.

Criteria queries:

- `QueryAnalyzerTest.shouldTypeTheUncastOccurrenceOfAComputedSearchPattern`,
  `QueryAnalyzerTest.shouldTypeAnUncastNullTestFromTheOccurrenceAfterIt`,
  `QueryAnalyzerTest.shouldTypeAnUncastEnumOccurrenceFromItsComparedColumn`, and
  `QueryAnalyzerTest.shouldTypeAnUncastListOccurrenceFromItsComparedColumn`,
  which the parameters group above lists, cover the parameter and the executable
  SQL of the guarded forms: `(?::text IS NULL OR name ILIKE '%' || ?::text ||
  '%')`, `(?::varchar IS NULL OR name = ?)`,
  `(?::stage_setting IS NULL OR setting = ?)`, and
  `(?::int8[] IS NULL OR id = ANY(?))`.
- `PostgresIntegrationTest.shouldExecuteGeneratedCriteriaFiltersTypedByAnotherOccurrenceAgainstPostgres`
  executes a search criterion, an equality criterion, and a list criterion
  against PostgreSQL 16, each with a `null` argument and with a value.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedCriteriaSearch`
  executes the `SearchTasks` and `CountSearchedTasks` of this section against
  PostgreSQL 16 through the generated repository, as the reference service group
  below states.
- No sqlcj test asserts a query plan: [Query planning](#query-planning)
  describes PostgreSQL 16 and pgjdbc 42.7.14 behavior rather than generated or
  runtime behavior of sqlcj.

Generated Java:

- `JavaNamesTest` covers the camel-case naming rules, the acronym, quoted-name,
  keyword, and digit-initial cases, the disambiguation suffixes, and the
  rejection of a SQL name without a letter or digit.
- `JavaCodeGeneratorTest` covers the generated repository, its single executor
  field and constructor, the nested result records and row mappers, method
  signatures, and compilation of the generated source.
- `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaFiles` and
  `SqlcjCompilerIntegrationTest.shouldGenerateCompilableJavaForReturningWrites`
  compile the generated output of the supported query shapes.
- `JavaCodeGeneratorTest.shouldReturnTheValueOfOneNonNullColumn`,
  `JavaCodeGeneratorTest.shouldReturnAnOptionalValueOfOneNonNullColumn`,
  `JavaCodeGeneratorTest.shouldReturnAListOfValuesOfOneNonNullColumn`,
  `JavaCodeGeneratorTest.shouldReturnTheValueOfOneNonNullReturnedColumn`,
  `JavaCodeGeneratorTest.shouldReturnTheValueOfOneNonNullEnumColumn`, and
  `JavaCodeGeneratorTest.shouldReturnTheValueOfOneNonNullArrayColumn` cover the
  value result of a single non-null column: its return type, its one-column row
  mapper, the absence of a result record, and compilation, for a read, an
  `:optional` read, a `:many` read, a `RETURNING` write, an enum column, and an
  array column.
- `JavaCodeGeneratorTest.shouldReadEveryNonNullColumnThroughNotNullColumn`
  pins both forms of every read a result mapper writes: a column the model
  states non-null read through `NotNullColumn` and a nullable
  column keeping the read it had, character for character, in the generated
  text, and
  `GeneratedSourceCheckTest.shouldReportNoFindingOnTheReferenceServiceTree`
  and
  `GeneratedSourceCheckTest.shouldReportNoFindingOnTheEveryTypeFixtureTree`
  compile the reference service's generated tree and the fixture tree that
  reads every mapped type, scalar and array, nullable and `NOT NULL`, through
  every result shape, and binds an enum and an `INTERVAL` parameter of each
  nullness, with `javac -Xlint:all -Werror` and NullAway in JSpecify
  mode at error level, with no finding, while
  `GeneratedSourceCheckTest.shouldReportANullnessErrorOnABrokenSource` is the
  negative control that reports one on a `@NullMarked` source returning `null`
  from a non-null method.
- `JavaCodeGeneratorTest.shouldKeepTheResultRecordOfOneNullableColumn`,
  `JavaCodeGeneratorTest.shouldKeepTheResultRecordOfOneEmbeddedRowComponent`,
  `JavaCodeGeneratorTest.shouldKeepTheSharedRowOfAOneColumnTable`, and
  `JavaCodeGeneratorTest.shouldKeepTheResultRecordOfTwoNonNullColumns` cover the
  results that keep their shape.
- `PostgresIntegrationTest.shouldExecuteGeneratedScalarCountAgainstPostgres`,
  `PostgresIntegrationTest.shouldExecuteGeneratedInsertReturningAgainstPostgres`,
  and
  `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedCriteriaSearch`
  execute a value result against PostgreSQL 16: a `COUNT` read, a
  `RETURNING` serial key, and the criteria search's matching count.
- `JavaCodeGeneratorTest.shouldShareOneRowRecordAcrossFullRowQueriesOfOneTable`,
  `JavaCodeGeneratorTest.shouldGenerateOneRowRecordPerRowTable`,
  `JavaCodeGeneratorTest.shouldDisambiguateRowMapperFromQueryRowMapper`, and
  `JavaCodeGeneratorTest.shouldRejectRowTypesThatAreEqualIgnoringCase` cover the
  shared row records, their mapper fields, and their collision.
- `SqlcjCompilerIntegrationTest.shouldGenerateOneSharedRowRecordForTwoEntries`,
  `SqlcjCompilerIntegrationTest.shouldDeleteTheStaleRowRecordOfARemovedFullRowQuery`,
  `SqlcjCompilerIntegrationTest.shouldReportTwoEntriesThatDefineOneRowDifferently`,
  and
  `SqlcjCompilerIntegrationTest.shouldReportRowRecordsOfTwoEntriesThatAreEqualIgnoringCase`
  cover the one top-level row record two entries share, its manifest entry and
  stale deletion, and the two cross-entry diagnostics.
- `PostgresIntegrationTest.shouldExecuteGeneratedFullRowQueriesIntoOneSharedRowTypeAgainstPostgres`
  executes a returning write, a full-row read, and a qualified full-row list of
  one table into one row type against PostgreSQL 16.
- `JavaCodeGeneratorTest.shouldBindAndReadArrayColumnsPerElementType`,
  `JavaCodeGeneratorTest.shouldBindEnumArrayLabelsAndReadEnumArrayColumnsByLabel`,
  and `JavaCodeGeneratorTest.shouldImportListForAnArrayRowComponent` cover the
  generated `List` type, the `SqlArray` argument and read, and the row record's
  `java.util.List` import, and
  `PostgresIntegrationTest.shouldRoundTripArrayValues` executes them against
  PostgreSQL 16.

Reference service:

- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedMilestoneQueryShapes`
  executes the reference service's dynamic sort in both of its modes and a cast
  page with an offset, its `EXISTS` and `IN (SELECT ...)` membership checks and
  its scalar subquery, its composite-key join and the filtered left join that
  names only a live assignee, its untargeted `ON CONFLICT DO NOTHING`, its
  `ON CONFLICT ON CONSTRAINT ... DO UPDATE ... WHERE` that skips an unchanged
  role, its conflict-target predicate over a partial unique index, and the
  aliased `RETURNING` of an optimistic update, against PostgreSQL 16 through the
  generated repository.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedNestedQueriesAndMultiRowWrites`
  executes the reference service's `NOT EXISTS` check, its CTE report joined to
  `projects`, its aliased subquery source with a `LIMIT` placeholder, its
  two-row insert sharing one placeholder, its
  `INSERT ... SELECT ... unnest(:userIds::bigint[]) ON CONFLICT DO NOTHING`,
  its `INSERT ... SELECT` from a table, its `UPDATE ... FROM` returning the
  shared task row, and its `DELETE ... USING`, against PostgreSQL 16 through
  the generated repository.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedResultShapes`
  executes the reference service's `SELECT p.*, COUNT(t.id) AS open_tasks`
  grouped by `p.id`, which reads a `ProjectsRow p` beside an uncast `Long
  openTasks`, its `SELECT t.*, MAX(c.created_at) AS last_comment_at` grouped by
  `t.id`, which reads a `TasksRow t` beside an uncast, nullable
  `OffsetDateTime lastCommentAt`, its inner-joined `SELECT t.*, p.*`, which
  reads two non-null embedded rows, and its left-joined `SELECT t.*, p.*`,
  whose `TasksRow t` is `null` for a project without tasks, against
  PostgreSQL 16 through the generated repository.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedJoinKindQueries`
  executes the seven join entries the reference service's query catalogue
  gained — its `RIGHT JOIN` and `FULL JOIN` of projects and tasks, each of
  which reads a `null` title for a project without tasks, its `CROSS JOIN` of
  organizations and projects, which returns every pair, its comma-separated
  list of tasks and projects, which returns the joined rows alone, its
  `JOIN memberships USING (organization_id)`, which reads the merged
  organization id of its own member, its `NATURAL JOIN` of tasks and a
  projects subquery, which merges the project id, and its
  `JOIN LATERAL`, whose body reads the latest task of the project it is
  correlated to and returns no row for a project without tasks — against
  PostgreSQL 16 through the generated repository.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedReferenceServiceTypes`
  executes the reference service's `CreateUser` and `ClaimHandle`, which bind
  the `email_address` domain and the `citext` handle without a cast, its
  `GetUserByEmail` and `GetUserByHandle`, which match either column in any
  case and read back the stored spelling, its `RecordLogin`, which writes an
  `inet` address, and its `SetRetentionPeriod` and `GetRetentionPeriod`, which
  write and read an interval of months, days, and a time part and then clear
  it to `null`, against PostgreSQL 16 through the generated repository.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedBatchWrites`
  executes the reference service's `RecordAuditEntries`, whose two rows are
  inserted into the partitioned `audit_log` and read back through
  `ListAudit2026` with their `JSONB` detail, their `uuid` request id, and the
  `null` actor of the second row, and its `MoveTasks`, whose middle row repeats
  the version its first row already advanced and so reports 0 between two rows
  reporting 1, leaving both tasks moved at version 2, against PostgreSQL 16
  through the generated repository.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedCriteriaSearch`
  executes the reference service's `SearchTasks` with no criterion, which reads
  every task of its project in id order, with its title search, which matches
  its pattern in any case, its status list, its assignee, and its priority
  bound each bound alone, and with several of them combined, in both of its
  sort orders and over one page, which skips its offset, and its
  `CountSearchedTasks`, which counts the matches of every one of those criteria
  sets, including while the search reads one page, against PostgreSQL 16
  through the generated repository.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedQueriesWithoutFromAndArithmeticUpdate`
  executes the reference service's `NextAuditId` and `TryLockProject`, which
  select `nextval('audit_log_id_seq')::bigint` and
  `pg_try_advisory_xact_lock(:projectId::bigint)::boolean` without a `FROM`
  clause and each read their one cast column as a record, the advisory lock
  taken, refused while another transaction holds it, and free again once that
  transaction ends, its `IsEmailRegistered`, whose aliased `EXISTS` is its one
  non-null column and so returns `Boolean` for a live, a differently cased, an
  unknown, and a soft-deleted address, and its `DeprioritizeTask`, whose
  `priority + :steps` is typed from the `smallint` column it stands beside in
  both the `SET` value and the `WHERE` bound and so raises a priority and
  skips the step the check constraint would exceed, against PostgreSQL 16
  through the generated repository.
- `ReferenceServiceIntegrationTest.shouldRejectEachUnsupportedCatalogueQuery`
  covers the whole located diagnostic line, and the absence of generated
  output, of every entry of the reference service's unsupported query
  catalogue: a data-modifying CTE, the uncast `:email` of
  `lower(email::text) = :email`, which no catalogue position types, a
  placeholder beside a subscripted column, an `unnest(:ids::bigint[])`
  function source, and a `SELECT *` over `organizations`, whose
  `billing_address` column no Java type maps, and
  `ReferenceServiceIntegrationTest.shouldCatalogueExactlyTheUnsupportedQueryFiles`
  covers that the catalogue directory holds exactly those queries.
- `QueryAnalyzerTest.shouldResolveAViewSource`,
  `shouldResolveAMaterializedViewSource`, `shouldReadALeftJoinedViewAsNullable`,
  `shouldReadAViewSourceOfAWrite`, `shouldResolveOneNonNullViewColumn`,
  `shouldExpandAWildcardOfAViewWithoutAColumnAddedLater`,
  `shouldRenameTheColumnsAViewListsAfterItsName`,
  `shouldResolveACommonTableExpressionBeforeAViewOfItsName`, and
  `shouldResolveAModeledTableBeforeAViewOfItsName` cover a view and a
  materialized view read in every source position, qualified and aliased, the
  nullability of a left-joined view, the flattened wildcard of a view without
  the column a later statement added, the renaming column list, a view over a
  view, the one non-null column of a view, and the resolution order of a
  `WITH` clause, a table, and a view of one name;
  `shouldRejectAWriteIntoAView` and `shouldRejectAViewSqlcjCannotAnalyze`
  cover the two view diagnostics; and
  `shouldReadAParenthesizedJoinThatOpensAFromList`,
  `shouldReadAParenthesizedJoinOfAUsingClause`, and
  `shouldRejectAParenthesizedJoinElsewhere` cover the parenthesized join group
  and the positions that keep rejecting one.
- `SqlcjCompilerIntegrationTest.shouldReadAViewOfTheMigrationHistory`,
  `shouldRejectAWriteIntoAViewOfTheMigrationHistory`, and
  `shouldRejectAQueryOnAViewItCannotAnalyze` cover a view of a migration
  history read through the generated repository, without the column a later
  migration added, and the located diagnostic line of each view rejection.
- `ReferenceServiceIntegrationTest.shouldExecuteTheGeneratedViewQueries`
  executes the reference service's `ListUnfinishedTasks`, which reads the view
  the history dropped and recreated with its `priority` column and leaves out
  the done task, and its `ListProjectTaskCounts`, which reads the refreshed
  materialized view and counts `0` for a project with no task, against
  PostgreSQL 16 through the generated repository, and
  `shouldGenerateIdenticalRepositoriesFromHistorySnapshotAndDump` covers that
  the history, the hand-written snapshot, and the `pg_dump` snapshot, which
  writes the materialized view's join in parentheses, generate one
  byte-identical tree with both view queries in the catalogue.
- `ViewSourcesIntegrationTest` covers a sqlcj-owned history of views alone: a
  `SELECT *` view created before a column was added to its table, a view with a
  column list, a view `CREATE OR REPLACE` appended a column to, a view dropped
  and recreated with a new definition, a view over a view, and a materialized
  view created `WITH NO DATA` and refreshed. Its
  `shouldGenerateIdenticalRepositoriesFromHistoryAndDump` covers that the
  history and its `pg_dump --schema-only` snapshot generate one byte-identical
  tree that compiles, and `shouldExecuteTheGeneratedViewQueries` covers every
  one of those views read against PostgreSQL 16 through the generated
  repository.
