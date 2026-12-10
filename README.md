# sqlcj

sqlcj is a SQL compiler and type-safe Java code generator for PostgreSQL,
inspired by [sqlc](https://github.com/sqlc-dev/sqlc).

You write a PostgreSQL schema snapshot and named SQL queries. sqlcj analyzes
them against the schema and generates one readable Java repository per query
group, with typed parameters and typed result records, which runs through a
small JDBC runtime. It is not an ORM, a migration tool, or a query builder: it
runs no migration, inspects no live database, builds no SQL at run time, and
leaves the SQL visible and owned by the application.

## Three files

```yaml
# sqlcj.yaml
version: "1"
sql:
  - name: Author
    schema: sql/migrations
    queries: sql/queries.sql
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
```

```sql
-- sql/queries.sql
-- name: CreateAuthor :one
INSERT INTO authors (name, bio)
VALUES (:name, :bio)
RETURNING *;
```

```java
AuthorRepository authors = new AuthorRepository(new JdbcQueryExecutor(dataSource));
AuthorsRow ada = authors.createAuthor("Ada Lovelace", "First programmer");
```

`AuthorsRow` is generated from the `authors` table, with its column order and
nullability, and each query of the file is one method of `AuthorRepository`.

## Setup

- **Maven:** import `org.sqlcj:sqlcj-bom`, depend on `org.sqlcj:sqlcj-runtime`,
  and bind the `generate` goal of `org.sqlcj:sqlcj-maven-plugin`. It runs in the
  `generate-sources` phase and registers its output as a source root, so
  `mvn compile` is the whole generation step.
- **Spring Boot 4:** depend on `org.sqlcj:sqlcj-spring-boot-starter` instead of
  the runtime. It configures one executor over the application's `DataSource`
  and registers the repositories as beans, so they are injected like any other
  bean and `@Transactional` commits or rolls back their writes.
- **Gradle 8.14+:** apply the plugin id `org.sqlcj` and depend on
  `org.sqlcj:sqlcj-runtime` through the bill of materials as a platform.
  Applying it registers the `generateSqlcj` task and adds its output to the main
  source set, so `gradle build` generates and compiles.

Java 17 or later is required, behavior is verified against PostgreSQL 16, and
sqlcj is pre-release at `0.1.0-SNAPSHOT`, so its artifacts are built from here.

## Documentation

- [Getting started](docs/index.md) — requirements, installing the artifacts,
  `sqlcj.yaml`, the query file, the commands, and the generated code.
- [Writing queries](docs/writing-queries.md) — the accepted query forms,
  parameters and nullness, parameter records and groups, criteria queries,
  batches, transactions, the runtime exceptions, and testing.
- [Spring Boot](docs/spring-boot.md) — the starter, injected repositories,
  `@Transactional`, Spring's exceptions, and the configuration without the
  starter.
- [PostgreSQL](docs/postgresql.md) — the column types, the schema input from
  migrations and dumps, and what is not supported.

## Project status

sqlcj is pre-release. No artifact has been published to Maven Central, the
Gradle Plugin Portal, or any other public repository yet, so every artifact a
project uses is built from this repository, and there is no release procedure
yet either.

## License

sqlcj is licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).
