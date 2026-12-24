# Changelog

Every notable change to sqlcj is recorded here. The format follows
[Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/), and the version
numbers follow [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html).

## How a 0.x release reports a change

Before `1.0`:

- a patch release changes no public surface incompatibly;
- a minor release may;
- every incompatible change is listed in the section of the release that carries
  it and marked **breaking**.

The public surfaces are:

- the configuration file;
- the query annotations and the placeholder forms;
- the generated Java API;
- the runtime API, including the transaction helper, the batches, and
  `QueryExecutor`;
- the behavior of the command line, the Maven plugin, and the Gradle plugin;
- the behavior of the Spring Boot starter;
- the artifact coordinates;
- the supported Java, Maven, Gradle, Spring Boot, and PostgreSQL versions.

## Unreleased

### Added

- `org.sqlcj:sqlcj-compiler`, the compiler and the `sqlcj` command line, which
  reads `sqlcj.yaml`, a PostgreSQL schema snapshot, and named queries, and
  generates one Java repository per query group with typed parameters and typed
  result records. A query with an unknown table, alias, or column is rejected
  with its path and line. `sqlcj check` reports the diagnostics without writing
  files, `sqlcj diff` lists the generated files that are stale and exits with
  `3`, and `sqlcj verify` compares every query with a migrated PostgreSQL
  database without changing it.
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
- `org.sqlcj:sqlcj-bom`, the bill of materials that decides one version for every
  sqlcj artifact.
