# sqlcj

[![Tests](https://github.com/sqlcj/sqlcj/actions/workflows/tests.yml/badge.svg)](https://github.com/sqlcj/sqlcj/actions/workflows/tests.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

sqlcj generates type-safe Java code from your PostgreSQL queries.

You write a query and give it a name:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/sql/queries.sql -->
```sql
-- name: FindUserByEmail :optional
SELECT *
FROM users
WHERE email = :email;
```

You call it as a Java method:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/src/test/java/com/example/app/AppTest.java -->
```java
Optional<UsersRow> user = userRepository.findUserByEmail("ada@example.com");
```

sqlcj generates `UserRepository` from your queries and the record `UsersRow`
from your `users` table.

## Why sqlcj

- **Your SQL stays SQL.** There is no ORM and no query builder to learn.
- **Many mistakes fail the build.** `SELECT nmae FROM users` stops the build,
  before your application runs.
- **Types come from your schema.** Parameters and results have the Java types
  and the nullability of your columns.
- **The code is yours to read.** You get plain Java classes and records, which
  run on JDBC.
- **It fits your build.** There are plugins for Maven and Gradle, and a starter
  for Spring Boot 4.

sqlcj reads your schema from SQL files. It generates the code without connecting
to your database, and it never runs your migrations.

## Install

You need Java 17 or later. With Maven, add the runtime to your dependencies:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-runtime</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

Then add the plugin to your build:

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

sqlcj is pre-release: until version 0.1.0 is published, you
[build it from source](docs/quickstart.md#install-sqlcj).

The [quickstart](docs/quickstart.md) shows the remaining steps, and the same for
Gradle.

## Documentation

- [Quickstart](docs/quickstart.md): run your first query.
- [Overview](docs/index.md): what sqlcj does, when not to use it, and what you
  need.
- Guides: [writing queries](docs/guides/writing-queries.md),
  [filters, sorting, and pagination](docs/guides/filters-sorting-pagination.md),
  [inserts, updates, and batches](docs/guides/inserts-updates-batches.md),
  [transactions](docs/guides/transactions.md),
  [type overrides](docs/guides/type-overrides.md),
  [Spring Boot](docs/guides/spring-boot.md),
  [testing](docs/guides/testing.md),
  [checking in CI](docs/guides/checking-in-ci.md), and
  [application architecture](docs/guides/application-architecture.md).
- Reference: [configuration](docs/reference/configuration.md),
  [queries](docs/reference/queries.md),
  [generated code](docs/reference/generated-code.md),
  [supported SQL](docs/reference/supported-sql.md),
  [PostgreSQL types](docs/reference/postgresql-types.md),
  [schema input](docs/reference/schema-input.md),
  [commands](docs/reference/commands.md), and
  [runtime](docs/reference/runtime.md).

## Contributing

Bug reports, ideas, and pull requests are welcome.
[CONTRIBUTING.md](CONTRIBUTING.md) explains how to build and test sqlcj.

## License

sqlcj is licensed under the [Apache License 2.0](LICENSE). It is inspired by
[sqlc](https://github.com/sqlc-dev/sqlc).
