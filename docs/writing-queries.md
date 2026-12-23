# Writing queries

A query file is plain SQL in which every statement carries a sqlcj header. The
header names the query and its cardinality; the SQL stays yours, and the
database executes the statement the file writes. This page states what sqlcj
accepts, how a placeholder becomes a typed Java parameter, and what the
generated API looks like.

The examples use one entry named `Task` over this schema:

```sql
CREATE TYPE task_status AS ENUM ('open', 'in_progress', 'done');

CREATE TABLE projects
(
    id   BIGSERIAL PRIMARY KEY,
    name TEXT NOT NULL
);

CREATE TABLE tasks
(
    id          BIGSERIAL PRIMARY KEY,
    project_id  BIGINT      NOT NULL REFERENCES projects (id),
    title       TEXT        NOT NULL,
    status      task_status NOT NULL,
    priority    SMALLINT    NOT NULL,
    assignee_id BIGINT
);

CREATE TABLE task_audit
(
    id      BIGSERIAL PRIMARY KEY,
    task_id BIGINT NOT NULL REFERENCES tasks (id),
    action  TEXT   NOT NULL
);
```

## Accepted query forms

```sql
-- name: GetTask :one
-- Reads one task by id.
SELECT *
FROM tasks
WHERE id = :id;

-- name: CloseTask :exec
UPDATE tasks
SET status = 'done'
WHERE id = :id;
```

- A header line starts with `-- name:`, then the query name, then the
  annotation, and may carry one option after it. A query owns every following
  line up to the next header, its trailing `;` included.
- The lines directly under the header that begin with `--` are the query's
  comment, up to the first line that does not. They become the generated
  method's Javadoc and stay in the executed statement.
- Query order inside a file is the order of the generated methods, and a query
  name is unique inside its own file.
- An unparsable header, an unknown annotation, an unknown option, a duplicate
  name, and a header without SQL each reject their own query alone, so one run
  reports every mistake in the file.

| Annotation | Accepted statement | Returns |
| --- | --- | --- |
| `:one` | `SELECT`, or a write with `RETURNING` | the result, raising `QueryCardinalityException` for no row and for several |
| `:optional` | `SELECT`, or a write with `RETURNING` | `Optional`, raising `QueryCardinalityException` for several |
| `:many` | `SELECT`, or a write with `RETURNING` | `List`, empty when nothing matched |
| `:exec` | `INSERT`, `UPDATE`, `DELETE` without `RETURNING` | the `int` affected-row count |
| `:batchexec` | the same statements, executed once per batched row | `int[]`, one count per row |

A read may use:

- a `FROM` item that is a table or view of the entry's schema, a `WITH` name in
  scope, or a subquery, each optionally aliased and optionally `LATERAL`, and
  `INNER`, `LEFT`, `RIGHT`, `FULL`, and `CROSS` joins of them; a `SELECT` may
  also omit `FROM`;
- a `FROM` item that is an `unnest` of one or more arrays, which is one column
  per array of that array's element type, each always nullable, written under a
  required alias and an optional column list, such as
  `unnest(:ids::bigint[], :titles::text[]) AS t(id, title)`; its arguments read
  the sources written before it with or without `LATERAL`, and one array without
  a column list takes the alias as its column name;
- a `FROM` item that calls `generate_series`, `jsonb_array_elements`, or
  `jsonb_array_elements_text`, written under the same alias rules, such as
  `generate_series(:first::integer, :last::integer) AS s(n)`:
  - a `generate_series` is one non-null column, named by the alias without a
    column list. Over `integer`, `bigint`, or `numeric` bounds, with an optional
    step, it is the widest type of its arguments. Over `timestamp` or
    `timestamptz` bounds with an `interval` step it is `timestamptz` where either
    bound is, and `timestamp` otherwise. An untyped literal such as `'1 day'` may
    stand beside a typed bound, and `date` bounds need a cast;
  - a `jsonb_array_elements` is one non-null `jsonb` column, a JSON `null`
    element included, and a `jsonb_array_elements_text` one nullable `text`
    column, which reads a JSON `null` as `null`. Each takes one `jsonb` argument,
    and a `json` one needs a cast. The column is named `value` whatever the alias
    is, so an element is read as `t.value`, or under the name a column list gives
    it, as in `jsonb_array_elements(doc -> 'items') AS t(item)`, and never as `t`
    itself;
