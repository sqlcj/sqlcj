# Quickstart

After this page, your Java application stores a user in PostgreSQL and reads it
back through code that sqlcj generated.

You need:

- a Maven or Gradle project for Java 17 or later
- Maven 3.8.7 or later, or Gradle 8.14 or later
- Docker, to run PostgreSQL

## Install sqlcj

sqlcj is not published yet, so you build it once from source. Run this outside
your project:

```bash
git clone https://github.com/sqlcj/pg-parser.git
git -C pg-parser checkout e6942b5cbe21ff2f3b4b5649e55379daab3c9ce3
(cd pg-parser && ./mvnw install -DskipTests)

git clone https://github.com/sqlcj/sqlcj.git
mvn -f sqlcj/pom.xml install -DskipTests "-Dinvoker.skip=true"
```

This step needs Maven, also when your own project uses Gradle. It also needs a
recent JDK: 17.0.19 or later, or 21.0.8 or later.

For a Gradle project, install the Gradle plugin too:

```bash
gradle --project-dir sqlcj/sqlcj-gradle-plugin publishToMavenLocal
```

## Add sqlcj to your build

Follow the part for your build tool.

### Maven

Add two dependencies to `pom.xml`, the sqlcj runtime and the PostgreSQL driver:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-runtime</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <version>42.7.14</version>
</dependency>
```

Add the plugin under `<build>` and `<plugins>`, not under `<pluginManagement>`:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/pom.xml -->
```xml
<plugin>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-maven-plugin</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <executions>
        <execution>
            <goals>
                <goal>generate</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

### Gradle

Put this at the top of `settings.gradle.kts`, so that Gradle finds the plugin
you installed:

```kotlin
pluginManagement {
    repositories {
        mavenLocal()
        gradlePluginPortal()
    }
}
```

In `build.gradle.kts`, add the plugin:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->
```kotlin
plugins {
    application
    id("org.sqlcj") version "0.1.0-SNAPSHOT"
}
```

Add your local Maven repository:

```kotlin
repositories {
    mavenLocal()
    mavenCentral()
}
```

Add the sqlcj runtime and the PostgreSQL driver, and name your main class:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->
```kotlin
dependencies {
    implementation("org.sqlcj:sqlcj-runtime:0.1.0-SNAPSHOT")
    implementation("org.postgresql:postgresql:42.7.14")
}

application {
    mainClass = "com.example.app.App"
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

With Gradle, change `out` to `build/generated-sources/sqlcj`.

## Write the SQL

Describe your table in `sql/schema.sql`:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/sql/schema.sql -->
```sql
CREATE TABLE users
(
    id         BIGSERIAL PRIMARY KEY,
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
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;

public class App {
    public static void main(String[] args) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(args[0]);
        UserRepository userRepository = new UserRepository(new JdbcQueryExecutor(dataSource));
        System.out.println(userRepository.findUserByEmail("ada@example.com")
            .orElseGet(() -> userRepository.createUser("Ada Lovelace", "ada@example.com")));
    }
}
```

The program looks for Ada and creates her if she is not there yet.

## Run it

Start PostgreSQL from the directory that holds `sqlcj.yaml`. The container
creates the `users` table from your schema file:

```bash
docker run --name sqlcj-quickstart -d -p 5433:5432 \
  -e POSTGRES_PASSWORD=postgres \
  -v "$PWD/sql/schema.sql:/docker-entrypoint-initdb.d/schema.sql" \
  postgres:16-alpine
```

PostgreSQL needs a few seconds to start. Then run the program with Maven:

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

Run it again, and it prints the same line, because it now finds Ada in the
database.

When you are done, remove the container:

```bash
docker rm -f -v sqlcj-quickstart
```

## Next steps

- [Writing queries](guides/writing-queries.md) shows more kinds of queries.
- [Spring Boot](guides/spring-boot.md) shows how to inject a repository.
- [Application architecture](guides/application-architecture.md) shows where the
  generated code belongs in a larger application.
