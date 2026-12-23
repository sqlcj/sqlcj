# PostgreSQL

sqlcj is a PostgreSQL compiler. It reads a schema snapshot you give it, analyzes
your queries against that snapshot, and writes Java that runs on the
application's own PostgreSQL JDBC driver. It never connects to a database, runs
a migration, or compares the snapshot with a live server: keeping the two in
step is the application's job.

Behavior is verified against PostgreSQL 16 and the PostgreSQL JDBC driver
42.7.14.

- [Column types](#column-types)
- [Schema input](#schema-input)
- [What is unsupported](#what-is-unsupported)

## Column types

A declared type is matched case-insensitively, after parenthesized type
arguments are removed and remaining whitespace is collapsed to single spaces. A
declared length, precision, or scale is therefore accepted and ignored, so
`VARCHAR(255)`, `DECIMAL(10, 2)`, and `timestamp(3) with time zone` map exactly
as their unparameterized spellings do. `FLOAT(p)` is the one exception, because
PostgreSQL lets its precision select the type.

| Accepted SQL spellings | Java type | Notes |
| --- | --- | --- |
| `INTEGER`, `INT`, `INT4`, `SERIAL`, `SERIAL4` | `Integer` | A serial column is modeled non-null. |
| `BIGINT`, `INT8`, `BIGSERIAL`, `SERIAL8` | `Long` | A serial column is modeled non-null. |
| `SMALLINT`, `INT2`, `SMALLSERIAL`, `SERIAL2` | `Short` | A serial column is modeled non-null. |
| `BOOLEAN`, `BOOL` | `Boolean` | |
| `VARCHAR`, `CHARACTER VARYING` | `String` | |
| `CHAR`, `CHARACTER` | `String` | PostgreSQL blank-pads a stored value to the declared length, so `ab` written into a `CHAR(3)` column reads back as `ab `. |
| `TEXT` | `String` | |
| `DATE` | `java.time.LocalDate` | |
| `TIME`, `TIME WITHOUT TIME ZONE` | `java.time.LocalTime` | |
| `TIMESTAMP`, `TIMESTAMP WITHOUT TIME ZONE` | `java.time.LocalDateTime` | |
| `TIMESTAMP WITH TIME ZONE`, `TIMESTAMPTZ` | `java.time.OffsetDateTime` | PostgreSQL normalizes the stored value to the session time zone, so a value read back equals the written value by instant rather than by offset. |
| `DECIMAL`, `NUMERIC` | `java.math.BigDecimal` | |
| `REAL`, `FLOAT4`, `FLOAT(1)` through `FLOAT(24)` | `Float` | |
| `DOUBLE PRECISION`, `FLOAT8`, `FLOAT`, `FLOAT(25)` through `FLOAT(53)` | `Double` | A `FLOAT` without a precision is `DOUBLE PRECISION`, as PostgreSQL defines it. |
| `UUID` | `java.util.UUID` | |
| `BYTEA` | `byte[]` | A record compares an array component by reference, so two row records holding equal bytes are not `equals`. |
| `JSON` | `String` | The JSON text itself, stored as written. sqlcj never parses, validates, or normalizes it. |
| `JSONB` | `String` | The JSON text itself. PostgreSQL stores a decomposed value, so the text reads back as PostgreSQL renders it rather than as written. |
| `CITEXT` | `String` | The text itself. PostgreSQL compares, matches, and orders a `citext` ignoring case. The type comes from the `citext` extension, so `citext` qualified with any one schema is the type `citext`, as it is unqualified. |
| `INET`, `CIDR` | `String` | PostgreSQL's own text of the value, its netmask included, as in `192.168.0.10/24`. `java.net.InetAddress` holds no netmask, so the text is the exact value. |
| `MACADDR`, `MACADDR8` | `String` | PostgreSQL's own text of the address, as in `08:00:2b:01:02:03`. |
| `INTERVAL`, with any fields and any precision | `org.sqlcj.runtime.type.SqlInterval` | A record of `int months`, `int days`, and `long microseconds`, which is PostgreSQL's own representation: none of the three converts into another without a calendar. `SqlInterval.of(Period)` and `SqlInterval.of(Duration)` build one, and `toPeriod()` and `toDuration()` convert back, each failing on a value the target cannot hold. |
| The name of an enum type the schema declares | The generated Java enum of that type | Matched without SQL identifier delimiters and case-insensitively, as PostgreSQL resolves an unquoted type name. |
| The name of a domain the schema declares | The Java type of the type the domain is declared over | A column of a domain is read and bound as its base type is, unless a [type override](#type-overrides) names the domain. A built-in spelling resolves before a domain and a domain before an enum type. |
| A one-dimensional array of any spelling above except `BYTEA`, `JSON`, and `JSONB`, written `type[]`, `type[n]`, `type ARRAY`, or `type ARRAY[n]` | `java.util.List<T>` of the element's Java type | The declared size is ignored, as PostgreSQL ignores it. An array element may be `NULL`, so the list's element type is nullable. |

`CREATE TYPE <name> AS ENUM (...)` adds an enum type to the schema, and every
query that reads or binds a column of it uses the Java enum generated from it,
once per package, in the `enums` subpackage of the
[entry's package](writing-queries.md#generated-java):

```sql
CREATE TYPE book_format AS ENUM ('hardcover', 'paperback', 'ebook');

CREATE TABLE books
(
    id     BIGSERIAL PRIMARY KEY,
    title  TEXT        NOT NULL,
    format book_format NOT NULL,
    tags   TEXT[]
);
```

A `format` column is read and bound as that generated enum, and `tags` as a
`List<String>` whose elements may be `null`.

Any spelling that is not listed above has no Java mapping. Such a column does
not fail the schema: it is recorded with its declared type and fails only a
query that reads it, binds it, or expands it through a wildcard, naming the
column and the recorded type, as in
`Column 'tags' has unsupported type JSONB[]`. Every other query over the same
table compiles, including one that writes `WHERE tags IS NULL`.

A column the schema states `NOT NULL`, a primary-key column, and an identity or
serial column are non-null in generated Java. Every other column is nullable,
and so is every column a join may null-extend. Parameter nullness follows the
query rather than the column; see
[Parameter nullness](writing-queries.md#parameter-nullness).

### Type overrides

A `java.overrides` entry replaces the Java type of a PostgreSQL type, an enum
type, a domain, or a column with a class of the application;
[Your own Java types](writing-queries.md#your-own-java-types) shows one.

- An override of a type reaches every result and parameter of that type, one of
  a cast or an expression such as `count(*)` included.
- An override of a column or a domain reaches the column itself, also through a
  join, a subquery, a CTE, a view, or `RETURNING`; `array_agg` of it; a cast to
  the domain; and a parameter compared with the column or written into it. In a
  `UNION` or a `JOIN ... USING`, both sides must have the same override.
- It does not reach any other expression, such as `max(id)`, `COALESCE`, or
  `CASE`. Such a value has the Java type of its SQL type, or that type's own
  override.
- An array is converted element by element, so with `uuid` or a
  `UUID[]` column overridden, the array is a `List` of the application's type.
- A column's override wins over its domain's, and a domain's over its type's.
  For one target, an entry's override wins over the top-level one.
- A `LIKE` or regular-expression pattern, a `LIMIT`, and an `OFFSET` never take
  an override as a plain placeholder. A cast, as in `LIMIT :size::bigint`, gives
  the placeholder the override of the type it names.
- An override of a table, column, or domain that was renamed after a view was
  created does not reach what is read through that view.
- `array_agg` of a column of a domain that is not read as text, such as a domain
  over `BIGINT` or `UUID`, fails when the result is read, with or without an
  override. Cast the array to the base type, as in `array_agg(id)::bigint[]`;
  the domain's or column's override then does not reach it.

## Schema input

`sql[].schema` is an explicit snapshot of the tables a query may use. It is one
file, a non-empty ordered list of files, or a directory of `.sql` migration
files:

```yaml
sql:
  - name: Author
    schema: sql/migrations
    queries: sql/authors.sql
  - name: Order
    schema:
      - sql/orders/baseline.sql
      - sql/orders/migrations
    queries: sql/orders.sql
```

- A listed path is either a file, which contributes itself, or a directory,
  which contributes the regular files in it whose name ends in `.sql`. A
  directory is read non-recursively and case-sensitively, and the listed paths
  keep their declared order.
- A directory is ordered like a Flyway migration directory: a versioned
  `V<version>__<description>.sql` file first, with version parts separated by
  `.` or `_` and compared part by part as numbers, so `V1__init.sql`,
  `V1_1__add_index.sql`, `V2__add_orders.sql`, and `V10__add_totals.sql` are
  read in that order; then every other `.sql` file, by file name. An undo file,
  named `U<version>__<description>.sql`, is ignored, and so is everything after
  a MyBatis Migrations undo marker such as `-- //@UNDO`. The order never depends
  on how the filesystem lists the directory.
- The statements of one entry's files are applied in that order to one schema
  model, so a later migration alters the tables an earlier file created.
- One rule decides every statement: the `CREATE TABLE`, `CREATE FOREIGN TABLE`,
  `DROP TABLE`, `DROP FOREIGN TABLE`, and `ALTER TABLE` forms, the
  `CREATE TYPE ... AS ENUM` and `ALTER TYPE` forms, and the `CREATE DOMAIN`,
  `ALTER DOMAIN ... RENAME TO`, and `DROP DOMAIN` forms update the model, and
  every other statement is accepted and leaves it unchanged. So a migration's
  `CREATE INDEX`, `GRANT`, `COMMENT ON`, `INSERT`, `DO` block, function,
  trigger, and `SET search_path` cost nothing. Only the few statements whose
  effect on the model sqlcj cannot determine are rejected; see
  [What is unsupported](#what-is-unsupported).
- A `CREATE VIEW` or `CREATE MATERIALIZED VIEW` of the modeled schema is
  recorded with the definition it states and changes no table, and a query may
  then read that view as a source.
- One entry models one PostgreSQL schema, which `sql[].namespace` names and
  which is `public` when it names none. An unqualified name and a name qualified
  with that schema are the same name, and a table or type of any other schema is
  invisible, so a dump of a whole database models the one schema the entry
  names. `search_path` is never followed.

sqlcj reads the SQL a migration tool applies and never runs that tool:

| Input | What `sqlcj.yaml` names |
| --- | --- |
| Flyway SQL migrations | The migration directory, which sqlcj reads in Flyway's own version order. |
| Liquibase formatted SQL | The changelog files, in the order the root changelog includes them, or a directory of them. |
| Liquibase XML, YAML, or JSON | The one SQL file the offline `update-sql` command writes. |
| MyBatis Migrations | The `scripts` directory, whose undo sections are never applied. |
| Java-based migrations, another tool, or a hand-managed database | A `pg_dump --schema-only` snapshot. |

A Liquibase formatted SQL changelog is read as the SQL it spells, because
Liquibase's directives are written as SQL comments: no rollback is ever applied,
every changeset of a listed file is applied, and `--include` and `--includeAll`
include nothing, so the included files or a directory of them have to be listed
themselves.

A changelog written as XML, YAML, or JSON is not read. Let Liquibase write the
SQL of that changelog instead, offline, and configure the written file:

```bash
docker run --rm \
  -v "$PWD/src/main/resources/db/changelog":/liquibase/changelog:ro \
  -w /liquibase/changelog \
  -e LIQUIBASE_COMMAND_CHANGELOG_FILE=changelog.xml \
  -e 'LIQUIBASE_COMMAND_URL=offline:postgresql?outputLiquibaseSql=all&changeLogFile=/tmp/databasechangelog.csv' \
  liquibase/liquibase:5.0.4 update-sql > sql/liquibase-schema.sql
```

Run it again whenever the changelog changes. The `offline:` URL needs no
database, the SQL goes to standard output and the banner to standard error, and
keeping the changelog CSV inside the discarded container makes every run write
every changeset.

For Java-based migrations, a tool of any other kind, or a hand-managed database,
snapshot a database the tool has migrated:

```bash
pg_dump --schema-only -U <user> -d <database> > sql/schema.sql
```

Such a dump is configured as one schema file and loads unchanged: nothing in it
has to be edited, removed, or reordered. sqlcj ignores everything a dump states
beyond its tables, types, and domains — the `SET` preamble and the
`set_config` call, the `\restrict` and `\unrestrict` and every other psql
meta-command line, the identity, sequence, and `DEFAULT nextval(...)`
statements, the constraint and index statements, the `OWNER TO` statements,
the grants, policies, comments, extensions, composite types, functions, and
triggers, and everything belonging to a schema the entry does not model. A
partition is written as a plain `CREATE TABLE` followed by
`ALTER TABLE ONLY ... ATTACH PARTITION`, so it is modeled with its own columns
and then linked to its partitioned table.

## What is unsupported

These type families have no Java mapping, because only the spellings in
[Column types](#column-types) are mapped:

- multidimensional arrays, such as `integer[][]`, and arrays of `BYTEA`,
  `JSON`, `JSONB`, or an unmapped element type,
- a domain over an unmapped type, and an array of a domain,
- range types, composite types, and spatial types,
- `TIME WITH TIME ZONE` and `TIMETZ`.

A column of such a type is recorded with its declared type and rejects only the
queries that use it, as [Column types](#column-types) states.

These schema statements are rejected rather than ignored, because sqlcj cannot
tell what they would do to the model. Each is reported at its own line, as
`<absolute path>:<line>: Invalid schema source: <reason>`:

- a `CREATE TABLE ... AS SELECT`, `OF <type>`, or `INHERITS`, whose columns
  sqlcj cannot determine, as `Unsupported CREATE TABLE clause: AS SELECT`,
- an `ALTER TABLE` action outside the modeled forms, as
  `Unsupported ALTER TABLE action: SET SCHEMA archive`,
- an `ALTER TYPE ... SET SCHEMA <other schema>` of a modeled enum type,
- a statement PostgreSQL rejects that opens table, type, or domain DDL of the
  modeled schema, with PostgreSQL's own reason; a statement PostgreSQL rejects
  that opens anything else is ignored,
- a table, type, or domain statement PostgreSQL reads whose form sqlcj does not
  model, as `Unsupported schema statement: ALTER FOREIGN TABLE`,
- a modeled statement that refers to a table or column no earlier statement
  created, as `Table not found in schema: payments`.

A schema failure ends the run, because an entry's queries cannot be analyzed
without its schema: sqlcj reports the diagnostics the entries before it
produced, then that schema failure, and analyzes no later entry. A query failure
rejects that query alone, so where every schema loads, every query of every
entry is analyzed and every rejected query is reported. Either way the run exits
with status `1` having written nothing.

On the query side, sqlcj supports the statements and clauses
[Writing queries](writing-queries.md#accepted-query-forms) lists and nothing
else. Notably:

- a statement that is not a `SELECT`, an `INSERT`, an `UPDATE`, or a `DELETE` is
  rejected, `VALUES`, `TABLE`, `MERGE`, `TRUNCATE`, `EXPLAIN`, `EXECUTE`, and
  DDL included,
- a query is one statement. sqlcj reads the first statement of a query's SQL, so
  anything written after it is neither analyzed nor rejected: it reaches the
  database as written, an unbound `:name` included, and is no part of the
  contract,
- a source that is not a table of the entry's schema, a `WITH` name in scope, a
  subquery, or a call of `unnest`, `generate_series`, `jsonb_array_elements`, or
  `jsonb_array_elements_text` is rejected, every other set-returning function,
  such as `FROM jsonb_each(:doc::jsonb)`, included, as are `ROWS FROM (...)` and
  `WITH ORDINALITY`,
- a `generate_series` source is read over `integer`, `bigint`, or `numeric`
  bounds with an optional step, and over `timestamp` or `timestamptz` bounds with
  an `interval` step, and is non-null; one over `date`, `real`,
  `double precision`, or only `smallint` arguments, or with a time-zone argument,
  is rejected,
- a `jsonb_array_elements` source is a non-null `jsonb` and a
  `jsonb_array_elements_text` one a nullable `text`, each named `value` unless a
  column list renames it, so an element is read as `t.value` rather than as `t`;
  a `json` argument is rejected until it is cast to `jsonb`,
- a placeholder whose type no clause, cast, or typed occurrence states is
  rejected rather than left untyped, such as `ORDER BY $1`,
- `DISTINCT`, `GROUP BY`, `HAVING`, predicate forms outside the listed ones, and
  subqueries outside the analyzed positions are neither modeled nor rejected:
  they reach the database as written, and PostgreSQL rather than sqlcj checks
  them. They are not part of the contract.

sqlcj provides no macros, no dynamic `IN` expansion, and no query-building API.
An array parameter is one whole list bound at one placeholder, and a criteria
query switches a criterion off with a `null` argument rather than by assembling
SQL; see [Criteria queries](writing-queries.md#criteria-queries).