- a projection of direct columns, of `*` or `qualifier.*`, of a literal and of a
  boolean expression under an alias, which need no cast — a number, a string,
  `true`, and `false`, and `=`, `<>`, `<`, `>`, `<=`, `>=`, the
  regular-expression matches `~`, `~*`, `!~`, and `!~*`, the JSONB and array
  operators `?`, `?|`, `?&`, `@>`, `<@`, and `&&`, `IS [NOT] NULL`,
  `IS [NOT] DISTINCT FROM`, `[NOT] IN`, `[NOT] LIKE` and `ILIKE`, `BETWEEN`,
  `AND`, `OR`, `NOT`, `ANY` and `ALL`, and `EXISTS` and `IN (SELECT ...)`, each
  non-null exactly where PostgreSQL returns no `NULL` for it — of a `||` of two
  text values, which is `text`, of a `CASE` whose results state one type, and of
  a scalar subquery of one column, which is that column's type and always
  nullable, each also under an alias and without a cast — of the JSON reads
  `->>` and `#>>` on a JSON value, which are `text`, of `->` and `#>` on a
  `jsonb` value, which are `jsonb`, and of `unnest` of an array column, which is
  that column's element type, each always nullable and under an alias — of a
  call of `length`, `md5`, `abs`, `round`, `concat`, `split_part`,
  `regexp_replace`, `to_char`, `extract`, `current_date`, `nullif`, `to_jsonb`,
  `jsonb_build_object`, `jsonb_agg`, `array_length`, or `cardinality` of the
  arguments PostgreSQL 16 defines it for, which is that call's own type and
  nullness, again without a cast — a catalogue call, and an `EXISTS (...)`
  written as the whole item, need no alias at all: each takes the name
  PostgreSQL 16 gives its column, such as `btrim` for `trim(label)` and
  `exists` for the `EXISTS`, and needs an alias only where another result
  column of the same projection already has that name — and of every other
  expression whose type a cast and an alias state, such as
  `count(*)::bigint AS total`;
- a `WHERE` clause combining `=`, `<>`, `>`, `>=`, `<`, `<=`, `IN` with a fixed
  list, `LIKE` and `ILIKE`, the regular-expression matches `~`, `~*`, `!~`, and
  `!~*`, `BETWEEN`, `IS NULL`, `IS DISTINCT FROM`, `= ANY` with one list
  parameter, and a placeholder written `= ANY` or `<> ALL` an array column,
  joined by `AND`, `OR`, `NOT`, and parentheses, with `EXISTS` and
  `IN (SELECT ...)` subqueries;
- `ORDER BY` over direct columns, `LIMIT` and `OFFSET`, `UNION`, `INTERSECT`,
  and `EXCEPT`, and a `WITH` list, `RECURSIVE` included.

A write targets exactly one table of the entry's schema:

| Statement | Accepted shape |
| --- | --- |
| `INSERT` | an explicit column list and a row source — `VALUES` rows or a `SELECT` — writing one value per column by position, with an optional `ON CONFLICT` clause |
| `UPDATE` | `SET` assignments of one direct column each, with an optional `FROM` clause of added sources and an optional `WHERE` using the read predicates |
| `DELETE` | one target table, with an optional `USING` clause and an optional `WHERE` using the read predicates |

A write may end in `RETURNING *`, `RETURNING <target>.*`, or a column list,
which is what makes it a `:one`, `:optional`, or `:many` query.

