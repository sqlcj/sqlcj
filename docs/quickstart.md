---
description: Store a user in PostgreSQL and read it back through Java code that sqlcj generates from your SQL.
---

# Quickstart

After this page, your Java application stores a user in PostgreSQL and reads it
back through code that sqlcj generated.

You need:

- a Maven or Gradle project, with the [versions](index.md#requirements) that
  sqlcj needs
- Docker, to run PostgreSQL

## Add sqlcj to your build

Follow the part for [Maven](installation.md#maven) or
[Gradle](installation.md#gradle). This page shows the `sqlcj.yaml` and the SQL
files that those parts ask for.

With Gradle, also add a line to the `plugins` block if it is not there yet:
`application` in Kotlin, or `id 'application'` in Groovy. Then name your main
class.

In `build.gradle.kts`:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->
```kotlin
application {
    mainClass = "com.example.app.App"
}
```

In `build.gradle`:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check-groovy/build.gradle -->
```groovy
application {
    mainClass = 'com.example.app.App'
}
```

## Configure sqlcj

Create `sqlcj.yaml` next to your build file:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/sqlcj.yaml -->
```yaml
version: "1"
sql:
  - name: User
    schema: sql/schema.sql
    queries: sql/queries.sql
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

> [!NOTE]
> With Gradle, change `out` to `build/generated-sources/sqlcj`.

In a project from `gradle init`, the build file is in the directory `app`. Put
all files of this page there, and run the Docker command there too.

## Write the SQL

Describe your table in `sql/schema.sql`:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/sql/schema.sql -->
```sql
CREATE TABLE users
(
    id         BIGSERIAL   PRIMARY KEY,
    name       TEXT        NOT NULL,
    email      TEXT        NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

Write your queries in `sql/queries.sql`:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/sql/queries.sql -->
```sql
-- name: CreateUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;

-- name: FindUserByEmail :optional
SELECT *
FROM users
WHERE email = :email;

-- name: ListUsers :many
SELECT *
FROM users
ORDER BY name;
```

Each query becomes a method. The word after its name decides what the method
returns: `:one` a row, `:optional` an `Optional`, and `:many` a `List`.

## Generate the Java code

Run `mvn compile`, or `gradle classes`. You now have two classes to work with:

- `UserRepository`, with the methods `createUser`, `findUserByEmail`, and
  `listUsers`
- `UsersRow`, a record with one component for each column of `users`

## Call your queries

Create `src/main/java/com/example/app/App.java`:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/src/main/java/com/example/app/App.java -->
```java
package com.example.app;

import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;

public class App {
    public static void main(String[] args) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(args[0]);
        UserRepository userRepository =
            new UserRepository(new JdbcQueryExecutor(dataSource));
        UsersRow user = userRepository.findUserByEmail("ada@example.com")
            .orElseGet(() -> userRepository.createUser(
                "Ada Lovelace",
                "ada@example.com"
            ));
        System.out.println(user);
    }
}
```

The program looks for Ada and creates her if she is not there yet.

## Run it

1. Start PostgreSQL from the directory that holds `sqlcj.yaml`. The container
    creates the `users` table from your schema file:

    ```bash
    docker run --name sqlcj-quickstart -d -p 5433:5432 \
      -e POSTGRES_PASSWORD=postgres \
      -v "$PWD/sql/schema.sql:/docker-entrypoint-initdb.d/schema.sql" \
      postgres:16-alpine
    ```

    PostgreSQL needs a few seconds to start.

    If the program in the next step cannot connect, run
    `docker logs sqlcj-quickstart`. `Is a directory` means that you started the
    container from the wrong directory. Remove it with
    `docker rm -f -v sqlcj-quickstart`, and start it from the right one.

2. Run the program with Maven:

    ```bash
    mvn -q compile exec:java "-Dexec.mainClass=com.example.app.App" \
      "-Dexec.args=jdbc:postgresql://localhost:5433/postgres?user=postgres&password=postgres"
    ```

    Or run it with Gradle:

    ```bash
    gradle -q run \
      --args="jdbc:postgresql://localhost:5433/postgres?user=postgres&password=postgres"
    ```

    It prints the new user, with your own time in `createdAt`:

    ```text
    UsersRow[id=1, name=Ada Lovelace, email=ada@example.com, createdAt=2026-12-23T09:15:30.123456Z]
    ```

3. Run it again, and it prints the same line, because it now finds Ada in the
    database.

4. When you are done, remove the container:

    ```bash
    docker rm -f -v sqlcj-quickstart
    ```

## Next steps

- [Reading rows](guides/reading-rows.md) shows more about these queries.
- [Spring Boot](guides/spring-boot.md) shows how to inject a repository.
- [Application architecture](guides/application-architecture.md) shows where the
  generated code belongs in a larger application.
