---
description: sqlcj generates type-safe Java code from your PostgreSQL queries, in a Maven or Gradle build or on the command line.
---

# Overview

After this page, you know what sqlcj does and whether it fits your project.

sqlcj generates type-safe Java code from your PostgreSQL queries. You write a
query and give it a name:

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

## How it works

1. sqlcj reads your tables from SQL files, such as your Flyway migrations. It
   needs no database to generate code.
2. It checks your queries against them. A misspelled table, alias, or column
   stops the build. Function names, the types in an expression, and the rules of
   `GROUP BY` are
   [not checked](reference/supported-sql.md#which-names-sqlcj-checks). To find
   those mistakes too, run
   [`verify`](guides/checking-in-ci.md#check-the-queries-against-postgresql) or
   a [test](guides/testing.md) against PostgreSQL.
3. It writes a repository class with one method for each query, and records for
   the results.
4. Your application calls the methods. They run your SQL through JDBC.

This happens in your Maven or Gradle build, or on the command line.

## When to use it

sqlcj fits if you want to:

- write your SQL yourself, without an ORM or a query builder
- find many mistakes in the SQL during the build
- read plain Java code instead of the behavior of a framework

## When not to use it

Choose another tool if you need:

- **SQL that is built at run time.** Every query is fixed. An
  [optional filter](guides/dynamic-queries.md) works, but a report
  whose columns the user picks does not.
- **Entities that save themselves.** sqlcj has no change tracking, no lazy
  loading, and no cache.
- **Another database than PostgreSQL.**
- **Reactive or asynchronous access.** Calls block, as in JDBC.
- **Very large results.** A `:many` query reads all rows into a `List`. It does
  not stream them.

sqlcj supports most common queries, but not all of PostgreSQL. See
[Supported SQL](reference/supported-sql.md).

## Requirements

| You need | Version | Tested with |
| --- | --- | --- |
| Java | 17 or later | 17, 21, 25 |
| Maven | 3.8.7 or a later 3.x | 3.8.7, 3.9.16, 3.10.2 |
| or Gradle | 8.14 or a later 8.x or 9.x | 8.14.8, 9.9.3 |
| PostgreSQL | 15 or later | 15, 16, 17, 18, 19 |
| PostgreSQL JDBC driver | | 42.7.15 |
| Spring Boot, only for the starter | 3.0 or later | 3.0.0, 3.0.13, 3.1.12, 3.2.12, 3.3.13, 3.4.13, 3.5.16, 4.0.11, 4.1.4, 4.2.1 |

An older Spring Boot does not run on every newer Java version. Its documentation
lists the ones it supports.

## Stability

Until version 1.0, sqlcj can still change:

- A patch release, such as 0.1.1, keeps everything that these pages describe.
- A minor release, such as 0.2.0, can change it. The
  [changelog](https://github.com/sqlcj/sqlcj/blob/master/CHANGELOG.md) marks each
  change that can break your code or your build as **breaking**.

So write an exact version of sqlcj in your build, and read the changelog before
you update.

## Next steps

- [Installation](installation.md): Maven, Gradle, Spring Boot, or plain Java.
- [Quickstart](quickstart.md): run your first query.
- [Reading rows](guides/reading-rows.md): one row, an optional row, or a list.
- [Inserting rows](guides/inserting-rows.md): get the new row back.
- [Updating and deleting rows](guides/updating-and-deleting-rows.md): change
  data.
- [Joining tables](guides/joining-tables.md): several tables, and your own
  columns.
- [Dynamic queries](guides/dynamic-queries.md): optional filters, sorting, and
  pages.
- [Writing many rows](guides/writing-many-rows.md): a whole list with one call.
- [Transactions](guides/transactions.md): several writes together.
- [Spring Boot](guides/spring-boot.md), [Quarkus](guides/quarkus.md),
  [Micronaut](guides/micronaut.md), and [Jakarta EE](guides/jakarta-ee.md):
  inject the repositories.
- [Type overrides](guides/type-overrides.md): your own Java types.
- [Testing](guides/testing.md): with and without a database.
- [Checking in CI](guides/checking-in-ci.md): find a wrong query in each change.
- [Application architecture](guides/application-architecture.md): where the
  generated code belongs.

To look something up:

- [Configuration](reference/configuration.md): every field of `sqlcj.yaml`.
- [Queries](reference/queries.md): headers, annotations, and parameters.
- [Generated code](reference/generated-code.md): files, names, and result types.
- [Supported SQL](reference/supported-sql.md): what works, and what does not.
- [PostgreSQL types](reference/postgresql-types.md): Java types and overrides.
- [Schema input](reference/schema-input.md): which SQL files sqlcj reads.
- [Commands](reference/commands.md): command line, Maven, and
  Gradle.
- [Runtime](reference/runtime.md): executors, transactions, and exceptions.
