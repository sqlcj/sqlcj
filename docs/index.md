# Getting started

sqlcj is a SQL compiler and type-safe Java code generator for PostgreSQL. You
write a schema snapshot and named SQL queries; sqlcj analyzes them and generates
one readable Java repository per query group, with typed parameters and typed
results, which runs through a small JDBC runtime:

```text
schema + named SQL  ->  sqlcj generate  ->  generated Java  ->  JDBC
```

This page builds one working application from an empty directory.
[Writing queries](writing-queries.md) holds the query contract,
[Spring Boot](spring-boot.md) the starter, and [PostgreSQL](postgresql.md) the
types and the schema input.

## Requirements

- A JDK 17 or later, for the compiler and for the generated code.
- Maven 3.8.7 or any later 3.x release, verified on 3.8.7, 3.9.16, and 3.10.2;
  or Gradle 8.14 or a later 8.x or 9.x release, verified on 8.14.8 and 9.9.3.
- PostgreSQL, reached through the application's own JDBC driver; sqlcj ships
  none. Behavior is verified against PostgreSQL 16.
- Spring Boot 4 for the starter alone, verified on 4.0.9 and 4.1.2.

## 1. Install the artifacts

sqlcj is pre-release at `0.1.0-SNAPSHOT` and nothing is published to Maven
Central or the Gradle Plugin Portal yet, so the artifacts come from a clone:

```bash
git clone https://github.com/sqlcj/sqlcj.git
mvn -f sqlcj/pom.xml -DskipTests install
gradle --project-dir sqlcj/sqlcj-gradle-plugin publishToMavenLocal
```

The first command installs the reactor's artifacts into the local Maven
repository; the second installs the Gradle plugin, a Gradle build of its own
beside them, at that same version. A project resolves them like any other
dependency: `sqlcj-runtime` is the one dependency of generated code, and its own
dependency is `org.jspecify:jspecify` alone, so no compiler, YAML, or SQL-parser
library reaches an application; `sqlcj-maven-plugin` and `sqlcj-gradle-plugin`
generate inside a build; `sqlcj-spring-boot-starter` replaces the runtime under
Spring Boot; `sqlcj-compiler` is the command line tool both plugins run; and
`sqlcj-bom` is the bill of materials. The generator and the runtime must be that
one version, which each plugin checks, so a project states it once as
`sqlcj.version` or `sqlcjVersion`.

## 2. The Maven project

`pom.xml`:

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
        </plugins>
    </build>
</project>
```

The imported bill of materials decides every sqlcj version, so `sqlcj-runtime`
is declared without one. The `generate` goal runs in the `generate-sources`
phase and registers the configured output directory as a compile source root, so
the compiler plugin is configured with nothing; it is pinned because Maven 3.8.7
binds version 3.1, which ignores `maven.compiler.release`.

## 3. `sqlcj.yaml`

Every field but the optional `java.overrides` is here:

```yaml
# The configuration contract version. The one accepted value is "1".
version: "1"
# One entry per query group. Each is analyzed against its own schema.
sql:
  # The group's identity, which names the generated AuthorRepository.
  - name: Author
    # The schema snapshot: one file, a list of files, or a migration directory.
    schema: sql/migrations
    # The file of named queries this group generates its methods from.
    queries: sql/queries.sql
    # The one PostgreSQL schema the entry models. Optional; "public" by default.
    namespace: public
    java:
      # The package this entry generates into. Optional; the top-level
      # java.package by default.
      package: com.example.app.db
# Where and under which package the Java is generated.
java:
  # The root package. The generated types go into its repositories, rows,
  # and enums subpackages.
  package: com.example.app.db
  # The directory that receives those package directories.
  out: target/generated-sources/sqlcj
```

`java.overrides` makes the generated code use Java types of your own:

```yaml
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
  overrides:
    # A PostgreSQL type, or an enum type or a domain of the schema.
    - type: jsonb
      # The Java type to use, and the class that converts to and from it.
      javaType: com.example.app.Json
      converter: com.example.app.JsonConverter
    # Or one table.column, or a list of them, instead of a type.
    - column: [users.id, orders.user_id]
      javaType: com.example.app.UserId
      converter: com.example.app.UserIdConverter
