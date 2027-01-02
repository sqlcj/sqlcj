# Changelog

Every notable change to sqlcj is recorded here. The format follows
[Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/), and the version
numbers follow [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html).

## Unreleased

### Added

- The Spring Boot starter supports Spring Boot 3.0 and later, beside 4.x. See
  [Spring Boot](docs/installation.md#spring-boot). ([#318](https://github.com/sqlcj/sqlcj/pull/318))

### Changed

- **breaking:** A header without its colon, such as
  `-- name FindUserByEmail :optional`, is an error. Before, the query below it was
  ignored, or became part of the query above it. Begin the line with `-- name:`.
  ([#321](https://github.com/sqlcj/sqlcj/pull/321))
- **breaking:** SQL without a header is an error, also before the first header.
  Before, sqlcj ignored it, and a file without any header gave a repository
  without methods. Write a header above each statement, and remove others, such
  as `SET search_path`. Comments need no header. See
  [Header](docs/reference/queries.md#header). ([#324](https://github.com/sqlcj/sqlcj/pull/324))
- The message for a header without an annotation, such as
  `-- name: FindUserByEmail`, says that the annotation is missing and lists the
  five. ([#321](https://github.com/sqlcj/sqlcj/pull/321))
- **breaking:** With the Spring Boot starter, your build must set the Spring Boot
  version with `spring-boot-starter-parent`, the BOM `spring-boot-dependencies`,
  or a Gradle platform. Before, an application on 4.x also worked with a version
  on its own Spring Boot dependencies alone. It now gets parts of Spring Boot
  3.0.0, and fails at startup or starts without a `QueryExecutor`. ([#318](https://github.com/sqlcj/sqlcj/pull/318))
- **breaking:** The column that a `FULL JOIN` with `USING` or `NATURAL` merges is
  nullable if it is nullable in either table. Before, it was so only if both were,
  and the method threw an exception for a row with `NULL`. Its type in the
  generated code is `@Nullable` now. See
  [Column nullness](docs/reference/postgresql-types.md#column-nullness). ([#320](https://github.com/sqlcj/sqlcj/pull/320))

### Fixed

- A query inside `/* ... */` is commented out with its header. Before, sqlcj read
  the header and reported syntax errors. ([#324](https://github.com/sqlcj/sqlcj/pull/324))
- With the Spring Boot starter, an application that injects a generated
  repository from outside its own packages fails to start with a message that says
  so and names what to do. Before, an application with transactions got only
  Spring Boot's general message about a missing bean. ([#322](https://github.com/sqlcj/sqlcj/pull/322))
- The starter's messages about a repository that is not a bean name sections that
  exist in the documentation. The one about a missing `DataSource` also says what
  to do if `spring.datasource.*` is set already. ([#322](https://github.com/sqlcj/sqlcj/pull/322))
- `check` and `generate` reject a comparison such as
  `host(address) = :ip OR address = :ip`, where the parameter takes its type from
  one use and PostgreSQL cannot compare it at the other. Before, the query was
  accepted and failed on every call. The message says what to write. See
  [Parameter types](docs/reference/queries.md#parameter-types). ([#319](https://github.com/sqlcj/sqlcj/pull/319))
- `check` and `generate` reject an expression with a parameter that is written
  twice where PostgreSQL must see one value, as in
  `SELECT date_trunc(:unit::text, created_at) ... GROUP BY date_trunc(:unit::text, created_at)`.
  Before, the query was accepted and failed on every call, or returned a wrong
  row with `ROLLUP`. The message says what to write, such as `GROUP BY 1`. See
  [The same expression twice](docs/reference/queries.md#the-same-expression-twice). ([#320](https://github.com/sqlcj/sqlcj/pull/320))
- `check` and `generate` reject a query that returns `array_agg` of a column with a
  domain over a type such as `integer`, which failed when the result was read. They
  also reject a parameter that is compared with such an array, as in `ages = :ages`,
  which failed on every call. The message shows the casts to write. See
  [Arrays of a domain](docs/reference/postgresql-types.md#arrays-of-a-domain). ([#320](https://github.com/sqlcj/sqlcj/pull/320))
- The message for a result without a known type shows the whole expression and a
  cast that works, also for `name COLLATE "C"`, `(u).name`, and
  `created_at AT TIME ZONE 'UTC'`. ([#320](https://github.com/sqlcj/sqlcj/pull/320))

## 0.3.0 - 2027-01-01

### Added

- `org.sqlcj:sqlcj-cdi` for Quarkus and Jakarta EE. It registers each generated
  repository that a bean injects, and one executor for them, so an application
  declares neither. See [CDI extension](docs/reference/runtime.md#cdi-extension).
  ([#304](https://github.com/sqlcj/sqlcj/pull/304), [#305](https://github.com/sqlcj/sqlcj/pull/305))
- `org.sqlcj:sqlcj-micronaut` for Micronaut. It makes each generated repository a
  bean while the application is compiled, and defines one executor for them, so
  an application declares neither. See
  [Micronaut module](docs/reference/runtime.md#micronaut-module).
  ([#306](https://github.com/sqlcj/sqlcj/pull/306), [#314](https://github.com/sqlcj/sqlcj/pull/314))
- Write inside `WITH`, as in
  `WITH archived AS (DELETE FROM users ... RETURNING id) INSERT INTO ...`, and
  read what `RETURNING` gives. One method runs the whole statement. See
  [Writes inside `WITH`](docs/reference/supported-sql.md#writes-inside-with).
  ([#307](https://github.com/sqlcj/sqlcj/pull/307))

### Fixed

- A `:batchexec` query works in a transaction of Open Liberty, where it always
  failed before. The server commits it with the rest of the transaction.
  ([#303](https://github.com/sqlcj/sqlcj/pull/303))
- One parameter for a text column and a `jsonb`, `json`, or network address
  column, as in `INSERT INTO docs (note, body) VALUES (:value, :value)`, works in
  any order. Before, the method always failed if the text column came first. The
  same holds for lists, as in `note = ANY(:values) OR address = ANY(:values)`.
  ([#308](https://github.com/sqlcj/sqlcj/pull/308))
- `verify` accepts a parameter with two casts, such as `:body::text` and
  `:body::jsonb`, and a parameter compared with a `cidr` column. Before, it
  reported a wrong type, although the query worked. ([#308](https://github.com/sqlcj/sqlcj/pull/308))
- The message for `count(u)`, where `u` is a table or a `WITH` query, no longer
  suggests a column that changes the count. ([#308](https://github.com/sqlcj/sqlcj/pull/308))
- The messages for `VALUES` inside `WITH`, and for `old` and `new` in
  `RETURNING`, say what to write instead. ([#308](https://github.com/sqlcj/sqlcj/pull/308))
- **breaking:** With Gradle's `platform(...)`, the Spring Boot starter no longer
  raises the application's Spring Boot version. Before, an application on 4.0 or
  4.1 ran on 4.2.1. An application that states no Spring Boot version now gets
  4.0.0 instead of 4.2.1, so state the version you want. ([#309](https://github.com/sqlcj/sqlcj/pull/309))
- **breaking:** With Gradle, the Spring Boot starter no longer adds H2 and JUnit to
  the application. Before, an application without `spring.datasource.url` started
  on an empty H2 database instead of failing. If your application uses H2 or
  JUnit, declare them yourself. ([#313](https://github.com/sqlcj/sqlcj/pull/313))

## 0.2.0 - 2026-12-31

### Added

- Find out which constraint failed, such as a duplicate email or a duplicate
  username: `ConstraintViolationException.constraintName()`, with a
  `ConstraintNameReader` in `JdbcQueryExecutor`. With the Spring Boot starter,
  use `ConstraintViolations.constraintName(e)`. ([#280](https://github.com/sqlcj/sqlcj/pull/280))
- Run a transaction at an isolation level or in read-only mode, with
  `JdbcTransactions.withIsolation` and `JdbcTransactions.readOnly`. ([#286](https://github.com/sqlcj/sqlcj/pull/286))
- Calculate without a cast, as in `total - discount AS price` or
  `now() - created_at AS age`, for numbers, dates, times, and intervals. ([#290](https://github.com/sqlcj/sqlcj/pull/290))
- Use `count`, `sum`, `avg`, `min`, and `max` with `OVER` without a cast, as in
  `count(*) OVER ()`. ([#290](https://github.com/sqlcj/sqlcj/pull/290))
- Use `string_agg`, `current_timestamp`, and an aggregate or a function of an
  expression without a cast, as in `sum(price * quantity)` or
  `round(total * 1.19, 2)`. ([#293](https://github.com/sqlcj/sqlcj/pull/293))
- One run reports the missing casts of a query together, not only the first one.
  ([#293](https://github.com/sqlcj/sqlcj/pull/293), [#294](https://github.com/sqlcj/sqlcj/pull/294))
- Guides for Quarkus, Micronaut, and Jakarta EE. ([#281](https://github.com/sqlcj/sqlcj/pull/281))
- Every PostgreSQL version from 15 to 19 is tested now, 17 and 18 too. ([#288](https://github.com/sqlcj/sqlcj/pull/288))

### Changed

- **breaking:** A query with more than one statement is an error. Before, sqlcj
  checked only the first statement, but the generated method ran all of them.
  Write each statement as a query of its own. ([#282](https://github.com/sqlcj/sqlcj/pull/282))
- **breaking:** A line that is almost a header, such as
  `--name: FindUserByEmail :optional`, is an error. Before, the query below it
  became part of the query above it. Begin the line with `-- name:`. ([#282](https://github.com/sqlcj/sqlcj/pull/282))
- **breaking:** With `ROLLUP`, `CUBE`, and `GROUPING SETS`, a grouped column can
  be null in the generated code, because PostgreSQL returns `NULL` for it in a
  total row. Before, the method failed on such a row. ([#283](https://github.com/sqlcj/sqlcj/pull/283))
- **breaking:** `lower` and `upper` of a range return the type of its bounds, such
  as `date` for a `daterange`. Before, the method returned a `String` and failed
  when it read a row. For a range type of your own, or an expression such as
  `lower(nullif(stay, 'empty'))`, add a cast.
  ([#284](https://github.com/sqlcj/sqlcj/pull/284), [#293](https://github.com/sqlcj/sqlcj/pull/293),
  [#294](https://github.com/sqlcj/sqlcj/pull/294))
- **breaking:** A cast of a `jsonb` column to a number or a `boolean` can be null in
  the generated code, because PostgreSQL 18 casts a JSON `null` to `NULL`. Before,
  the method failed on such a row. ([#292](https://github.com/sqlcj/sqlcj/pull/292))
- **breaking:** A text that you compare with a parameter must be a value of its
  type. Before, `:status = '' OR status = :status` with an enum compiled, but the
  method failed on every call. Pass `null` and write `:status IS NULL` instead.
  ([#295](https://github.com/sqlcj/sqlcj/pull/295))
- More errors name their line: errors in a schema statement, and an unknown field
  or a wrong type in `sqlcj.yaml`. ([#285](https://github.com/sqlcj/sqlcj/pull/285))
- The messages for `@?`, `VALUES` in `FROM`, `NOT LIKE` with a parameter, and a
  parameter with two types say what to write instead. ([#285](https://github.com/sqlcj/sqlcj/pull/285))
- The messages for the name of a source used as a column, such as `elem->>'id'`,
  and for a system column, such as `ctid`, say what to write instead.
  ([#297](https://github.com/sqlcj/sqlcj/pull/297))

### Fixed

- **breaking:** The alias of a calculated result is always its Java name. Before,
  `created_at < now() AS past` gave the name `now`, and an item that ends with
  `current_timestamp(3)` or `COLLATE` had the same problem. ([#290](https://github.com/sqlcj/sqlcj/pull/290))
- A migration with `CREATE TEMP TABLE ... AS SELECT` no longer stops the whole
  schema. ([#296](https://github.com/sqlcj/sqlcj/pull/296))
- A query with an enum type whose name needs quotes, such as `"Kind"`, no longer
  fails when it is called. Generate the code again to get the fix.
  ([#298](https://github.com/sqlcj/sqlcj/pull/298))
- A comment after the `;` of a query no longer makes the generated method fail.
  Generate the code again to get the fix. ([#289](https://github.com/sqlcj/sqlcj/pull/289))
- After a failed commit, `JdbcTransactions` and batches turn auto-commit on again.
  Before, a pool that does not reset it could hand out a connection on which a
  later write was lost. ([#287](https://github.com/sqlcj/sqlcj/pull/287))
- SQL that is nested very deeply, a NUL character, an impossible path, and a file
  that is not UTF-8 give a clear message instead of a crash. ([#285](https://github.com/sqlcj/sqlcj/pull/285))
- Entries with the same schema files read them only once, so a configuration with
  many entries is checked faster. ([#291](https://github.com/sqlcj/sqlcj/pull/291))
- Views that read other views several times are checked much faster. ([#285](https://github.com/sqlcj/sqlcj/pull/285))

## 0.1.0 - 2026-12-27

### Added

- `org.sqlcj:sqlcj-compiler`, the compiler and the `sqlcj` command line, which
  reads `sqlcj.yaml`, a PostgreSQL schema from migrations or a `pg_dump` file,
  and named queries, and generates one Java repository per query group with
  typed parameters and typed result records. A query with an unknown table,
  alias, or column is rejected with its path and line. `sqlcj check` reports the
  diagnostics without writing files, `sqlcj diff` lists the generated files that
  are stale and exits with `3`, and `sqlcj verify` compares every query with a
  migrated PostgreSQL database without changing it.
- `org.sqlcj:sqlcj-runtime`, the JDBC runtime the generated code calls:
  `QueryExecutor` and its JDBC implementation, the transaction helper, the
  batches, the row mapping, the database-neutral exceptions, and the supporting
  types.
- `org.sqlcj:sqlcj-maven-plugin`, whose `generate` goal runs in the
  `generate-sources` phase and registers its output as a source root, and whose
  `check`, `diff`, and `verify` goals do what the commands do.
- The `org.sqlcj` Gradle plugin, which registers the `generateSqlcj` task and
  adds its output to the main source set, and the `checkSqlcj`, `diffSqlcj`, and
  `verifySqlcj` tasks, which do what the commands do.
- `org.sqlcj:sqlcj-spring-boot-starter`, which configures one executor over the
  application's `DataSource`, registers the generated repositories as beans, and
  translates the runtime's exceptions into Spring's.
- `org.sqlcj:sqlcj-bom`, the bill of materials that sets one version for
  dependencies on the runtime, the starter, the compiler, and the Maven plugin.
  It does not set the version of a plugin declared in a build.

## How a 0.x release reports a change

Before `1.0`:

- a patch release changes no public surface incompatibly;
- a minor release may;
- every incompatible change is listed in the section of the release that carries
  it and marked **breaking**.

The public surfaces are:

- the [configuration file](docs/reference/configuration.md);
- the [query annotations](docs/reference/queries.md#annotations) and the
  [placeholder forms](docs/reference/queries.md#placeholders);
- the documented [SQL](docs/reference/supported-sql.md) and
  [schema statements](docs/reference/schema-input.md);
- the [generated Java API](docs/reference/generated-code.md), including the
  [Java type of each PostgreSQL type](docs/reference/postgresql-types.md);
- the [runtime API](docs/reference/runtime.md), including the transaction helper,
  the batches, and `QueryExecutor`;
- the behavior of the [command line, the Maven plugin, and the Gradle
  plugin](docs/reference/commands.md);
- the behavior of the
  [Spring Boot starter](docs/reference/runtime.md#spring-boot-starter), the
  [CDI extension](docs/reference/runtime.md#cdi-extension), and the
  [Micronaut module](docs/reference/runtime.md#micronaut-module);
- the [artifact coordinates](docs/reference/commands.md#artifacts);
- the [supported versions](docs/index.md#requirements) of Java, Maven, Gradle,
  Spring Boot, and PostgreSQL.
