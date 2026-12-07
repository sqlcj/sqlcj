# Quickstart

This walkthrough builds a small Maven application that reads and writes two
PostgreSQL tables through sqlcj-generated Java. Every file is listed in full, so
the steps can be followed from an empty directory.

The finished project uses only the packaged sqlcj artifacts: it imports
`org.sqlcj:sqlcj-bom`, generates during its own build with
`org.sqlcj:sqlcj-maven-plugin`, and depends on `org.sqlcj:sqlcj-runtime`, which
the generated code calls. The sqlcj source tree is never on the application's
classpath.

Sections 1 to 11 build that application on the runtime alone. Section 12 then
builds a second application from the same configuration, the same SQL, and the
same database, on the `org.sqlcj:sqlcj-spring-boot-starter` instead, where
Spring Boot owns the data source and the transactions. Section 13 builds the
plain application once more in Gradle, which generates through the packaged
command line tool.

## 1. Prerequisites

- A full JDK 17 or later on the `PATH`.
- Maven 3.8.7 or any later 3.x release, for sections 1 to 12. The sqlcj plugin,
  bill of materials, runtime, and starter those sections use are verified on
  3.8.7, 3.9.16, and 3.10.2.
- Gradle 8.14.8 or 9.9.3, for section 13 alone, which are the Gradle releases
  its generation recipe is verified on.
- Docker, or another way to reach a PostgreSQL 16 server.

## 2. Get the sqlcj artifacts

sqlcj has no public release yet, so the artifacts are not downloadable from
Maven Central or any other repository. Build them once from a clone of the sqlcj
repository:

```bash
mvn -f /path/to/sqlcj/pom.xml -DskipTests install
```

That command installs all five sqlcj artifacts at `0.1.0-SNAPSHOT` into the
local Maven repository, where the projects below resolve them like any other
dependency:

- `org.sqlcj:sqlcj-runtime`, the dependency of generated code;
- `org.sqlcj:sqlcj-spring-boot-starter`, which the Spring Boot application of
  section 12 uses in its place;
- `org.sqlcj:sqlcj-maven-plugin`, which generates inside a Maven build;
- `org.sqlcj:sqlcj-compiler`, the compiler and its command line tool, which the
  Gradle build of section 13 runs;
- `org.sqlcj:sqlcj-bom`, the bill of materials that holds the other four at one
  version.

Nothing is copied into the new project: there is no `tools` directory and no
JAR to keep in step by hand.

One project uses one sqlcj version. The generator and the runtime the generated
code calls must be that same version, so each project below names it once, in
one property: `sqlcj.version` in a POM, `sqlcjVersion` in `gradle.properties`.
The imported bill of materials and the generator both take it. The Maven
plugin checks the runtime the project resolved before it generates anything,
and refuses a mismatch:

```text
[ERROR] sqlcj: The project uses sqlcj-runtime 0.0.1, but sqlcj-maven-plugin is 0.1.0-SNAPSHOT; use one sqlcj version for both, for example by importing org.sqlcj:sqlcj-bom 0.1.0-SNAPSHOT and setting the plugin to the same version
```

## 3. Create the project layout

```text
my-app/
├── pom.xml
├── sqlcj.yaml
├── sql/
│   ├── migrations/
│   │   ├── V1__create_authors_and_books.sql
│   │   └── V2__add_author_created_at_and_book_index.sql
│   └── queries.sql
└── src/main/java/com/example/app/App.java
```

```bash
mkdir -p my-app/sql/migrations my-app/src/main/java/com/example/app
cd my-app
```

