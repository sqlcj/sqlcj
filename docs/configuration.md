# Configuration

sqlcj is configured by a single YAML file, named either `sqlcj.yaml` or
`sqlcj.yml`. The examples in this documentation all use `sqlcj.yaml`.

For a project that uses this file end to end, see the
[Quickstart](quickstart.md). For the query annotations, supported SQL, and
generated API, see [Queries](queries.md).

The `generate` command reads whichever of `sqlcj.yaml` and `sqlcj.yml` exists
in the directory it is run in:

```bash
sqlcj generate
```

Neither name takes precedence over the other. A directory that holds both
files, and a directory that holds neither, end the run before any file is read,
with one diagnostic on standard error and status `1`. Nothing is generated, and
output from an earlier run is left unchanged.

`--config <path>` reads exactly the file it names, whatever its extension, so
generation can run from any working directory:

```bash
sqlcj generate --config ../project/sqlcj.yaml
```

Neither the discovery of the two default names nor the conflict check applies
to an explicit path. A relative value is resolved against the directory the
command is run in. Relative paths inside the file are still resolved against
the directory that contains the file, not against the working directory. A
missing or invalid explicit file reports the usual configuration diagnostic and
exits with status `1`; there is no fallback to `sqlcj.yaml` or `sqlcj.yml`.

There is no short alias, no environment variable, no further accepted file name,
spelling, or letter case, and no configuration discovery in parent directories.

The `generate` goal of `org.sqlcj:sqlcj-maven-plugin` finds its file by the same
rule, in the project's base directory, the directory of its `pom.xml`, wherever
`mvn` itself is run from. What `--config` is to the command, the goal's
`configFile` parameter is to the goal, on the Maven command line as
`-Dsqlcj.config`. It reads exactly the file it names, with neither discovery
nor the conflict check. A relative value is resolved against that base
directory, while relative paths inside the file keep resolving against the
file's own directory. The conflict diagnostic therefore names each caller's
own override: the goal's ends `remove one or set configFile (-Dsqlcj.config)`
where the command's ends `remove one or pass --config`. The `org.sqlcj` Gradle
plugin finds its file by that same rule, in the project directory, wherever
`gradle` itself is run from; its override is the `sqlcj` block's `configFile`
property, as in `sqlcj { configFile = file("sqlcj-config.yaml") }`, resolved
against that same directory, and its conflict diagnostic ends
`remove one or set sqlcj.configFile`.

## Version and Help

Besides `generate`, the command line tool answers which version it is and how
to use it:

| Form | What it prints |
| --- | --- |
| `sqlcj version` | the tool version, on one line |
| `sqlcj --version` | the same version |
| `sqlcj -v` | the same version |
| `sqlcj` | the usage, which lists the commands |
| `sqlcj --help` | the same usage |
| `sqlcj -h` | the same usage |
| `sqlcj generate --help`, `sqlcj generate -h` | the usage of `generate` |
| `sqlcj version --help`, `sqlcj version -h` | the usage of `version` |

Each form prints on standard output, leaves standard error empty, runs no
command, and exits with status `0`. The version is the one the packaged JAR
records; run from class directories, where no manifest exists, every version
form prints an empty line.

`-h` and `--help` are accepted by every command. The version options belong to
the root command only, so `sqlcj generate --version` is an unknown option. An
unknown option or command, `sqlcj -V` among them, prints its message and the
usage on standard error and exits with status `2`.

## Supported Version

Only configuration version `"1"` is supported. Every field below is required
apart from `sql[].namespace`, which is the one optional field and names the
schema `public` when it is absent.

Version `"1"` commits sqlcj to PostgreSQL schema and query input and to
blocking JDBC execution; there is no engine or dialect option. See
[PostgreSQL Support](postgresql.md) for the accepted column types, the accepted
`CREATE TABLE` constructs, and the null contract.

```yaml
version: "1"
sql:
  - name: Author
    schema: schema.sql
    queries: queries.sql
java:
  package: dev.example.generated
  out: generated
```

## Fields