```

An entry's `java` block accepts `overrides` too. The classes it names are the
application's own; [Your own Java types](writing-queries.md#your-own-java-types)
shows how to write them, and [Type overrides](postgresql.md#type-overrides)
states what an override reaches.

The file is named `sqlcj.yaml` or `sqlcj.yml` and lies in the project's base
directory; holding both names, or neither, ends the run with one diagnostic, and
a relative path inside it is resolved against its own directory.

## 4. The schema

`sql/migrations/V1__create_authors_and_books.sql`:

```sql
CREATE TABLE authors
(
    id         BIGSERIAL PRIMARY KEY,
    name       VARCHAR(255) NOT NULL,
    bio        TEXT,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE books
(
    id        BIGSERIAL PRIMARY KEY,
    author_id BIGINT       NOT NULL REFERENCES authors (id),
    title     VARCHAR(255) NOT NULL
);
```

sqlcj reads the schema files and never runs them; applying them stays the job of
the migration tool. A configured directory is read in Flyway version order,
whatever order the filesystem lists it in, and its statements build one schema
model. See [Schema input](postgresql.md#schema-input).

## 5. The queries

`sql/queries.sql`:

```sql
-- name: CreateAuthor :one
-- Stores one author and reads the stored row back.
INSERT INTO authors (name, bio)
VALUES (:name, :bio)
RETURNING *;

-- name: FindAuthor :optional
SELECT *
FROM authors
WHERE id = :id;

-- name: UpdateAuthorBio :exec
UPDATE authors
SET bio = :bio
WHERE id = :id;

-- name: InsertBooks :batchexec
INSERT INTO books (author_id, title)
VALUES (:authorId, :title);

-- name: ListAuthorBooks :many
SELECT a.name, b.title
FROM authors a
         JOIN books b ON b.author_id = a.id
ORDER BY a.id, b.id;
```

Each query's header names it and one of the five annotations, and each `:name`
placeholder names its own method parameter:

- `:one` returns the one row, raising `QueryCardinalityException` otherwise;
- `:optional` returns an `Optional`, empty when nothing matched;
- `:many` returns a `List`, empty when nothing matched;
- `:exec` returns the affected-row count;
- `:batchexec` runs once per element of one list, as one JDBC batch, and returns
  that list of counts.

The rest of the contract is in [Writing queries](writing-queries.md).

## 6. Generate

Generation is part of the build, so `mvn compile` is the whole step. It runs the
`generate` goal in the `generate-sources` phase and compiles `src/main/java`
together with what it wrote. `mvn clean` is not needed first: every run rewrites
its own files and deletes a file its previous run generated and this one does
not, and `mvn compile -Dsqlcj.skip` compiles an earlier run's output without
generating. The command line tool does the same outside a build:

```bash
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar generate
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar generate --config ../my-app/sqlcj.yaml
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar version
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar --help
```

`-h` and `--help` work on every command. `generate` exits with `0` on success
and with `1` after printing one diagnostic per failure, each naming its source
as `<absolute path>:<line>: `. A rejected query does not end the run: every
rejected query of every entry is reported, and the run writes nothing.

Two more commands take the same `--config`, and neither writes a file. `check`
reports what `generate` would report. `diff` lists each file `generate` would
change, as `added`, `changed`, or `removed` and the file's path, which is
normally absolute. The Maven goals do the same:

```bash
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar check
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar diff
mvn sqlcj:check
mvn sqlcj:diff
```

The commands exit with `0` on success or fresh output, `1` on a diagnostic, `2`
on a usage error, and `3` on stale output. `diff` is for a project that commits
`java.out`. Run it before a build that generates, because generating first makes
it clean.

## 7. The generated code

```text
target/generated-sources/sqlcj/com/example/app/db/repositories/AuthorRepository.java
target/generated-sources/sqlcj/com/example/app/db/rows/AuthorsRow.java
target/generated-sources/sqlcj/com/example/app/db/sqlcj-manifest.txt
```

Every generated file opens with `// Code generated by sqlcj. DO NOT EDIT.`, one
repository holds every query of its entry in file order, and the manifest records
what the run wrote. A query that returns a table's complete row returns that
table's shared record, generated once into the `rows` subpackage:

```java
@NullMarked
public record AuthorsRow(
    Long id,
    String name,
    @Nullable String bio,
    OffsetDateTime createdAt
) {
}
```

Its components follow the schema's column order, carry its nullability, and are
named in lower camel case. `AuthorRepository` holds the executor it was
constructed with, one mapper per row shape, and one method per query:

```java
    public AuthorsRow createAuthor(String name, @Nullable String bio) {
        Objects.requireNonNull(name, "Parameter 'name' of query 'CreateAuthor' in AuthorRepository must not be null");

        return executor.queryOne(
                "AuthorRepository",
                "CreateAuthor",
                """
                /* sqlcj AuthorRepository.createAuthor */
                -- Stores one author and reads the stored row back.
                INSERT INTO authors (name, bio)
                VALUES (?, ?)
                RETURNING "authors"."id", "authors"."name", "authors"."bio", "authors"."created_at";""",
                Arrays.<@Nullable Object>asList(name, bio),
                authorsRowMapper
        );
    }
```

Both excerpts leave out the Javadoc every generated type, method, and record
carries, which documents the query's comment, its SQL, where it is defined, and
what the method binds, returns, and raises.
[Generated Java](writing-queries.md#generated-java) states the rest.

## 8. Call it

`src/main/java/com/example/app/App.java`:

```java
package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.repositories.AuthorRepository.InsertBooksParams;
import com.example.app.db.rows.AuthorsRow;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;

import java.util.List;

public final class App {

    public static void main(String[] args) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();

        dataSource.setUrl("jdbc:postgresql://localhost:5432/library");
        dataSource.setUser("library");
        dataSource.setPassword("library");

        AuthorRepository authors = new AuthorRepository(new JdbcQueryExecutor(dataSource));

        AuthorsRow ada = authors.createAuthor("Ada Lovelace", "First programmer");

        authors.updateAuthorBio("Mathematician", ada.id());

        authors.insertBooks(List.of(
            new InsertBooksParams(ada.id(), "Note G"),
            new InsertBooksParams(ada.id(), "Sketch of the Analytical Engine")
        ));

        System.out.println(authors.findAuthor(ada.id()) + " / " + authors.findAuthor(-1L));
        System.out.println(authors.listAuthorBooks());
    }
}
```

One `JdbcQueryExecutor` over the `DataSource` serves one repository, which
answers every call on a connection of its own. `updateAuthorBio` takes
`(bio, id)` because `:bio` is written first: parameters follow first-occurrence
order. Start a database, migrate it, and run it:

```bash
docker run --rm -d --name sqlcj-library -p 5432:5432 -e POSTGRES_DB=library -e POSTGRES_USER=library -e POSTGRES_PASSWORD=library postgres:16-alpine
docker exec -i sqlcj-library psql -U library -d library < sql/migrations/V1__create_authors_and_books.sql
mvn compile exec:java -Dexec.mainClass=com.example.app.App
```

```text
Optional[AuthorsRow[id=1, name=Ada Lovelace, bio=Mathematician, createdAt=2026-12-09T18:05:04.434532Z]] / Optional.empty
[ListAuthorBooksResult[name=Ada Lovelace, title=Note G], ListAuthorBooksResult[name=Ada Lovelace, title=Sketch of the Analytical Engine]]
```

## 9. Gradle instead of Maven

A Gradle project generates by applying the `org.sqlcj` plugin, over the same
`sqlcj.yaml` with `out: build/generated-sources/sqlcj`, and a `gradle.properties`
holding `sqlcjVersion=0.1.0-SNAPSHOT`.

`settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        mavenLocal()
    }

    plugins {
        id("org.sqlcj") version providers.gradleProperty("sqlcjVersion").get()
    }
}
```

`build.gradle.kts`:

```kotlin
plugins {
    id("org.sqlcj")
}

repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation(platform("org.sqlcj:sqlcj-bom:${providers.gradleProperty("sqlcjVersion").get()}"))
    implementation("org.sqlcj:sqlcj-runtime")
    implementation("org.postgresql:postgresql:42.7.14")
}
```

`gradle build` generates and compiles the same sources. Applying the plugin is
the whole generation step: it applies Gradle's `java` plugin, registers a
`generateSqlcj` task over the configuration file in the project directory, and
adds what that task writes to the main source set. Nothing in the build repeats
`sqlcj.yaml`: the plugin declares that file and the SQL it names as the task's
inputs and `java.out` as its output, so a second `gradle build` after no SQL
change reports `> Task :generateSqlcj UP-TO-DATE`. `mavenLocal()` is there only
until the artifacts are published.

`gradle checkSqlcj` and `gradle diffSqlcj` do what `check` and `diff` do. No
build runs them by default, and `generateSqlcj` runs after them when one build
runs them together.