## 4. `pom.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>my-app</artifactId>
    <version>1.0.0-SNAPSHOT</version>

    <properties>
        <maven.compiler.release>17</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <sqlcj.version>0.1.0-SNAPSHOT</sqlcj.version>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.sqlcj</groupId>
                <artifactId>sqlcj-bom</artifactId>
                <version>${sqlcj.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <dependency>
            <groupId>org.sqlcj</groupId>
            <artifactId>sqlcj-runtime</artifactId>
        </dependency>
        <dependency>
            <groupId>org.postgresql</groupId>
            <artifactId>postgresql</artifactId>
            <version>42.7.14</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!--
                The goal runs in the 'generate-sources' phase and registers its
                output directory as a source root of the project, so the
                compiler needs no configuration of its own.
            -->
            <plugin>
                <groupId>org.sqlcj</groupId>
                <artifactId>sqlcj-maven-plugin</artifactId>
                <version>${sqlcj.version}</version>
                <executions>
                    <execution>
                        <goals>
                            <goal>generate</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId>
                <version>3.15.0</version>
            </plugin>
            <plugin>
                <groupId>org.codehaus.mojo</groupId>
                <artifactId>exec-maven-plugin</artifactId>
                <version>3.6.3</version>
                <configuration>
                    <mainClass>com.example.app.App</mainClass>
                </configuration>
            </plugin>
        </plugins>
    </build>
</project>
```

Three details matter:

- The imported `org.sqlcj:sqlcj-bom` decides the version of every sqlcj
  dependency, so `sqlcj-runtime` is declared without one and `sqlcj.version` is
  the project's single sqlcj version. The runtime is the application's only
  sqlcj dependency: its one dependency is `org.jspecify:jspecify`, the
  annotation-only artifact the runtime and the generated sources state their
  nullness with, while the compiler, YAML, and SQL-parser libraries stay inside
  the plugin.
- `sqlcj-maven-plugin`'s `generate` goal runs in the `generate-sources` phase,
  so the one execution above generates before the project is compiled, and the
  goal registers the configured `java.out` directory as a compile source root
  of the project. No other declaration names the generated directory, and the
  compiler plugin is configured with nothing.
- `maven-compiler-plugin` is pinned at `3.15.0`, and 3.8.1 or later is what
  this project needs: from that version on, the plugin records the sources it
  compiled and deletes the classes of a source that is gone, which is what
  makes a `mvn clean` of its own unnecessary after a repository stops being
  generated; see section 10. Maven 3.8.7 binds `3.1` by default, so the version
  is pinned rather than left out.

## 5. `sqlcj.yaml`

```yaml
version: "1"
sql:
  - name: Author
    schema: sql/migrations
    queries: sql/queries.sql
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

`sql[].name` is the identity of the query group. It names the generated
repository, so the entry above generates one `AuthorRepository` holding every
query of `sql/queries.sql`.

The `generate` goal reads whichever of `sqlcj.yaml` and `sqlcj.yml` exists in
the project's base directory, the directory of its `pom.xml`, wherever `mvn`
itself is run from, and the relative paths above are resolved against the
directory that contains the file. Holding both names is an error, so this
project keeps only `sqlcj.yaml`. A project that keeps its configuration
elsewhere, or holds more than one, names the file with the goal's `configFile`
parameter, or on the command line with `-Dsqlcj.config`, resolved against that
same base directory. Generated output belongs under `target`, which keeps the
build directory the only place a build writes. See
[Configuration](configuration.md) for the full file format.

## 6. `sql/migrations`

The configured schema is a migration directory rather than one snapshot file.
sqlcj reads its files; it never runs them.

`sql/migrations/V1__create_authors_and_books.sql`:

```sql
CREATE TABLE authors
(
    id   BIGSERIAL PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    bio  TEXT
);

CREATE TABLE books
(
    id        BIGSERIAL PRIMARY KEY,
    author_id BIGINT       NOT NULL REFERENCES authors (id),
    title     VARCHAR(255) NOT NULL
);
```

`sql/migrations/V2__add_author_created_at_and_book_index.sql`:

```sql
ALTER TABLE authors ADD COLUMN created_at TIMESTAMP;

CREATE INDEX books_author_id_idx ON books (author_id);
```

A directory named by `sql[].schema` is read in Flyway version order, so `V1`
comes before `V2` no matter how the filesystem lists the two files. The
statements of both files build one schema model: `V2` applies its
`ALTER TABLE ... ADD COLUMN` to the `authors` table `V1` created, appending
`created_at` after `bio`, and its `CREATE INDEX` is accepted and ignored,
because an index changes no column the queries can read. The modeled tables are
therefore exactly the two tables the queries use, with `authors` carrying `id`,
`name`, `bio`, and `created_at` in that order.

See [`sql[].schema`](configuration.md#sqlschema) for the directory and ordering
rules, [Ordered Table DDL](postgresql.md#ordered-table-ddl) for the statements
that update an already modeled table, and
[Ignored Statements](postgresql.md#ignored-statements) for the statements that
are accepted without changing the model. The accepted column types and
`CREATE TABLE` constructs are listed in
[PostgreSQL Support](postgresql.md).

## 7. `sql/queries.sql`

```sql
-- name: CreateAuthor :one
INSERT INTO authors (name, bio)
VALUES ($1, $2)
RETURNING *;

-- name: GetAuthor :one
SELECT *
FROM authors
WHERE id = $1;

-- name: FindAuthor :optional
SELECT *
FROM authors
WHERE id = $1;

-- name: ListAuthors :many
SELECT *
FROM authors
ORDER BY id;

-- name: UpdateAuthorBio :exec
UPDATE authors
SET bio = $2
WHERE id = $1;

-- name: DeleteAuthor :exec
DELETE
FROM authors
WHERE id = $1;

-- name: SearchAuthors :many
SELECT *
FROM authors
WHERE name ILIKE $1
ORDER BY id;

-- name: CountAuthors :one
SELECT COUNT(*) AS total
FROM authors;

-- name: ListAuthorPage :many
SELECT *
FROM authors
ORDER BY id
LIMIT $1 OFFSET $2;

-- name: CreateBook :exec
INSERT INTO books (author_id, title)
VALUES ($1, $2);

-- name: ListAuthorBooks :many
SELECT a.name, b.title
FROM authors a
LEFT JOIN books b ON b.author_id = a.id
ORDER BY a.id, b.id;
```

All eleven queries become methods of the one generated `AuthorRepository`:
`createAuthor`, `getAuthor`, `findAuthor`, `listAuthors`, `updateAuthorBio`,
`deleteAuthor`, `searchAuthors`, `countAuthors`, `listAuthorPage`, `createBook`,
and `listAuthorBooks`. `CreateAuthor`, `GetAuthor`, `FindAuthor`, `ListAuthors`,
`SearchAuthors`, and `ListAuthorPage` each return one complete `authors` row, so
all six share the record `AuthorsRow`, generated once into
`com.example.app.db.rows` from the schema's column order and imported by the
repository, which `sqlcj.yaml` generates into
`com.example.app.db.repositories`. Another entry of the same `java.package`
that returns the full `authors` row would return that same record. A
query whose result is one column that cannot be NULL returns that column's
value, so `countAuthors()` returns the non-null `Long` count itself. A query
with another result shape, such as a partial projection or a `RETURNING`
column list, generates a nested `AuthorRepository.<QueryName>Result` record
instead: `ListAuthorBooks` generates
`ListAuthorBooksResult` with the components `name` and `title`, where `title` is
`null` for an author that the left-joined `books` table does not match.

`GetAuthor` and `FindAuthor` read the same row by the same key and differ only
in cardinality: `getAuthor` returns `AuthorsRow` and requires exactly one row,
while `findAuthor` returns `Optional<AuthorsRow>` and accepts none. The full
query contract is documented in [Queries](queries.md).

## 8. `src/main/java/com/example/app/App.java`

```java
package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.rows.AuthorsRow;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.JdbcTransactions;
import org.sqlcj.runtime.QueryCardinalityException;
import org.sqlcj.runtime.QueryExecutor;

import javax.sql.DataSource;
import java.util.Optional;

public final class App {

    public static void main(String[] args) {
        DataSource dataSource = dataSource();

        JdbcTransactions transactions = new JdbcTransactions(dataSource);

        QueryExecutor executor = new JdbcQueryExecutor(dataSource);

        AuthorRepository authors = new AuthorRepository(executor);

        AuthorsRow created = authors.createAuthor("Ada Lovelace", "First programmer");

        System.out.println("created: " + created.id() + " " + created.name());

        AuthorsRow read = authors.getAuthor(created.id());

        System.out.println("read: " + read.name() + " / " + read.bio());

        int updatedRows = authors.updateAuthorBio(created.id(), "Mathematician");

        System.out.println("updated rows: " + updatedRows);

        for (AuthorsRow author : authors.listAuthors()) {
            System.out.println("listed: " + author.id() + " " + author.name());
        }

        Optional<AuthorsRow> missing = authors.findAuthor(-1L);

        System.out.println("missing row: " + missing.isPresent());

        try {
            authors.getAuthor(-1L);
        } catch (QueryCardinalityException e) {
            System.out.println("missing row rejected: " + e.getMessage());
        }

        Long committedId = transactions.inTransaction(transaction -> {
            AuthorRepository transactionalAuthors = new AuthorRepository(transaction.executor());

            AuthorsRow committed = transactionalAuthors.createAuthor("Grace Hopper", null);

            transactionalAuthors.updateAuthorBio(committed.id(), "Compiler pioneer");

            return committed.id();
        });

        System.out.println("committed: " + authors.getAuthor(committedId).bio());

        try {
            transactions.useTransaction(transaction -> {
                AuthorRepository transactionalAuthors = new AuthorRepository(transaction.executor());

                AuthorsRow discarded = transactionalAuthors.createAuthor("Temporary Author", null);

                transactionalAuthors.updateAuthorBio(discarded.id(), "never stored");

                transactionalAuthors.getAuthor(-1L);
            });
        } catch (QueryCardinalityException e) {
            System.out.println("rolled back: " + authors.searchAuthors("Temporary Author").isEmpty());
        }

        for (AuthorsRow author : authors.searchAuthors("%lovelace%")) {
            System.out.println("searched: " + author.id() + " " + author.name());
        }

        System.out.println("count: " + authors.countAuthors());

        for (AuthorsRow author : authors.listAuthorPage(1, 1)) {
            System.out.println("page: " + author.id() + " " + author.name());
        }

        int bookRows = authors.createBook(committedId, "The Education of a Computer");

        System.out.println("created book rows: " + bookRows);

        for (AuthorRepository.ListAuthorBooksResult book : authors.listAuthorBooks()) {
            System.out.println("book: " + book.name() + " / " + book.title());
        }

        System.out.println("deleted rows: " + authors.deleteAuthor(created.id()));
    }

    private static DataSource dataSource() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();

        dataSource.setUrl("jdbc:postgresql://localhost:5432/quickstart");
        dataSource.setUser("quickstart");
        dataSource.setPassword("quickstart");

        return dataSource;
    }
}
```

One repository instance serves the whole `DataSource`-backed execution context,
and each transaction constructs another repository over the connection the
transaction helper hands its callback. No code constructs a type per query.

## 9. Start PostgreSQL and apply the migrations

```bash
docker run --rm -d --name sqlcj-quickstart \
  -e POSTGRES_DB=quickstart \
  -e POSTGRES_USER=quickstart \
  -e POSTGRES_PASSWORD=quickstart \
  -p 5432:5432 \
  postgres:16-alpine

docker exec -i sqlcj-quickstart psql -U quickstart -d quickstart \
  < sql/migrations/V1__create_authors_and_books.sql
docker exec -i sqlcj-quickstart psql -U quickstart -d quickstart \
  < sql/migrations/V2__add_author_created_at_and_book_index.sql
```

sqlcj reads the migration files and never runs them. Applying them is the job of
the application's migration tool, which is `psql` in the two commands above, run
in the same version order sqlcj reads them in. sqlcj never inspects the live
database, so keeping the migration directory the compiler reads and the database
the application connects to in step is your responsibility.

## 10. Generate, compile, and run

Generation is part of the build, so there are two commands:

```bash
mvn compile
mvn exec:java
```

- `mvn compile` runs the `generate` goal in the `generate-sources` phase and
  then compiles `src/main/java` together with the
  `target/generated-sources/sqlcj` the goal registered. Any lifecycle that
  reaches `generate-sources` does the same, `mvn package` and `mvn test`
  included.
- `mvn clean` is not needed first. sqlcj writes and overwrites its own files
  and deletes a repository its previous run recorded that the current run no
  longer generates, so a renamed or removed `sql` entry leaves no stale
  repository source behind; and Maven Compiler Plugin 3.8.1 or later, which
  this POM pins at 3.15.0, deletes the class of a source that is gone. One
  `mvn compile` therefore generates, drops the stale source, and drops its
  class.
- `-Dsqlcj.skip` skips generation: the goal writes and deletes nothing, still
  registers `java.out` as a source root, and logs `Skipping sqlcj generation`,
  so `mvn compile -Dsqlcj.skip` compiles exactly what an earlier run
  generated.
- Eclipse needs nothing configured either. The plugin carries m2e lifecycle
  metadata that runs `generate` when Eclipse imports or updates the project and
  on a full build, and not on an incremental one, since every run rewrites
  every generated file.

Generation writes one repository per configured entry into the `repositories`
subpackage of `java.package`, one row record per table whose complete row an
entry returns into its `rows` subpackage, plus the manifest that records what it
wrote, in the directory of `java.package`:

```text
target/generated-sources/sqlcj/com/example/app/db/repositories/AuthorRepository.java
target/generated-sources/sqlcj/com/example/app/db/rows/AuthorsRow.java
target/generated-sources/sqlcj/com/example/app/db/sqlcj-manifest.txt
```

`mvn exec:java` prints:

```text
created: 1 Ada Lovelace
read: Ada Lovelace / First programmer
updated rows: 1
listed: 1 Ada Lovelace
missing row: false
missing row rejected: Query 'GetAuthor' in AuthorRepository returned no row; expected exactly one
committed: Compiler pioneer
rolled back: true
searched: 1 Ada Lovelace
count: 2
page: 2 Grace Hopper
created book rows: 1
book: Ada Lovelace / null
book: Grace Hopper / The Education of a Computer
deleted rows: 1
```

That output is the whole MVP contract in one run:

- One `AuthorRepository` instance answers every call, and each generated method
  keeps the types and order of its named query.
- `CreateAuthor` is a `:one` write whose `RETURNING` clause reads back the
  database-generated `BIGSERIAL` identifier as a typed `Long`. It generates
  `createAuthor(String name, @Nullable String bio)`,
  because `authors.name` is `NOT NULL` while `authors.bio` is not, so a `null`
  name fails at once with a `NullPointerException` naming the parameter, the
  query, and the repository, while a `null` bio stores SQL `NULL`. Every
  generated parameter is nullable exactly where the query gives a `null`
  argument a meaning, so `getAuthor(Long id)` and
  `listAuthorPage(Integer limit, Integer offset)` take no `null` either; see
  [Parameter nullness](queries.md#parameter-nullness).
- `GetAuthor` is a `:one` read: it returns the row when exactly one matches, and
  fails with `org.sqlcj.runtime.QueryCardinalityException` naming the query and
  the repository when none matches or several do.
- `FindAuthor` is an `:optional` read of the same row, and returns
  `Optional.empty()` when no row matches, which is how the sample checks for a
  missing or deleted author.
- `ListAuthors` is a `:many` read, and returns an empty list when no row
  matches.
- `SearchAuthors` filters with `name ILIKE $1`, so the pattern is a `String`
  parameter carrying its own `%` wildcards, and PostgreSQL matches it without
  regard to case.
- `CountAuthors` projects an aliased `COUNT(*)` as its only result item, which
  is one column that cannot be NULL, so `countAuthors()` returns that non-null
  `Long` itself and generates no result record.
- `ListAuthorPage` pages with `LIMIT $1 OFFSET $2`, which generates
  `listAuthorPage(Integer limit, Integer offset)`, so asking for one row after
  the first returns the second author alone.
- `ListAuthorBooks` selects one column from each side of a `LEFT JOIN`, so it
  gets its own `ListAuthorBooksResult` record and reads `title` as `null` for
  the author with no book, even though `books.title` is declared `NOT NULL`.
- `UpdateAuthorBio`, `DeleteAuthor`, and `CreateBook` are `:exec` writes and
  return their affected-row counts. `UpdateAuthorBio` also shows that parameter
  order and binding order are different things: `$1` is the first method
  parameter even though `$2` occurs first in the SQL text. `CreateBook` writes
  the schema's other table, so the methods of one query group may span every
  table of its schema.
- The two transactions run generated operations through
  `org.sqlcj.runtime.JdbcTransactions`, which obtains a connection, disables its
  auto-commit, and hands the callback a `JdbcTransaction` carrying the
  application's executor bound to that connection, so the repository the
  callback builds over `transaction.executor()` runs in that transaction. The
  first callback returns normally, so the helper commits both of its writes and
  `inTransaction` returns the new author's id. In the second, the `:one`
  `GetAuthor` read of a missing id fails, so the helper rolls both of its
  writes back and the `QueryCardinalityException` of that read reaches the
  application unchanged.
  [Connection Ownership and Transactions](postgresql.md#connection-ownership-and-transactions)
  documents the helper's commit, rollback, and failure rules, and the
  caller-owned connection an application that needs the connection itself runs
  directly.

## 11. Re-running after a SQL change

After adding a migration under `sql/migrations` or editing `sql/queries.sql`,
one command is the whole sequence again:

```bash
mvn compile
```

Regeneration cleans up after itself. The previous run recorded every file it
wrote in `target/generated-sources/sqlcj/com/example/app/db/sqlcj-manifest.txt`,
so renaming or removing an `sql` entry deletes the repository that entry used to
generate, while a file sqlcj never generated is left alone and never
overwritten. See
[Configuration](configuration.md#generated-output-and-failures) for the full
manifest and cleanup rules.

If a query is invalid, the goal logs one diagnostic per rejected query, each
beginning with the source's absolute path and the query's header line, and
fails the build:

```text
[ERROR] sqlcj: /home/dev/my-app/sql/queries.sql:57: Invalid query 'ListAuthorNames': Cannot infer the type of initcap(name) in SELECT; state it with a cast and an alias, such as initcap(name)::<type> AS <alias>
[ERROR] sqlcj: /home/dev/my-app/sql/queries.sql:72: Invalid query 'ListBookTitles': Cannot infer the type of length(title) in SELECT; state it with a cast and an alias, such as length(title)::<type> AS <alias>
[ERROR] Failed to execute goal org.sqlcj:sqlcj-maven-plugin:0.1.0-SNAPSHOT:generate (default) on project my-app: sqlcj generation failed; see the diagnostics above -> [Help 1]
```

A rejected query does not end the run, so one run reports every rejected query
of every configured entry and the whole set can be fixed before running again.
The `<path>:<line>: ` location is the form IDE terminals and CI log viewers turn
into a link to the file. The goal fails with a message rather than an error, so
Maven reports the mistake in the project's own SQL without a stack trace.

Every configured source is compiled before any file is written, so diagnostics
like these write no new file and leave the previous output in place.

## 12. The Spring Boot path

The same `sqlcj.yaml`, the same SQL, the same plugin, and the same database also
drive a Spring Boot application. There, Spring Boot owns the `DataSource` and
the transactions, and the `org.sqlcj:sqlcj-spring-boot-starter` wires the
generated repository, so the application declares no sqlcj bean of its own.

Empty the two tables the plain run filled, so that this application starts from
the same state it did:

```bash
docker exec -i sqlcj-quickstart psql -U quickstart -d quickstart \
  -c 'TRUNCATE books, authors RESTART IDENTITY'
```

Create the new project beside `my-app`, and copy the configuration and the SQL
into it unchanged:

```bash
cd ..
mkdir -p my-boot-app/src/main/java/com/example/app my-boot-app/src/main/resources
cp -R my-app/sqlcj.yaml my-app/sql my-boot-app/
cd my-boot-app
```

```text
my-boot-app/
├── pom.xml
├── sqlcj.yaml
├── sql/
│   ├── migrations/
│   │   ├── V1__create_authors_and_books.sql
│   │   └── V2__add_author_created_at_and_book_index.sql
│   └── queries.sql
├── src/main/java/com/example/app/App.java
├── src/main/java/com/example/app/LibraryService.java
└── src/main/resources/application.properties
```

`pom.xml`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>my-boot-app</artifactId>
    <version>1.0.0-SNAPSHOT</version>

    <properties>
        <maven.compiler.release>17</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <sqlcj.version>0.1.0-SNAPSHOT</sqlcj.version>
        <spring-boot.version>4.1.2</spring-boot.version>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-dependencies</artifactId>
                <version>${spring-boot.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
            <dependency>
                <groupId>org.sqlcj</groupId>
                <artifactId>sqlcj-bom</artifactId>
                <version>${sqlcj.version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <dependency>
            <groupId>org.sqlcj</groupId>
            <artifactId>sqlcj-spring-boot-starter</artifactId>
        </dependency>
        <dependency>
            <groupId>org.postgresql</groupId>
            <artifactId>postgresql</artifactId>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!--
                The goal runs in the 'generate-sources' phase and registers its
                output directory as a source root of the project, so the
                compiler needs no configuration of its own.
            -->
            <plugin>
                <groupId>org.sqlcj</groupId>
                <artifactId>sqlcj-maven-plugin</artifactId>
                <version>${sqlcj.version}</version>
                <executions>
                    <execution>
                        <goals>
                            <goal>generate</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId>
                <version>3.15.0</version>
            </plugin>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
                <version>${spring-boot.version}</version>
            </plugin>
        </plugins>
    </build>
</project>
```

The starter is the only sqlcj dependency: it brings `sqlcj-runtime`, which the
generated sources compile against, and `spring-boot-starter-jdbc`, which brings
Spring Boot's data source and transaction support. Two bills of materials are
imported, Spring Boot's first and sqlcj's after it, so each decides the versions
of its own artifacts: Spring Boot's every Spring Boot version, the driver's
included, and sqlcj's every sqlcj version, from the same `sqlcj.version`
property the plugin takes. The plugin declares the same single `generate`
execution as before and registers the generated directory itself, and
`spring-boot-maven-plugin` runs the application.

`src/main/resources/application.properties`:

```properties
spring.datasource.url=jdbc:postgresql://localhost:5432/quickstart
spring.datasource.username=quickstart
spring.datasource.password=quickstart
```

`src/main/java/com/example/app/LibraryService.java`:

```java
package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.rows.AuthorsRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LibraryService {

    private final AuthorRepository authors;

    public LibraryService(AuthorRepository authors) {
        this.authors = authors;
    }

    @Transactional
    public AuthorsRow createAuthorWithBook(String name, String bio, String title) {
        AuthorsRow author = authors.createAuthor(name, bio);

        authors.createBook(author.id(), title);

        return author;
    }

    @Transactional
    public void createAuthorWithBookAndFail(String name, String bio, String title) {
        AuthorsRow author = authors.createAuthor(name, bio);

        authors.createBook(author.id(), title);

        throw new RuntimeException("the application rolls this transaction back");
    }
}
```

`AuthorRepository` arrives by constructor injection, and both methods write the
author and that author's book through it. The first returns normally, so its
transaction commits; the second makes the same two writes and then throws, so
its transaction is rolled back.

`src/main/java/com/example/app/App.java`:

```java
package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.rows.AuthorsRow;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class App {

    public static void main(String[] args) {
        try (ConfigurableApplicationContext context = SpringApplication.run(App.class, args)) {
            AuthorRepository authors = context.getBean(AuthorRepository.class);
            LibraryService library = context.getBean(LibraryService.class);

            AuthorsRow outside = authors.createAuthor("Ada Lovelace", "First programmer");

            System.out.println("stored without a transaction: " + outside.id() + " " + outside.name());

            AuthorsRow committed = library.createAuthorWithBook(
                "Grace Hopper",
                "Compiler pioneer",
                "The Education of a Computer"
            );

            System.out.println("committed: " + committed.id() + " " + committed.name());

            for (AuthorRepository.ListAuthorBooksResult book : authors.listAuthorBooks()) {
                System.out.println("book: " + book.name() + " / " + book.title());
            }

            try {
                library.createAuthorWithBookAndFail("Temporary Author", "never stored", "Never Stored");
            } catch (RuntimeException e) {
                System.out.println("rolled back: " + e.getMessage());
            }

            System.out.println("rolled back authors: " + authors.searchAuthors("Temporary Author").size());

            System.out.println("count: " + authors.countAuthors());
        }
    }
}
```

Run it, from the project root:

```bash
mvn spring-boot:run
```

That one command generates, compiles, and runs. The goal reads the copied
`sqlcj.yaml`, so it writes the same `AuthorRepository` into
`com.example.app.db.repositories` and the same `AuthorsRow` into
`com.example.app.db.rows` as before, and the application prints these lines
among Spring Boot's own log lines:

```text
stored without a transaction: 1 Ada Lovelace
committed: 2 Grace Hopper
book: Ada Lovelace / null
book: Grace Hopper / The Education of a Computer
rolled back: the application rolls this transaction back
rolled back authors: 0
count: 2
```

The run shows what the starter does, and what it does not ask for:

- The application declares no sqlcj bean, no `@Import`, and no sqlcj property.
  Its only database configuration is Spring Boot's own `spring.datasource.*`.
- The starter defines one `QueryExecutor` over a transaction-aware view of the
  application's `DataSource`, so the write made straight through the repository
  bean is committed on its own connection, while every write of a
  `@Transactional` method is committed or rolled back with that method's
  transaction. The rolled-back author is gone, which `searchAuthors` reports as
  zero matching rows, and `countAuthors` still counts the two stored authors.
- `AuthorRepository` is registered as a bean because `sqlcj.yaml` generates it
  into `com.example.app.db.repositories`, which is below the `com.example.app`
  package of the `@SpringBootApplication` class.

[Spring](spring.md) documents the starter's rules in full, together with a
generated package outside the application's packages, several databases, and
Spring Framework or Spring Boot 3 without the starter.

## 13. The Gradle build

Gradle has no sqlcj plugin yet, so a Gradle build generates by running the
packaged command line tool, which writes byte-identical output. This section
builds the plain application of sections 1 to 11 a third time, with the same
SQL and the same `App.java`, in a Gradle project beside the other two:

```bash
cd ..
mkdir -p my-gradle-app/src/main/java/com/example/app
cp -R my-app/sql my-gradle-app/
cp my-app/src/main/java/com/example/app/App.java \
  my-gradle-app/src/main/java/com/example/app/
cd my-gradle-app
```

```text
my-gradle-app/
├── build.gradle.kts
├── gradle.properties
├── settings.gradle.kts
├── sqlcj.yaml
├── sql/
│   ├── migrations/
│   │   ├── V1__create_authors_and_books.sql
│   │   └── V2__add_author_created_at_and_book_index.sql
│   └── queries.sql
└── src/main/java/com/example/app/App.java
```

`sqlcj.yaml` is the file of section 5 with Gradle's build directory as its
output:

```yaml
version: "1"
sql:
  - name: Author
    schema: sql/migrations
    queries: sql/queries.sql
java:
  package: com.example.app.db
  out: build/generated-sources/sqlcj
```

`settings.gradle.kts`:

```kotlin
rootProject.name = "my-gradle-app"
```

`gradle.properties`:

```properties
# The one sqlcj version of this project, taken by both the runtime dependency
# and the command line tool through the bill of materials.
sqlcjVersion=0.1.0-SNAPSHOT
```

`build.gradle.kts`:

```kotlin
plugins {
    application
}

repositories {
    exclusiveContent {
        forRepository { mavenLocal() }
        filter { includeGroup("org.sqlcj") }
    }
    mavenCentral()
}

val sqlcjVersion = providers.gradleProperty("sqlcjVersion").get()

// The command line tool runs in a JVM of its own, so it is resolved through a
// configuration of its own and never reaches the application's classpath.
val sqlcj = configurations.create("sqlcj")

dependencies {
    implementation(platform("org.sqlcj:sqlcj-bom:$sqlcjVersion"))
    implementation("org.sqlcj:sqlcj-runtime")
    implementation("org.postgresql:postgresql:42.7.14")

    sqlcj(platform("org.sqlcj:sqlcj-bom:$sqlcjVersion"))
    sqlcj("org.sqlcj:sqlcj-compiler")
}

/*
 * Generation is one task that runs the command line tool over the
 * configuration file beside this one. The configuration file and the SQL it
 * names are the task's inputs, matched by their paths relative to the project,
 * and the 'java.out' directory of that configuration file is its output, so
 * Gradle regenerates when the SQL or the configuration changes and skips
 * generation when neither has. Gradle cannot read 'java.out' from
 * 'sqlcj.yaml', so the task repeats it; a value that disagrees with the
 * configuration file leaves the generated sources out of the compilation.
 */
val generateSqlcj = tasks.register<JavaExec>("generateSqlcj") {
    classpath = sqlcj
    mainClass.set("org.sqlcj.Main")
    args("generate", "--config", "sqlcj.yaml")

    inputs.file("sqlcj.yaml")
        .withPropertyName("sqlcjConfiguration")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("sql")
        .withPropertyName("sqlDirectory")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(layout.buildDirectory.dir("generated-sources/sqlcj"))
}

// The generated directory is a source directory of the main source set, named
// by the task that produces it, so every compilation generates first and the
// compiler needs no configuration of its own.
sourceSets {
    main {
        java.srcDir(generateSqlcj)
    }
}

tasks.compileJava {
    options.release.set(17)
    options.encoding = "UTF-8"
}

application {
    mainClass.set("com.example.app.App")
}
```

The `repositories` block takes `org.sqlcj` from the local Maven repository
alone, because nothing is published yet and section 2 installed the artifacts
there; `exclusiveContent` keeps every other dependency, the driver included,
coming from Maven Central. After publication `mavenCentral()` on its own is
enough, and the whole block becomes `repositories { mavenCentral() }`.

The rest is the Maven project's three details in Gradle's terms. The bill of
materials is imported as a platform, once for the application's own classpath
and once for the `sqlcj` configuration the tool is resolved through, so
`sqlcj-runtime` and `sqlcj-compiler` are both the one version
`gradle.properties` names. `generateSqlcj` runs that tool over `sqlcj.yaml`
and declares the configuration file and the `sql` directory as its inputs, so
Gradle regenerates when either changes and skips generation when neither has.
The generated directory is a source directory of the main source set, named by
the task that produces it, so every compilation generates first.

Gradle cannot read `java.out` from `sqlcj.yaml`, so the task repeats it in its
`outputs.dir`. The two values have to agree: an `outputs.dir` that names another
directory leaves the generated sources out of the compilation.

Empty the two tables the Spring Boot run filled, so that this application starts
from the same state the plain one did:

```bash
docker exec -i sqlcj-quickstart psql -U quickstart -d quickstart \
  -c 'TRUNCATE books, authors RESTART IDENTITY'
```

Then build and run:

```bash
gradle build
gradle run
```

`gradle build` runs `generateSqlcj` and compiles its output with
`src/main/java`, and `gradle run` prints exactly what `mvn exec:java` printed in
section 10:

```text
created: 1 Ada Lovelace
read: Ada Lovelace / First programmer
updated rows: 1
listed: 1 Ada Lovelace
missing row: false
missing row rejected: Query 'GetAuthor' in AuthorRepository returned no row; expected exactly one
committed: Compiler pioneer
rolled back: true
searched: 1 Ada Lovelace
count: 2
page: 2 Grace Hopper
created book rows: 1
book: Ada Lovelace / null
book: Grace Hopper / The Education of a Computer
deleted rows: 1
```

A second `gradle build` that follows no SQL change generates nothing:

```text
> Task :generateSqlcj UP-TO-DATE
```

## 14. Clean up

```bash
docker rm -f sqlcj-quickstart
```

## Next steps

- [Cookbook](cookbook.md) — tested recipes for pagination, criteria search,
  upserts, batch writes, id lists, transactions, duplicate keys, and retried
  conflicts.
- [Testing](testing.md) — testing the two Maven projects above: integration
  tests with Testcontainers and Flyway, in plain JUnit and in Spring Boot, unit
  tests with Mockito and with a hand-written `QueryExecutor`, and coverage with
  JaCoCo.
- [Queries](queries.md) — annotations, supported SQL shapes, parameters, and
  the generated API.
- [Configuration](configuration.md) — `sqlcj.yaml`, multiple source entries, and
  generated naming.
- [PostgreSQL Support](postgresql.md) — column types, nulls, and the runtime
  connection contract.
- [Spring](spring.md) — the Spring Boot starter, a generated package outside
  the application's packages, several databases, and Spring without the
  starter.
