# Contributing to sqlcj

Thank you for considering a contribution. This guide covers the toolchain, the
build and test commands, formatting, the scope rule a change follows, which code
owns PostgreSQL's rules, and how to report a query sqlcj rejects.

## Requirements

- A full JDK, version 17 or later. A full JDK, rather than a JRE, is required
  because tests compile generated Java source.
- Maven, installed on the system. The repository carries no Maven Wrapper, so
  `mvn` is the system installation.
- `org.sqlcj:pg-parser`, PostgreSQL's own parser, installed in the local Maven
  repository from the commit [pom.xml](pom.xml) pins; see
  [Building and testing](#building-and-testing). Building that library needs a
  JDK of 17.0.19 or later, or of 21.0.8 or later, because its build runs
  NullAway's JSpecify mode.

Verify the active toolchain:

```bash
java -version
javac -version
mvn -version
```

## Building and testing

PostgreSQL's own parser is not published yet, so install it once from the commit
the `pg-parser.commit` property of [pom.xml](pom.xml) names:

```bash
git clone https://github.com/sqlcj/pg-parser.git
cd pg-parser
git checkout --detach <pg-parser.commit>
./mvnw install -DskipTests
```

The library's own wrapper builds it, so that clone needs no system Maven.
Install it again whenever `pg-parser.commit` changes.

Run the whole suite:

```bash
mvn test
```

Run one test class while iterating:

```bash
mvn -Dtest=QueryAnalyzerTest test
```

The PostgreSQL tests run `postgres:16-alpine` through Testcontainers. They skip
themselves when Docker is unavailable, so a run without Docker proves less than
it appears to. Pass `-Dsqlcj.test.requireDocker=true`, as continuous integration
does, to make them fail instead of skip:

```bash
mvn -Dsqlcj.test.requireDocker=true test
```

The Maven plugin's integration projects run under the invoker, in the `verify`
phase rather than in `test`:

```bash
mvn -pl sqlcj-maven-plugin -am verify
```

The Gradle plugin is a Gradle build of its own beside the Maven reactor, and it
carries no wrapper. The `gradle` job of
[.github/workflows/tests.yml](.github/workflows/tests.yml) stages the sqlcj
artifacts, then builds, tests, and checks the plugin with pinned Gradle
versions. Reproduce that job's steps with a Gradle installation of your own to
verify a change to the plugin locally.

## Formatting

Spotless formats every module's `src/main/java` and `src/test/java`, the Gradle
plugin's included, with the repository-owned Eclipse profile in
[config/eclipse-java-formatter.xml](config/eclipse-java-formatter.xml): four
spaces of indentation and a 120-column line width.

`spotless:check` is bound to the `validate` phase, so a build fails on a
formatting violation before compilation.

```bash
mvn spotless:check
```

Reformatting is a manual step and is never bound to the build lifecycle, so no
build rewrites source files:

```bash
mvn spotless:apply
```

A violation Spotless cannot fix automatically, such as a wildcard import, has to
be corrected by hand. Rerun `mvn spotless:check` until it passes.

## Making a change

- A new SQL form arrives as one explicitly scoped, tested vertical slice, with
  its parsing, analysis, generation, and runtime behavior covered together.
  Broad SQL support added in passing is not accepted.
- Compile generated source in a test whenever the change can affect the validity
  of the generated Java, such as a change to types, imports, identifiers, method
  signatures, result structures, row mapping, or runtime calls.
- Use the narrowest test that proves the behavior: parser behavior at the parser,
  schema aware behavior at the analysis level, generated source at the
  generator, JDBC behavior at the runtime, and an integration test only for a
  contract that crosses those boundaries.
- Isolate test output with JUnit `@TempDir` or another temporary location. A test
  leaves no generated source, class file, or database state in the repository.
- List each change to a public surface under `Unreleased` in
  [CHANGELOG.md](CHANGELOG.md).

## PostgreSQL and other databases

sqlcj's compiler is a PostgreSQL compiler. Its parsing, typing, and analysis
decisions are PostgreSQL's decisions, and a query body is PostgreSQL SQL.

PostgreSQL's rules live in:

- `org.sqlcj.schema`, the schema model and its column types,
- `org.sqlcj.schema.parser`, the supported DDL and the mapping of a declared
  type to a column type,
- `org.sqlcj.sql`, PostgreSQL's query syntax and its placeholders,
- `org.sqlcj.analysis`, scoping, placeholder typing, implicit conversions, and
  the PostgreSQL type name of a parameter,
- `org.sqlcj.verify`, the connection to a migrated database and the comparison of
  its description of a statement with the analyzed query,
- the runtime's `JdbcQueryExecutor`, including its mapping of PostgreSQL
  SQLSTATEs to the runtime's database-neutral exceptions.

These are database-neutral: `org.sqlcj.config`, `org.sqlcj.compiler`,
`org.sqlcj.parser`, `org.sqlcj.type`, `org.sqlcj.generator`, `org.sqlcj.io`,
`org.sqlcj.cli`, and `org.sqlcj.diagnostic`.

Keep PostgreSQL knowledge in the first list. It reaches the generator only as
data in the analyzed model, and the generator computes no PostgreSQL fact
itself.

A second database, if one is ever added, shares one syntax tree: another
engine's parser produces that tree and adds nodes for the syntax PostgreSQL
lacks. Each engine carries its own catalogue, declared type mapping, and
analysis rules, because a shared tree shares syntax rather than meaning. The
engine interface over schema parsing and query analysis, and the core and engine
packages, arrive in the first change of that work, shaped by both engines,
together with an optional `engine` configuration key that defaults to
PostgreSQL, so no existing configuration breaks.

## Reporting a rejected query

sqlcj accepts a documented subset of PostgreSQL, so a rejected query is not
always a defect. First check
[what is unsupported](docs/reference/supported-sql.md#what-is-unsupported). If
the query uses nothing listed there, open an issue with the rejected query form
from the [issue chooser](https://github.com/sqlcj/sqlcj/issues/new/choose). It
asks for the sqlcj version, how sqlcj runs, the PostgreSQL version,
`sqlcj.yaml`, the relevant schema statements, the query, and the diagnostic,
which is what makes a report reproducible.

## Security

Report a suspected security vulnerability privately rather than in a public
issue. See the [security policy](.github/SECURITY.md).

## Code of conduct

Everyone who takes part in this project follows the
[code of conduct](CODE_OF_CONDUCT.md). It says how to report a violation.