Everything else is either rejected with a diagnostic or carried into the
executed SQL unanalyzed, and only the forms above are contract; see
[What is unsupported](reference/supported-sql.md#what-is-unsupported).

## Parameters

A query writes its parameters either as PostgreSQL `$N` placeholders or as
`:name` placeholders, and one query uses one of the two forms; mixing them is
rejected, and so is an anonymous `?`. A named placeholder is a colon followed
directly by a name of ASCII letters, digits, and underscores that does not start
with a digit, compared exactly as written, so `:term` and `:Term` are two
parameters and `:limit` and `:user` are ordinary names. Each distinct index or
name is one parameter, numbered by its first textual occurrence, and bound at
every position it is written at.

- The Java type of a placeholder is the type of the column it is compared with,
  assigned to, or inserted into, and a `LIMIT` or `OFFSET` placeholder is an
  `Integer`. A placeholder written `:p = ANY(column)` or `:p <> ALL(column)` of
  an array column is that column's element type instead, because PostgreSQL
  compares the bound value with one element.
- A placeholder written as the direct operand of `::type` or
  `CAST(... AS type)` is typed by that cast instead, wherever it stands. A
  named cast placeholder keeps its own name; an indexed one keeps the name of
  the column whose value it is, or its clause's name, and is otherwise
  `param<N>`.
- One typed occurrence types the others, so one cast per parameter is enough.
  At an occurrence that neither a clause nor a cast types, sqlcj writes the
  parameter's PostgreSQL type at the placeholder, so
  `(:search::text IS NULL OR title ILIKE '%' || :search || '%')` executes as
  `(?::text IS NULL OR title ILIKE '%' || ?::text || '%')`.
- A placeholder no clause, cast, or other occurrence types is rejected, naming
  the expression it stands in, rather than left untyped.
- A `:` written directly before a name inside a subscript is an array slice, as
  in `a[1:n]` and `a[:n]`, so a placeholder subscript is written `a[(:i)]` or
  `a[$1]`.
- **Logical order** is the order of the generated method's parameters: index
  order for `$N`, first-occurrence order for `:name`. **Textual order** is the
  JDBC binding order. The two differ whenever the SQL writes a later parameter
  first, as `UPDATE tasks SET title = :title WHERE id = :id` does not and
  `SET title = $2 WHERE id = $1` does.

The statement the database executes opens with the comment
`/* sqlcj <Repository>.<method> */`, which names the method that ran it, and
otherwise differs from the written statement only at its placeholders, at the
type sqlcj writes at an otherwise untyped occurrence, at the columns each
wildcard expands to, and at each JSONB key-existence operator `?`, `?|`, and
`?&`, which is written doubled for the driver. sqlcj assembles no SQL at run
time.

### Parameter nullness

A parameter is nullable exactly where the query gives a `null` argument a
meaning, and every other parameter is non-null. A `null` passed to a non-null
parameter raises `NullPointerException` before the statement runs, with the
message
`Parameter '<parameter>' of query '<QueryName>' in <Repository> must not be
null`.

A parameter is nullable when any occurrence of it is

- the tested value of `IS NULL` or `IS NOT NULL`, as `:search` is in
  `(:search::text IS NULL OR title ILIKE '%' || :search || '%')`,
- either side of `IS DISTINCT FROM` or `IS NOT DISTINCT FROM`,
- an argument of an unqualified `COALESCE` or `NULLIF`, or
- the whole value written into a nullable column by `INSERT ... VALUES`,
  `UPDATE ... SET`, or `ON CONFLICT ... DO UPDATE SET`.

Every other position is non-null: a compared value, a `LIKE` pattern, an `IN`
or `= ANY` list, a `LIMIT` or `OFFSET` value, a sort key read by a `CASE`, and a
value written into a `NOT NULL` column, whatever default that column declares. A
list parameter is non-null while its elements stay nullable, as in
`List<@Nullable Long>`, because a SQL array may hold a `NULL` element.

The same rule decides the components of every generated record, whose compact
constructor and whose builder's `build()` both reject a `null` for a non-null
component with that same message.

## One record per query: the `params` option

The `params` option, written as the header's third token, asks for a query's
parameters as one generated record instead of a parameter list. It rewrites no
placeholder:

```sql
-- name: CreateTask :one params
INSERT INTO tasks (project_id, title, status, priority, assignee_id)
VALUES (:projectId, :title, :status, :priority, :assigneeId)
RETURNING *;
```

The method becomes `TasksRow createTask(CreateTaskParams params)`, and the
nested record holds the query's parameters in logical order, named, typed, and
null-marked exactly as the positional method's parameters would be:

```java
public record CreateTaskParams(
    Long projectId,
    String title,
    TaskStatus status,
    Short priority,
    @Nullable Long assigneeId
) {
    // the compact constructor that rejects a null, and the nested builder
}
```

It is built by its canonical constructor or by the builder it nests, and the
method rejects a `null` record itself:

```java
TasksRow task = tasks.createTask(
    TaskRepository.CreateTaskParams.builder()
            .projectId(1L)
            .title("Write the page")
            .status(TaskStatus.OPEN)
            .priority((short) 2)
            .build()
);
```

The option is rejected on a `:batchexec` query, which already takes one record
per row, on a query that binds no parameter, and on a query that uses a
parameter group.

## Parameter groups

A **parameter group** shares one record across the queries of an entry. A named
placeholder may name one group and one field of it, written
`:<group>.<field>`, so the values that belong together are passed as one object:

```sql
-- name: ListProjectTasks :many
SELECT *
FROM tasks
WHERE project_id = :projectId
ORDER BY id
LIMIT :page.size OFFSET :page.offset;
```

Each group a query uses becomes one method parameter, named in lower camel case
after the group and typed by a record the repository nests, named in upper camel
case after it. The record's components are the group's fields, typed and
null-marked as a plain placeholder of the same use would be:

```java
public record Page(
    Integer size,
    Integer offset
) {
    // the compact constructor that rejects a null, and the nested builder
}
```

`ListProjectTasks` therefore generates
`List<TasksRow> listProjectTasks(Long projectId, Page page)`, and the call is
`tasks.listProjectTasks(1L, new Page(20, 0))`.

- A group placeholder is a named placeholder, so it may stand beside `:name`
  placeholders, and a `$N` placeholder beside either is the rejected mixing of
  the two forms.
- One group is one record per repository. Every query of the entry that uses the
  group must give it the same fields, in any order, agreeing in Java type and in
  nullness; a query that uses it differently is rejected at its own header,
  naming the defining query.
- A group record nests the same builder a `params` record does, and a field left
  unset or set to `null` raises `NullPointerException` where the record is built:
  `Field 'size' of TaskRepository.Page must not be null`.
- The group form accepts one group and one field and nothing else, so `:a.b.c`,
  `: a . b`, and `:"a".b` stay rejected.

The option and a group solve different problems: the option gives one query its
own wide input, and a group gives several queries one shared value.

## Criteria queries

A **criteria query** filters by criteria the caller may leave out: one static
statement serves every combination, because a `null` argument switches its own
criterion off. Each criterion is one predicate guarded by a null test of its own
parameter:

```sql
-- name: SearchTasks :many
SELECT *
FROM tasks
WHERE project_id = :projectId
  AND (:search::text IS NULL OR title ILIKE '%' || :search || '%')
  AND (:statuses IS NULL OR status = ANY (:statuses))
  AND (:assigneeId IS NULL OR assignee_id = :assigneeId)
  AND (:maxPriority IS NULL OR priority <= :maxPriority)
ORDER BY CASE WHEN :sort::text = 'title' THEN title END, id
LIMIT :page.size OFFSET :page.offset;

-- name: CountSearchedTasks :one
SELECT COUNT(*) AS total
FROM tasks
WHERE project_id = :projectId
  AND (:search::text IS NULL OR title ILIKE '%' || :search || '%')
  AND (:statuses IS NULL OR status = ANY (:statuses))
  AND (:assigneeId IS NULL OR assignee_id = :assigneeId)
  AND (:maxPriority IS NULL OR priority <= :maxPriority);
```

- A search criterion needs the one cast such a query needs, because no clause
  types a placeholder inside a computed pattern.
- A list criterion guards the list itself, so a `null` list switches the
  criterion off rather than matching no row.
- A required filter, here the owning project, is written unguarded beside them.
- The sort key is an `ORDER BY` placeholder cast once and read by a `CASE` per
  accepted value, with a trailing column for a stable order. Nothing tests it
  for null, so it is a non-null parameter.
- The matching count repeats the same `WHERE` text in a query of its own,
  unsorted and unpaged, so both queries take the criteria in one order.

The two generate

```java
public List<TasksRow> searchTasks(
    Long projectId,
    @Nullable String search,
    @Nullable List<@Nullable TaskStatus> statuses,
    @Nullable Long assigneeId,
    @Nullable Short maxPriority,
    String sort,
    Page page
);

public Long countSearchedTasks(
    Long projectId,
    @Nullable String search,
    @Nullable List<@Nullable TaskStatus> statuses,
    @Nullable Long assigneeId,
    @Nullable Short maxPriority
);
```

so `tasks.searchTasks(1L, null, null, null, null, "title", new Page(20, 0))`
asks for the first page of a project's tasks and
`tasks.searchTasks(1L, "page", List.of(TaskStatus.OPEN), null, (short) 5,
"title", new Page(20, 0))` narrows it. The criteria may be written as a group of
their own, so that both queries take one record.

Because the statement is one text whatever criteria it carries, PostgreSQL may
reuse a plan it made for another combination. That is PostgreSQL's own
behavior rather than something sqlcj guarantees: it sets no driver or session
option, and `plan_cache_mode = force_custom_plan` or pgjdbc's
`prepareThreshold=0` keeps every execution planned with its own values.

## Batch writes

A write without `RETURNING` may be declared `:batchexec` to run once per row of
one list, as a single JDBC batch:

```sql
-- name: InsertTasks :batchexec
INSERT INTO tasks (project_id, title, status, priority)
VALUES (:projectId, :title, :status, :priority);
```

It generates the nested record `InsertTasksParams(Long projectId, String title,
TaskStatus status, Short priority)` and the method
`int[] insertTasks(List<InsertTasksParams> batch)`:

```java
int[] counts = tasks.insertTasks(List.of(
    new InsertTasksParams(1L, "Review the page", TaskStatus.OPEN, (short) 1),
    new InsertTasksParams(1L, "Publish the page", TaskStatus.OPEN, (short) 3)
));
```

The statement is analyzed exactly as the `:exec` form, so its parameters, types,
and binding order are the same. The method returns the count the driver reported
for each element, in the order of the list and unchanged, so it may hold
`Statement.SUCCESS_NO_INFO` for an element whose count the driver does not
report. An empty list executes nothing and returns an empty array, a `null` list
or element raises `NullPointerException` before anything runs, and a batch takes
part in whatever transaction surrounds it.

An `:exec` insert over an `unnest` of parallel arrays writes many rows as one
statement instead, taking one list per column:

```sql
-- name: ImportTasks :exec
INSERT INTO tasks (project_id, title, status, priority)
SELECT *
FROM unnest(:projectIds::bigint[], :titles::text[],
            :statuses::task_status[], :priorities::smallint[])
         AS t(project_id, title, status, priority);
```

It generates `int importTasks(List<@Nullable Long> projectIds,
List<@Nullable String> titles, List<@Nullable TaskStatus> statuses,
List<@Nullable Short> priorities)`:

```java
int count = tasks.importTasks(
    List.of(1L, 1L),
    List.of("Review the page", "Publish the page"),
    List.of(TaskStatus.OPEN, TaskStatus.OPEN),
    List.of((short) 1, (short) 3)
);
```

Each list is bound as one server array, and each array placeholder needs its
cast. The elements at one position of the lists are one row.

The bulk insert fits when:

- the write is an insert that should be one statement however many rows it
  writes;
- the total count is enough, or the written rows are wanted back: declared
  `:many` with `RETURNING`, which a batch rejects, it returns them;
- the caller holds one list per column. The lists must have equal lengths,
  because PostgreSQL fills a shorter one with `NULL`;
- the database may be what rejects a null. The elements are nullable, so a
  `null` for a `NOT NULL` column fails in the database rather than before the
  statement runs.

`:batchexec` fits when:

- each row's values should stay together, in one record whose nulls are checked
  before anything runs;
- the count of each row is needed rather than their total;
- the write is an `UPDATE` or a `DELETE`, or any other write without
  `RETURNING`;
- a row holds an array itself, which `unnest` would expand into its elements.

## Generated Java

An entry's package is its own `java.package` when it states one, and the
top-level `java.package` otherwise. Each entry generates one `final` repository
class in the `repositories` subpackage of its package, named
`<sql[].name>Repository`, holding one method per query of its query file. Two
sibling subpackages hold the types the entries of that package share: `rows`
holds one `<TableName>Row` record per table whose complete row an entry returns
or embeds, and `enums` one Java enum per enum type a query reads or binds. No
Java type is generated into the entry's package itself, and the three subpackage
names are fixed.

The `Task` entry of this page generates, in outline:

```java
public final class TaskRepository {                 // @GeneratedRepository
    public TaskRepository(QueryExecutor executor);

    public record CreateTaskParams(...);            // the params option
    public record Page(Integer size, Integer offset);   // the parameter group
    public record InsertTasksParams(...);           // one batched execution

    public TasksRow createTask(CreateTaskParams params);
    public TasksRow getTask(Long id);
    public List<TasksRow> listProjectTasks(Long projectId, Page page);
    public List<TasksRow> searchTasks(...);
    public Long countSearchedTasks(...);
    public int closeTask(Long id);
    public int[] insertTasks(List<InsertTasksParams> batch);
    public int importTasks(List<@Nullable Long> projectIds, List<@Nullable String> titles,
                           List<@Nullable TaskStatus> statuses, List<@Nullable Short> priorities);
}

public record TasksRow(Long id, Long projectId, String title, TaskStatus status,
                       Short priority, @Nullable Long assigneeId) { }

public enum TaskStatus { OPEN, IN_PROGRESS, DONE }  // value(), fromValue(String)
```

- Every generated file begins with `// Code generated by sqlcj. DO NOT EDIT.`,
  which carries no version, timestamp, or path of its own; the one path a
  generated file holds is each method's `Defined at <path>:<line>`, written
  relative to the configuration file. Every repository carries the
  `@GeneratedRepository` marker, which the
  [Spring Boot starter](spring-boot.md) registers by; a row record and an enum
  do not.
- A method name is the lower camel form of the query name, and methods appear
  in query-source order.
- A `:one`, `:optional`, or `:many` query that returns one table's complete row
  returns that table's `<TableName>Row`. A query whose result is one column that
  cannot be NULL returns that column's own type, which is why
  `countSearchedTasks` returns `Long`. Every other read generates a nested
  `<QueryName>Result` record whose components follow the selected-column order
  and are named after each alias or column.
- A column of an enum type is read and bound as the generated enum, and a
  one-dimensional array column as a `List<T>`; see
  [PostgreSQL types](reference/postgresql-types.md#type-table).
- Each generated method passes the repository's class name and the query's name
  to the executor, so every runtime failure names the query the application
  called.
- Every generated type, method, and record carries Javadoc: the query's comment,
  its SQL, `Defined at <path>:<line>`, and one tag per parameter, result, and
  raised exception.

### Your own Java types

A type override makes generated code use a class of the application, such as a
`UserId` instead of a `Long`. For this table and query:

```sql
CREATE TABLE users
(
    id   BIGSERIAL PRIMARY KEY,
    name TEXT NOT NULL
);
```

```sql
-- name: GetUser :one
SELECT *
FROM users
WHERE id = :id;
```

name the column, the Java type, and its converter in `sqlcj.yaml`:

```yaml
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
  overrides:
    - column: users.id
      javaType: com.example.app.UserId
      converter: com.example.app.UserIdConverter
```

Write both classes in `src/main/java`:

```java
package com.example.app;

public record UserId(long value) {
}
```

```java
package com.example.app;

import org.sqlcj.runtime.type.ValueConverter;

public final class UserIdConverter implements ValueConverter<Long, UserId> {
    @Override
    public UserId fromDatabase(Long value) {
        return new UserId(value);
    }

    @Override
    public Long toDatabase(UserId value) {
        return value.value();
    }
}
```

The generated repository then takes and returns a `UserId`:

```java
UsersRow user = userRepository.getUser(new UserId(1));
UserId id = user.id();
```

- The first type argument of `ValueConverter` is the Java type sqlcj uses
  without the override, listed under
  [PostgreSQL types](reference/postgresql-types.md#type-table): `Long` for a
  `BIGINT`, `String` for a `JSONB`, and the generated enum for an enum type. For
  an array it is the element's type.
- A converter never receives `null` and must not return it. A SQL `NULL` stays
  `null` without a conversion.
- A converter needs a public no-argument constructor. Each repository creates
  one instance and shares it between threads, so it must be thread-safe.
- Generation rejects an unknown type, an unknown column, and a malformed class
  name. It runs before your classes are compiled, so a missing class or a
  converter of the wrong types is reported by `javac`, in the generated file.

[Type overrides](reference/postgresql-types.md#type-overrides) states what an
override reaches.

### One package per domain

An application split into domains can generate each domain's persistence code
into that domain's own package. In a hexagonal layout that is the package of the
persistence adapter:

```yaml
version: "1"
sql:
  - name: Project
    schema: sql/migrations
    queries: sql/project.sql
    java:
      package: com.example.app.project.adapter.persistence
  - name: Task
    schema: sql/migrations
    queries: sql/task.sql
    java:
      package: com.example.app.task.adapter.persistence
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

With `sql/project.sql` returning complete `projects` rows and `sql/task.sql`
complete `tasks` rows, one run generates:

```text
target/generated-sources/sqlcj/com/example/app/project/adapter/persistence/repositories/ProjectRepository.java
target/generated-sources/sqlcj/com/example/app/project/adapter/persistence/rows/ProjectsRow.java
target/generated-sources/sqlcj/com/example/app/project/adapter/persistence/sqlcj-manifest.txt
target/generated-sources/sqlcj/com/example/app/task/adapter/persistence/enums/TaskStatus.java
target/generated-sources/sqlcj/com/example/app/task/adapter/persistence/repositories/TaskRepository.java
target/generated-sources/sqlcj/com/example/app/task/adapter/persistence/rows/TasksRow.java
target/generated-sources/sqlcj/com/example/app/task/adapter/persistence/sqlcj-manifest.txt
```

- The top-level `java.package` stays required. Here every entry states its own,
  so nothing is generated into `com.example.app.db`. There is one `java.out`,
  which receives every package.
- Entries of equal packages share their row records and enums. A table returned
  in two packages gives two row types, one in each, and an enum type two enums.
- A package may not equal or lie inside the `repositories`, `rows`, or `enums`
  subpackage of another entry's package, and two packages may not differ only by
  case.
- Moving an entry to another package, or removing it, deletes the generated
  files it leaves behind on the next run.
- Every generated type is `public`, so sqlcj does not keep a domain from using
  another's rows. Keeping them inside their adapter, and mapping them to the
  domain's own types there, is the project's rule to enforce.
- A runtime failure names the repository class without its package, so equally
  named repositories of two packages read alike in its message.

## Transactions

`JdbcTransactions` runs a unit of work on one connection inside one
transaction. It hands the callback a `JdbcTransaction` carrying the
application's executor bound to that connection, so the repositories the
callback builds over `transaction.executor()` take part in the same
transaction:

```java
package com.example.app;

import com.example.app.db.repositories.TaskRepository;
import com.example.app.db.repositories.TaskRepository.CreateTaskParams;
import com.example.app.db.rows.TasksRow;
import org.sqlcj.runtime.JdbcTransactions;

public final class TaskService {

    private final JdbcTransactions transactions;

    public TaskService(JdbcTransactions transactions) {
        this.transactions = transactions;
    }

    public TasksRow createAndClose(CreateTaskParams params) {
        return transactions.inTransaction(transaction -> {
            TaskRepository tasks = new TaskRepository(transaction.executor());

            TasksRow task = tasks.createTask(params);

            tasks.closeTask(task.id());

            return tasks.getTask(task.id());
        });
    }
}
```

- `new JdbcTransactions(dataSource)` is the whole setup. A normal return commits
  and `inTransaction` returns the callback's value; `useTransaction` is the same
  for a callback that returns nothing.
- Any exception or error the callback throws rolls the transaction back and is
  rethrown unchanged, as the same instance, so a checked exception the callback
  declares stays its own type.
- A failure to begin raises `TransactionException`, and a failure to commit
  raises the type its SQLSTATE names — `TransactionConflictException` for a
  serialization failure or a deadlock — so one retry loop catches a conflict
  reported at a statement and at the `COMMIT` alike.
- Each call uses its own connection, so a call made inside another call's
  callback is an independent transaction. Anything else a transaction may need,
  such as an isolation level, a savepoint, or a `SET LOCAL`, is applied by the
  application on a connection it owns, with repositories bound over
  `new JdbcQueryExecutor(connection)`.
- Inside a Spring-managed transaction this helper is not used: the starter's
  executor already joins that transaction; see
  [Spring Boot](spring-boot.md#transactions).

## Hand-written SQL beside generated code

A query sqlcj does not support stays available: `QueryExecutor` is the same
interface the generated methods call, so hand-written SQL runs through it, with
the same parameters, mapper, and transaction. Passing a repository and query
name keeps a failure as well named as a generated one:

```java
    public long createAudited(CreateTaskParams params) {
        return transactions.inTransaction(transaction -> {
            QueryExecutor executor = transaction.executor();

            TasksRow task = new TaskRepository(executor).createTask(params);

            executor.execute(
                "TaskService",
                "InsertAudit",
                "INSERT INTO task_audit (task_id, action) VALUES (?, ?)",
                Arrays.asList(task.id(), "created")
            );

            return executor.queryOne(
                "TaskService",
                "CountAudits",
                "SELECT count(*) FROM task_audit WHERE task_id = ?",
                Collections.singletonList(task.id()),
                resultSet -> resultSet.getLong(1)
            );
        });
    }
```

The generated write and both hand-written statements are one transaction, which
is committed together and rolled back together. A unit of work that needs JDBC
itself uses `transaction.connection()` instead, which is the same connection.

## Decorating the executor

Because every generated operation goes through `QueryExecutor`, one decorator
observes them all. It needs the five methods of the interface, and it sees the
repository, the query, the SQL, and the arguments of each call:

```java
package com.example.app;

import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.RowMapper;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

public final class TimedQueryExecutor implements QueryExecutor {

    private final QueryExecutor delegate;

    public TimedQueryExecutor(QueryExecutor delegate) {
        this.delegate = delegate;
    }

    @Override
    public <T> T queryOne(String repository, String query, String sql,
            List<? extends @Nullable Object> parameters, RowMapper<T> mapper) {
        return timed(repository, query, () -> delegate.queryOne(repository, query, sql, parameters, mapper));
    }

    @Override
    public <T> Optional<T> queryOptional(String repository, String query, String sql,
            List<? extends @Nullable Object> parameters, RowMapper<T> mapper) {
        return timed(repository, query, () -> delegate.queryOptional(repository, query, sql, parameters, mapper));
    }

    @Override
    public <T> List<T> queryMany(String repository, String query, String sql,
            List<? extends @Nullable Object> parameters, RowMapper<T> mapper) {
        return timed(repository, query, () -> delegate.queryMany(repository, query, sql, parameters, mapper));
    }

    @Override
    public int execute(String repository, String query, String sql,
            List<? extends @Nullable Object> parameters) {
        return timed(repository, query, () -> delegate.execute(repository, query, sql, parameters));
    }

    @Override
    public int[] executeBatch(String repository, String query, String sql,
            List<? extends List<? extends @Nullable Object>> batch) {
        return timed(repository, query, () -> delegate.executeBatch(repository, query, sql, batch));
    }

    private <T> T timed(String repository, String query, Supplier<T> operation) {
        long started = System.nanoTime();

        try {
            return operation.get();
        } finally {
            System.out.printf("%s.%s took %d us%n", repository, query, (System.nanoTime() - started) / 1000);
        }
    }
}
```

Build the repositories over the decorator,
`new TaskRepository(new TimedQueryExecutor(new JdbcQueryExecutor(dataSource)))`,
and give `JdbcTransactions` the same decoration, so a transaction keeps it:

```java
JdbcTransactions transactions = new JdbcTransactions(
    dataSource,
    connection -> new TimedQueryExecutor(new JdbcQueryExecutor(connection))
);
```

A metrics decorator is the same class with a timer instead of the print, and a
logging one records the query name and the arguments it was given.

## Runtime exceptions

Every runtime failure of a generated operation is an
`org.sqlcj.runtime.exception.QueryExecutionException`, whose message names the
query and its repository and whose cause is the driver's `SQLException`. A
failure a SQLSTATE names is one of its subclasses, each named by what went
wrong rather than by the database that reported it:

| Exception | Raised when |
| --- | --- |
| `QueryCardinalityException` | a `:one` read matched no row or several, or an `:optional` read matched several; its cause is `null` |
| `UniqueViolationException` | a unique constraint was violated (`23505`) |
| `ForeignKeyViolationException` | a foreign key was violated (`23503`) |
| `NotNullViolationException` | a `NOT NULL` column was written `NULL` (`23502`) |
| `CheckViolationException` | a `CHECK` constraint was violated (`23514`) |
| `ConstraintViolationException` | their parent, and any other violation of SQLSTATE class `23` |
| `TransactionConflictException` | a serialization failure or a deadlock (`40001`, `40P01`) |
| `QueryTimeoutException` | the statement was cancelled or timed out |
| `UnmappableValueException` | a value read back cannot be represented by the generated API |
| `TransactionException` | `JdbcTransactions` could not begin, commit, roll back, or release its connection |

`QueryExecutionException` itself covers every failure no subclass names, and
`sqlState()` reports the code behind it, or `null` when the cause is no
`SQLException`. A column the schema states `NOT NULL` that the database returns
as SQL `NULL` fails where it is read, as a plain `QueryExecutionException` whose
`sqlState()` is `null`, because no database reported it.

A `null` argument for a non-null parameter is a `NullPointerException` raised
before anything executes; see [Parameter nullness](#parameter-nullness). Under
the Spring Boot starter these failures arrive as Spring's own
`DataAccessException` instead; see
[Spring Boot](spring-boot.md#spring-exceptions).

## Testing against PostgreSQL

A generated repository is an ordinary object over a `QueryExecutor`, so an
integration test builds it over a container's `DataSource` and asserts the
generated API:

```java
package com.example.app;

import com.example.app.db.enums.TaskStatus;
import com.example.app.db.repositories.TaskRepository;
import com.example.app.db.repositories.TaskRepository.CreateTaskParams;
import com.example.app.db.repositories.TaskRepository.Page;
import com.example.app.db.rows.TasksRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.exception.ForeignKeyViolationException;
import org.sqlcj.runtime.exception.QueryCardinalityException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TaskRepositoryIntegrationTest {

    private static PostgreSQLContainer<?> postgres;

    private static TaskRepository tasks;

    @BeforeAll
    static void startDatabase() throws Exception {
        postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

        postgres.start();

        PGSimpleDataSource dataSource = new PGSimpleDataSource();

        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());

        migrate(dataSource);

        tasks = new TaskRepository(new JdbcQueryExecutor(dataSource));
    }

    @AfterAll
    static void stopDatabase() {
        postgres.stop();
    }

    @Test
    void writesAndReadsTasks() {
        TasksRow task = tasks.createTask(
            new CreateTaskParams(1L, "Write the page", TaskStatus.OPEN, (short) 2, null)
        );

        assertEquals(task, tasks.getTask(task.id()));
        assertEquals(1, tasks.closeTask(task.id()));
        assertEquals(TaskStatus.DONE, tasks.getTask(task.id()).status());
        assertEquals(1, tasks.listProjectTasks(1L, new Page(10, 0)).size());
    }

    @Test
    void failsTheWayTheRuntimeStates() {
        assertThrows(QueryCardinalityException.class, () -> tasks.getTask(-1L));
        assertThrows(
            ForeignKeyViolationException.class,
            () -> tasks.createTask(new CreateTaskParams(-1L, "No project", TaskStatus.OPEN, (short) 1, null))
        );
    }

    private static void migrate(DataSource dataSource) throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()
        ) {
            for (Path migration : List.of(Path.of("sql/migrations/V1__create_projects_and_tasks.sql"))) {
                statement.execute(Files.readString(migration));
            }

            statement.execute("INSERT INTO projects (id, name) VALUES (1, 'Docs')");
        }
    }
}
```

The migration files the compiler read are the ones the test applies, in the same
order, which is what keeps the schema sqlcj compiled against and the schema the
test runs on the same. A migration tool does this as well: Flyway's
`locations("filesystem:sql/migrations")` reads the same directory.

## Testing over a hand-written `QueryExecutor`

A test that needs no database keeps the real repository and replaces the
executor. `QueryExecutor` has one method per operation shape, and each receives
the repository's name, the query's name, the SQL, and the arguments in binding
order, so the recorded calls are the generated calls themselves:

```java
package com.example.app;

import com.example.app.db.enums.TaskStatus;
import com.example.app.db.repositories.TaskRepository;
import com.example.app.db.repositories.TaskRepository.CreateTaskParams;
import com.example.app.db.rows.TasksRow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.RowMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TaskRepositoryExecutorTest {

    /** Records every call instead of running SQL, and returns canned rows. */
    static final class RecordingExecutor implements QueryExecutor {

        final List<String> calls = new ArrayList<>();

        private final TasksRow row;

        RecordingExecutor(TasksRow row) {
            this.row = row;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T queryOne(String repository, String query, String sql,
                List<? extends @Nullable Object> parameters, RowMapper<T> mapper) {
            calls.add(query + " " + parameters);

            return (T) row;
        }

        @Override
        public <T> Optional<T> queryOptional(String repository, String query, String sql,
                List<? extends @Nullable Object> parameters, RowMapper<T> mapper) {
            throw new UnsupportedOperationException(query);
        }

        @Override
        public <T> List<T> queryMany(String repository, String query, String sql,
                List<? extends @Nullable Object> parameters, RowMapper<T> mapper) {
            throw new UnsupportedOperationException(query);
        }

        @Override
        public int execute(String repository, String query, String sql,
                List<? extends @Nullable Object> parameters) {
            calls.add(query + " " + parameters);

            return 1;
        }

        @Override
        public int[] executeBatch(String repository, String query, String sql,
                List<? extends List<? extends @Nullable Object>> batch) {
            throw new UnsupportedOperationException(query);
        }
    }

    @Test
    void bindsWhatEachQueryWrites() {
        TasksRow stored = new TasksRow(7L, 1L, "Write the page", TaskStatus.DONE, (short) 2, null);

        RecordingExecutor executor = new RecordingExecutor(stored);

        TaskRepository tasks = new TaskRepository(executor);

        TasksRow task = tasks.createTask(
            new CreateTaskParams(1L, "Write the page", TaskStatus.OPEN, (short) 2, null)
        );

        assertEquals(stored, task);
        assertEquals(1, tasks.closeTask(task.id()));
        assertEquals(
            List.of(
                "CreateTask [1, Write the page, UntypedText[value=open], 2, null]",
                "CloseTask [7]"
            ),
            executor.calls
        );
    }
}
```

A reading method also receives the `RowMapper` the repository generated. A
mapper maps a `java.sql.ResultSet`, so an executor that returns canned rows
ignores it and returns the row it was given, which costs one unchecked cast. The
methods the test does not expect raise `UnsupportedOperationException` naming
the query, so an unplanned call fails loudly. The recorded arguments are what
the runtime would bind, which is why an enum label arrives wrapped in
`UntypedText`: the driver must type it from its placeholder rather than as
`varchar`.