| Field | Type | Description |
| --- | --- | --- |
| `version` | string | Configuration contract version. Must be `"1"`. |
| `sql` | list | Non-empty, ordered list of source entries. |
| `sql[].name` | string | Identity of the query group. Names the generated repository. |
| `sql[].schema` | string or list | One path, or a non-empty ordered list of paths, to a file containing `CREATE TABLE` statements, such as a `pg_dump --schema-only` snapshot, or to a directory of `.sql` migration files. |
| `sql[].queries` | string | Path to a file containing named queries. |
| `sql[].namespace` | string | Optional. The one PostgreSQL schema the entry models, which is `public` when the field is absent. |
| `java` | mapping | Java generation settings. |
| `java.package` | string | Root package of the generated Java classes, which are generated into its `repositories`, `rows`, and `enums` subpackages. |
| `java.out` | string | Directory that receives the generated package directories. |

### `sql` entries

Each entry pairs one group name with one schema source and one named-query
source. Entries are loaded in declared order, each entry's queries are analyzed
against that entry's own schema, and query order inside a query file is
preserved.

Schemas are not shared or merged between entries. A query can only use tables
declared in the schema sources of its own entry.

One entry generates exactly one repository containing every query of its query
source, in declared query order. Query names are therefore scoped to their
entry: two entries may use the same query name, while two queries of one entry
that generate the same method name are rejected. See
[Generated Java Names](#generated-java-names) for the naming rules and the
collisions that end a run.

### `sql[].name`

`sql[].name` is required and names the generated repository type: the entry is
converted to upper camel case and followed by `Repository`, so `name: Author`
generates `AuthorRepository` and `name: author_admin` generates
`AuthorAdminRepository`.

It must be a single valid, non-blank Java identifier. A Java keyword, the
literals `true`, `false`, and `null`, the identifier `_`, and a restricted
identifier such as `var` or `record` are rejected:

```text
sqlcj: Invalid configuration in /home/dev/project/sqlcj.yaml: 'sql[0].name' value 'record' is not a valid Java identifier for a generated repository name
```

sqlcj does not derive the name from a table or a file name. A query file may
join or write several tables, so the group boundary is declared, not guessed.

### `sql[].schema`

`sql[].schema` is either one path or a non-empty ordered list of paths:

```yaml
sql:
  - name: Author
    schema: sql/authors/schema.sql
    queries: sql/authors/queries.sql
  - name: Order
    schema:
      - sql/orders/baseline.sql
      - sql/orders/migrations
    queries: sql/orders/queries.sql
```

A listed file is any file of PostgreSQL statements, so a `pg_dump --schema-only`
snapshot is configured as it is written; see
[Schema Snapshot Input](postgresql.md#schema-snapshot-input).

A listed path is either a file, which contributes itself, or a directory, which
contributes the regular files in it whose name ends in `.sql`. A directory is
read non-recursively, and the name match is case-sensitive: a subdirectory and a
file named anything else, including `schema.SQL`, are ignored. The listed paths
keep their declared order and each directory is expanded in place.

A directory is ordered like a Flyway migration directory:

1. A versioned migration file, named `V<version>__<description>.sql` with
   version parts separated by `.` or `_`, comes first. Two versions are compared
   part by part as numbers, counting a missing trailing part as zero, so
   `V1__init.sql`, `V1_1__add_index.sql`, `V2__add_orders.sql`, and
   `V10__add_totals.sql` are ordered exactly that way.
2. Every other `.sql` file follows, ordered by file name.
3. An undo file, named `U<version>__<description>.sql`, is ignored.

The order never depends on how the filesystem lists the directory. sqlcj only
reads the files, so a Flyway placeholder, a configured file-name prefix, and a
repeatable migration have no meaning of their own. One line does: a line MyBatis
Migrations reads as its undo marker, such as `-- //@UNDO`, ends what sqlcj reads
of a schema file. It is recognized by MyBatis's own rule that the line's first
non-blank characters are `--` or `//`, followed by `//` and then the
case-sensitive `@UNDO`. Spaces or tabs are allowed between those parts, and any
text is allowed after them, so the undo section MyBatis skips is never applied.

The statements of the files are applied in that order to one schema model, so a
later migration alters the tables an earlier file created and a schema failure
names the file that contains it. A statement that refers to a table or a column
no earlier statement created is such a failure; see
[Ordered Table DDL](postgresql.md#ordered-table-ddl):

```text
sqlcj: Invalid schema source /home/dev/project/sql/orders/migrations/V2__add_orders.sql: Table not found in schema: payments
```

A directory that contributes no file, and two versioned files of one directory
that declare the same version, are invalid schema input:

```text
sqlcj: Invalid schema source /home/dev/project/sql/orders/migrations: directory contains no .sql files
sqlcj: Invalid schema source /home/dev/project/sql/orders/migrations: duplicate migration version in V1_0__add_index.sql and V1__init.sql
```

A configured path that cannot be read, whether it is a file or a directory,
ends the run the same way:

```text
sqlcj: Cannot read schema source: /home/dev/project/sql/orders/migrations: Permission denied
```

Each migration tool is configured as the SQL it applies:

| Migration tool | What `sqlcj.yaml` names |
| --- | --- |
| Flyway SQL migrations | The migration directory. |
| Liquibase formatted SQL | The changelog files, in the order the root changelog includes them, or a directory of them, which sqlcj reads in the order stated above, matching `includeAll`'s order within one directory only when no file name has the `V<version>__` or `U<version>__` form. |
| Liquibase XML, YAML, or JSON | The one file the offline `update-sql` command writes. |
| MyBatis Migrations | The `scripts` directory. |
| Java-based migrations, another tool, or a hand-managed database | A `pg_dump --schema-only` snapshot. |

What sqlcj reads of each of those inputs, and the two commands that write a
schema file, stand in
[Migration Tool Schemas](postgresql.md#migration-tool-schemas).

### `sql[].namespace`

`sql[].namespace` names the one PostgreSQL schema the entry models. It is
optional: an entry without it models `public`, so a configuration written
without the field keeps the model it has always had.

```yaml
sql:
  - name: Billing
    schema: sql/billing/migrations
    queries: sql/billing/queries.sql
    namespace: billing
```

With `namespace: billing`, the tables, enum types, domains, and views of the
schema `billing` are the ones sqlcj models, whether a schema statement names
them unqualified, as a Flyway history with `defaultSchema: billing` writes
them, or qualified with `billing.`, as a `pg_dump --schema-only` snapshot writes
them. A query of the entry names those tables the same two ways.

Every other schema is ignored, `public` included. A schema statement whose own
table or type stands there leaves the model unchanged, and a query that names
such a table is rejected rather than resolved to the modeled table of the same
unqualified name; see [Query Sources](queries.md#query-sources). One entry
models one schema, and a query reads no second schema.

A schema source's `search_path` is never read, neither from a
`SET search_path` statement nor from the `set_config` call a dump writes, so an
unqualified name in any schema source belongs to the configured schema. The
schema a migration tool applies its files under is stated here once, as the
tool states it in its own configuration.

The setting names the schema sqlcj models at build time; it changes no
generated SQL. Generated statements keep each name as its query writes it, so
the application's own connection has to resolve an unqualified name in that
schema, exactly as the migration tool's connection did for the migrations. With
pgJDBC, `currentSchema=billing` on the JDBC URL or
`spring.datasource.hikari.data-source-properties.currentSchema=billing` sets it,
as Flyway's `defaultSchema` or `schemas` setting did while migrating.

A stated value is compared with a schema qualifier as every other name is:
without SQL identifier delimiters and case-insensitively, so with
`namespace: billing` the qualifiers `billing.`, `"billing".`, and `BILLING.`
all name the modeled schema.

### `java.package`

`java.package` must be a dot-separated sequence of valid, non-keyword Java
identifiers, for example `dev.example.generated`. It is the root of the
generated packages, and is used both for the generated `package` declarations
and for the generated file layout.

Nothing is generated into `java.package` itself. Each kind of generated type
belongs to one of three fixed subpackages of it: a repository to
`<java.package>.repositories`, a row record to `<java.package>.rows`, and a
generated Java enum to `<java.package>.enums`. Those three names are fixed and
have no setting.

Generated code therefore imports every generated type it names, each by its
fully qualified name, and uses it by its simple name. A repository imports every
row record it returns or embeds and the generated enum of every enum type its
queries read or bind. A row record imports the generated enum of each of its
enum components. An application imports from up to three packages, one per kind
of generated type it names itself.

An entry named `Author` with `java.package: dev.example.generated` and
`java.out: generated` is written to:

```text
generated/dev/example/generated/repositories/AuthorRepository.java
```

### Value rules

- String values must not be blank.
- Unknown fields are rejected.
- Wrong-typed fields are rejected, including an unquoted numeric `version`.
- A missing or unsupported `version`, a missing section, an empty `sql` list, an
  empty `sql[].schema` list, a null `sql` entry, a blank value, an invalid
  `sql[].name`, and an invalid `java.package` are all invalid configuration.
- `sql[].namespace` may be left out, which models `public`, but a stated value
  must name a schema, so a blank one is reported as
  `'sql[0].namespace' must not be blank`.

## Path Resolution

A relative `queries`, `java.out`, or listed `schema` path is resolved against
the directory that contains the configuration file, whether that file is a
`sqlcj.yaml` or `sqlcj.yml` found in the working directory or one named by
`--config`. It is not resolved against the process working directory at a later
point in time. An absolute path is used as-is.

Resolved paths are normalized lexically, so `../sql/schema.sql` is supported.
Resolution does not require `java.out` to exist, does not expand `~`,
environment variables, or globs, and does not follow symbolic links to a
canonical location.

## Multiple Entries

```yaml
version: "1"
sql:
  - name: User
    schema: sql/users/schema.sql
    queries: sql/users/queries.sql
  - name: Order
    schema: sql/orders/schema.sql
    queries: sql/orders/queries.sql
java:
  package: dev.example.generated
  out: target/generated-sources/sqlcj
```

With the configuration above, sqlcj generates one repository per entry:

```text
target/generated-sources/sqlcj/dev/example/generated/repositories/UserRepository.java
target/generated-sources/sqlcj/dev/example/generated/repositories/OrderRepository.java
```

Both repositories may contain a query named `GetById`, because each name is
resolved inside its own repository.

The entries share one `java.package`, so they also share its `rows` and `enums`
subpackages. A table whose complete row both entries return generates one
`<TableName>Row` file in `dev.example.generated.rows` that both repositories
import and return. An enum type both entries use generates one Java enum
file in `dev.example.generated.enums` that both repositories import and use.

## Generated Java Names

The configured `sql[].name` and the SQL names inside the entry — query names,
table names, column names, and projection aliases — become conventional Java
identifiers.
SQL identifier delimiters are removed before a name is converted, so the quoted
column `"user id"` has the JDBC label `user id` and generates the component
`userId`. The executed SQL keeps the query as written apart from its
placeholders, its written type hints, and the columns of each expanded
wildcard, which are written under the name PostgreSQL stores. So a `*` over
that table lists the column as `"user id"`; see
[Wildcards in the executed statement](queries.md#wildcards-in-the-executed-statement).

Every name is derived from its SQL spelling by one deterministic rule set that
uses no locale-dependent case mapping and no configuration:

1. The SQL name is split into words at every character that is not a letter or
   a digit, so `get_author`, `Get-User`, and `user id` have two words each.
   There is no split inside a word, so `GetAuthor` and `HTTPStatus` are one
   word.
2. A word written without a lower-case letter is lower-cased, so the acronyms
   `ID` and `URL` become the words `id` and `url`. Every other word keeps its
   spelling.
3. A type name is upper camel case: the first character of each word is
   upper-cased and the words are joined. `authors` becomes `Authors`,
   `get_author` and `GetAuthor` both become `GetAuthor`, and `user_ID` becomes
   `UserId`.
4. A method, record component, or parameter name is lower camel case: the upper
   camel form's leading run of upper-case letters is lower-cased. A run of two
   or more letters that is followed by a lower-case letter keeps its last letter
   upper-case, because that letter starts the next word. So `created_at` becomes
   `createdAt`, `GetAuthor` becomes `getAuthor`, `HTTPStatus` becomes
   `httpStatus`, `HTTP2Status` becomes `http2Status`, and `GetHTTPStatus`
   becomes `getHTTPStatus`.
5. A name that would start with a digit is prefixed with `_`, so the query
   `1st_query` generates the result record `_1stQueryResult`.
6. A SQL name with no letter and no digit at all, such as `_`, `***`, or `$`,
   has no Java name and ends the run:

   ```text
   sqlcj: Invalid query group 'User' in /home/dev/project/sql/queries.sql: SQL name '***' of query 'ListUsers' has no letter or digit to generate a Java name from
   ```

   An enum label is rejected the same way, and so are two labels of one enum
   type that generate one constant:

   ```text
   sqlcj: Invalid query group 'Stage' in /home/dev/project/sql/queries.sql: Label '***' of enum type 'stage_setting' has no letter or digit to generate a Java constant from
   sqlcj: Invalid query group 'Stage' in /home/dev/project/sql/queries.sql: Labels 'in progress' and 'in-progress' of enum type 'stage_setting' generate the same constant IN_PROGRESS
   ```

The rules are applied as follows:

- the repository type is the upper camel form of `sql[].name` followed by
  `Repository`, so `author_admin` generates `AuthorAdminRepository`,
- a result record is the upper camel form of the query name followed by
  `Result`, so `get_author` generates `GetAuthorResult`,
- a row record is the upper camel form of the table name followed by `Row`, so
  the table `authors` generates `AuthorsRow`. Row names are normalized, never
  singularized. A row record is a top-level type of `<java.package>.rows`,
  generated once per table into its own file and imported and shared by every
  repository of the same `java.package` that returns or embeds that row,
- a result component that holds one table's complete row is named after the name
  its query source exposes, which is the source's alias or its table name as
  written, by the same rules every other component follows, so
  `SELECT u.*, p.* FROM users u JOIN profiles p ON p.user_id = u.id` generates
  the components `u` and `p` and `SELECT users.*, COUNT(*) AS users FROM users`
  generates `users1` and `users2`,
- an enum type is the upper camel form of its PostgreSQL name, so
  `stage_setting` generates `StageSetting`. It is a top-level type of
  `<java.package>.enums`, generated once per enum type into its own file, and
  only for an enum type a query reads or binds,
- an enum constant is the label's words, upper-cased and joined with `_`, so the
  labels `in progress` and `in-progress` both generate `IN_PROGRESS`, the label
  `InProgress`, which is one word, generates `INPROGRESS`, and the label `2fast`
  generates `_2FAST`,
- a method is the lower camel form of the query name, so `get_author` generates
  `getAuthor`,
- a row-mapper field is the method name followed by `RowMapper`, and the mapper
  of a row record is the lower camel form of the row type followed by `Mapper`,
  so `AuthorsRow` generates `authorsRowMapper`. A repository generates that
  field only for a row one of its queries returns whole, because an embedded row
  is built inside the mapper of the result that holds it,
- record components and method parameters are the lower camel form of the column
  name or projection alias, so `created_at` generates `createdAt`,
- a parameter group's record is the upper camel form of the group name, nested
  in the repository, and its method parameter is the lower camel form of that
  name. Its components and its builder's setters are the lower camel
  forms of the group's fields. So `:search_criteria.created_at` generates the
  record `SearchCriteria`, the parameter `searchCriteria`, and the component
  and setter `createdAt`; see
  [Parameter groups](queries.md#parameter-groups),
- a query's parameter record is the upper camel form of the query name followed
  by `Params`, nested in the repository. Its components and its builder's
  setters are the lower camel forms of the query's parameters, so a
  `:batchexec` query `record_article_views` generates the record
  `RecordArticleViewsParams` and the component and setter `articleId`. The
  method of a query that carries the `params` option takes that record as its
  one parameter, named `params` after the option itself; see
  [One record for a query's parameters](queries.md#one-record-for-a-querys-parameters).

Generated names also avoid names that Java or the generated source already uses:

- a method, record component, or parameter that would be a Java keyword or one
  of the literals `true`, `false`, and `null` is suffixed with `_`, so a query
  named `Class` generates the record `ClassResult` and the method `class_`, and
  a column named `class` generates the component `class_`,
- a method name also avoids the inherited `Object` method names, so a query
  named `ToString` generates the method `toString_`,
- record components avoid inherited `Object` method names, and a component of a
  record that nests a builder also avoids `build` and `builder`, which that
  builder takes, so such a component becomes `build1` or `builder1`,
- method parameters avoid the generator-owned name `executor` and every
  row-mapper field name of the repository, including the mappers of its row
  records,
- a row record's mapper field yields to the mapper of a query that generates its
  own, using the same numeric suffixes, so a query named `Authors` keeps
  `authorsRowMapper` while the row record of the table `authors` uses
  `authorsRowMapper1`.

Method parameters and record components are disambiguated inside their own
generated method or record, in logical parameter order and selected-column
order, using the suffixes `1`, `2`, and so on. Two parameters resolved from the
column `id` become `id1` and `id2`; the columns `user id` and `user-id` both
convert to `userId` and become the components `userId1` and `userId2`; and a
component that would be an inherited `Object` method name, such as `hashCode`,
becomes `hashCode1`.

A projection alias is the name of its result component, so
`SELECT u.id AS user_id, p.id AS profile_id` generates the components `userId`
and `profileId` instead of two disambiguated `id` components.

The generated row mapper reads each result column by its one-based position in
the selected-column list, so renaming a component never changes which column it
reads, and identically named columns selected from different query sources stay
distinct. A component holding one table's complete row reads that table's
columns at the consecutive positions its wildcard selected them at.

### Repository method collisions

Two queries of one entry that generate the same method name are rejected instead
of being renamed, because a repository method is a name the application calls.
The diagnostic names both queries:

```text
sqlcj: Invalid query group 'User' in /home/dev/project/sql/queries.sql: Queries 'get_author' and 'GetAuthor' generate the same repository method 'getAuthor'
```

Two queries of one entry whose nested result types differ only by case are
rejected for the same reason, because those class files are one path on a
case-insensitive filesystem:

```text
sqlcj: Invalid query group 'User' in /home/dev/project/sql/queries.sql: Queries 'GetUser' and 'getuser' generate result types that differ only by case: GetUserResult and GetuserResult
```

Two tables whose row records are equal ignoring case are rejected on the same
grounds, naming both tables and both row types. Because a row record belongs to
the generated tree of the whole configuration, the two tables may come from one
entry or from two:

```text
sqlcj: Invalid query group 'User' in /home/dev/project/sql/queries.sql: Tables 'user_data' and 'userdata' generate row types that are equal ignoring case: UserDataRow and UserdataRow
```

Two enum types whose Java enums are equal ignoring case, and an enum type whose
Java enum is equal ignoring case to a repository, row record, or nested result
record of the same configuration, are rejected on the same grounds, in either
generation order. The three subpackages separate the generated files, not their
simple names: a generated simple name stays unique across the whole generated
tree, whichever of the subpackages holds it:

```text
sqlcj: Invalid query group 'Stage' in /home/dev/project/sql/queries.sql: Enum types 'stage_setting' and 'stagesetting' generate enum types that are equal ignoring case: StageSetting and Stagesetting
sqlcj: Invalid query group 'Stage' in /home/dev/project/sql/queries.sql: Enum type 'users_row' generates UsersRow, which is equal ignoring case to the generated type UsersRow
```

### Row record collisions

Two entries of one package that return or embed the complete row of one table
generate one row record, so they must define that table alike: the analyzed row
columns must have the same names, types, and nullability, in the same order.
Otherwise, the run ends, naming the entry that defined the table first:

```text
sqlcj: Invalid query group 'Library' in /home/dev/project/sql/library.sql: Table 'authors' differs from its definition in query group 'Author', which generates the same row type AuthorsRow
```

Two entries that use one enum type must define its labels alike for the same
reason, because the package generates one Java enum for it:

```text
sqlcj: Invalid query group 'Library' in /home/dev/project/sql/library.sql: Enum type 'stage_setting' differs from its definition in query group 'Author', which generates the same enum type StageSetting
```

A cross-entry failure is reported against the later entry in configuration
order and, like every generation failure, ends the run before any file is
written.

### Generated path collisions

Two entries whose repository files resolve to the same path, or to paths that
differ only by case and are therefore not portable, are rejected before any file
of the run is written, so existing output is not overwritten. Two entry names
that differ only by the case of their first character, such as `User` and
`user`, generate one repository name and collide as the same path:

```text
sqlcj: Duplicate generated file for repositories 'User' and 'user': generated/repositories/UserRepository.java
sqlcj: Generated file paths for repositories 'UserData' and 'Userdata' differ only by case: generated/repositories/UserDataRepository.java and generated/repositories/UserdataRepository.java
```

## Diagnostics

A configuration file that cannot be found or chosen, invalid configuration,
unreadable SQL sources, an edited output manifest, and output that cannot be
written or cleaned up make `sqlcj generate` print a single message on standard
error and exit with status `1`. The message names the configuration file or the
directory searched and, when available, the offending field, value, source
path, or output path. It ends with the fact that explains the failure, such as
the reason the filesystem reports or the problem the YAML parser reports with
its line and column:

```text
sqlcj: Cannot find configuration file: /home/dev/project: neither sqlcj.yaml nor sqlcj.yml exists
sqlcj: Conflicting configuration files: /home/dev/project/sqlcj.yaml and /home/dev/project/sqlcj.yml: remove one or pass --config
sqlcj: Cannot read configuration file: /home/dev/project/sqlcj.yaml: No such file or directory
sqlcj: Malformed configuration file: /home/dev/project/sqlcj.yaml: expected <block end>, but found '<block mapping start>' at line 2, column 3
sqlcj: Invalid configuration in /home/dev/project/sqlcj.yaml: 'java.package' value 'dev.class.generated' is not a valid Java package name
sqlcj: Cannot read queries source: /home/dev/project/sql/missing.sql: No such file or directory
sqlcj: Cannot create output directory: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/repositories: Not a directory
sqlcj: Cannot write generated file: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/repositories/UsersRepository.java: Permission denied
sqlcj: Cannot read output manifest: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/sqlcj-manifest.txt: Permission denied
sqlcj: Edited output manifest: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/sqlcj-manifest.txt: no '# config: ' line comes before its first entry; restore it, or delete it together with the files it lists
sqlcj: Cannot read existing output file: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/repositories/UsersRepository.java: Permission denied
sqlcj: Package 'dev.example.generated' in output directory /home/dev/project/target/generated-sources/sqlcj is generated by configuration /home/dev/project/sqlcj-library.yaml; give this configuration another java.package or java.out
sqlcj: Cannot overwrite a file sqlcj did not generate: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/repositories/UsersRepository.java; delete it to let sqlcj generate it
sqlcj: Cannot delete stale generated file: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/repositories/OrdersRepository.java: Permission denied
sqlcj: Cannot write output manifest: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/sqlcj-manifest.txt: Permission denied
```

## Generated Output and Failures

Every configured entry is loaded, analyzed, and generated before the run writes
its first file. A configuration, source, schema, query, generated-path,
edited-manifest, package-ownership, or hand-written-file failure therefore ends
the run without writing any file, and output from an earlier successful run is
left unchanged.

A configuration failure, an unreadable source, and a schema failure end the run
at once, because the work that follows them depends on what they failed to
produce. A schema failure reports the rejected queries of the entries analyzed
before it and then itself. A rejected query does not end the run: every query of
every entry is analyzed, and every rejected query is reported, one diagnostic
each, in configuration order and then header-line order. The checks that follow
analysis, such as the repository-method, row-record, enum, and generated-path
collisions, run only when every query compiled, and still end the run at their
first failure. Every diagnostic that names a source line begins with the
location `<absolute path>:<line>: `; a diagnostic that names no line, every
configuration diagnostic included, keeps its own form.

Writing itself is not transactional. The files of a successful compilation are
written one after another, each created or truncated in place, so a filesystem
failure part-way through can leave a mixture of newly written files and files
from a previous run. sqlcj does not remove or roll back files it has already
written.

A filesystem failure while writing ends the run with one diagnostic naming the
output directory or generated file it could not write and exit status `1`. The
files the run had already written stay in place.

A successful run records what it generated in `sqlcj-manifest.txt` inside the
directory of its `java.package`, such as
`target/generated-sources/sqlcj/dev/example/generated/sqlcj-manifest.txt`. The
manifest is a UTF-8 text file that begins with a notice saying what it is:

```text
# Code generated by sqlcj. DO NOT EDIT.
# sqlcj reads this file when it next generates this package: it deletes the
# files listed below that it no longer generates, and it refuses to generate
# this package from any configuration file other than the one named below.
# This file is safe to delete only together with the files it lists, for
# example with the whole output directory.
# config: ../../../sqlcj.yaml
dev/example/generated/enums/BookFormat.java
dev/example/generated/repositories/UsersRepository.java
dev/example/generated/rows/UsersRow.java
```

The line under the notice names the configuration file that owns the package,
as `# config: ` and that file's path relative to `java.out`, with `/` between
its name elements. Every line after it is one generated file, repositories, row
records, and enums alike, as a path relative to `java.out`, sorted, one per
line. The next successful run of that package deletes the files the previous
manifest listed that it did not generate itself. So a renamed or removed
configuration entry leaves no stale repository behind, and a row record no
entry returns anymore, and an enum no entry uses anymore, are deleted too.

A manifest is read by one rule, whichever sqlcj wrote it: the owning
configuration is the first `# config: ` line that comes before the first entry,
every other line beginning `#` is ignored wherever it stands, and every other
line is an entry. A manifest a sqlcj before this one wrote, its owner line
first and without the notice, is therefore read as it always was, and rewritten
with the notice.

Only a file that begins with the generated-code notice
`// Code generated by sqlcj. DO NOT EDIT.` is deleted or overwritten, so an
entry added to a manifest by hand cannot cost a file sqlcj did not write.

sqlcj writes no manifest without an owner line, so a manifest that has none
before its first entry was edited. The run ends before anything is written:

```text
sqlcj: Edited output manifest: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/sqlcj-manifest.txt: no '# config: ' line comes before its first entry; restore it, or delete it together with the files it lists
```

Deleting the manifest alone loses no other file, but it loses what the manifest
knows: the files earlier runs generated and this one does not are no longer
cleaned up, and the next run does not check which configuration owns the
package. Delete it together with the files it lists, for example with the whole
output directory.

One package of one output directory belongs to one configuration file. A run
whose package manifest names another configuration file is refused before
anything is written, because the two configurations would share the package's
`rows` and `enums` subpackages:

```text
sqlcj: Package 'dev.example.generated' in output directory /home/dev/project/target/generated-sources/sqlcj is generated by configuration /home/dev/project/sqlcj-library.yaml; give this configuration another java.package or java.out
```

The owner is recorded relative to `java.out`, so the same configuration file
run from any working directory, or on another machine, owns the same package.
Configurations with different `java.package` values may share one `java.out`:
each one cleans up its own package alone.

A file sqlcj did not generate is never overwritten. Before the first write,
every generated path must either hold nothing or hold a file that begins with
the generated-code notice `// Code generated by sqlcj. DO NOT EDIT.`, whether
or not the package's previous manifest lists it. The first path that does not,
in generation order, ends the run:

```text
sqlcj: Cannot overwrite a file sqlcj did not generate: /home/dev/project/target/generated-sources/sqlcj/dev/example/generated/repositories/UsersRepository.java; delete it to let sqlcj generate it
```

Deleting that file is how a generated path is taken back: the next run writes
it. There is no option or flag that overwrites it.

Cleanup is deliberately narrow:

- A file no previous manifest listed is never deleted, so a hand-written file in
  one of the generated packages survives, and so does output written before the
  first manifest existed. Such output is still replaced where this run generates
  it again, because it carries the generated-code notice.
- A listed file that does not carry the generated-code notice is never deleted
  either, so a file a reader took over, and a file an entry added by hand names,
  survive. Where this run generates that path again, it ends with
  `Cannot overwrite a file sqlcj did not generate` instead.
- No directory is deleted, so a package directory stays in place after the
  repository inside it is removed.
- Changing `java.out` or `java.package` leaves the previous directory, its
  files, and its manifest untouched, because cleanup only reads the manifest of
  the package it generates into.
- The `sqlcj-manifest.txt` that a sqlcj before this one wrote at the root of
  `java.out` is neither read nor deleted. It is safe to delete by hand; the
  files it lists are replaced where this run generates them again.
- A run that fails while writing a generated file, deleting a stale one, or
  writing the manifest leaves the previous manifest in place, so the next
  successful run cleans up the files it still lists.
