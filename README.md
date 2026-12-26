# sqlcj: SQL compiler for Java

[![Tests](https://github.com/sqlcj/sqlcj/actions/workflows/tests.yml/badge.svg?branch=master)](https://github.com/sqlcj/sqlcj/actions/workflows/tests.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
[![Java 17+](https://img.shields.io/badge/Java-17%2B-blue)](docs/index.md#requirements)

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

- **Type-safe** parameters and results
- **Checked at build time**, no database needed
- **Pure SQL**, no ORM, no query builder
- **No hidden queries**, no lazy loading, no N+1 surprises
- **Plain Java**, no reflection
- **Optional filters and paging** in [one query](docs/guides/dynamic-queries.md)
- **PostgreSQL's own parser**, through [pg-parser](https://github.com/sqlcj/pg-parser)
- **Free and open source**

## Install

You need Java 17 or later and PostgreSQL 15 or later.
[Requirements](docs/index.md#requirements) lists all versions.

sqlcj is not published yet: until version 0.1.0, first
[build it from source](docs/installation.md#build-sqlcj-from-source).

Then follow the part for your project. After that, you write a `sqlcj.yaml` and
your SQL files, as the
[quickstart](docs/quickstart.md#configure-sqlcj) shows.

### Maven

Add the sqlcj runtime and the PostgreSQL driver to your dependencies:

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
    <version>42.7.15</version>
</dependency>
```

Add the plugin under `<build>` and `<plugins>`:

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

`mvn compile` now generates the code and compiles it.

### Gradle

Add the plugin to `build.gradle.kts`:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->
```kotlin
plugins {
    application
    id("org.sqlcj") version "0.1.0-SNAPSHOT"
}
```

Add the sqlcj runtime and the PostgreSQL driver:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->
```kotlin
dependencies {
    implementation("org.sqlcj:sqlcj-runtime:0.1.0-SNAPSHOT")
    implementation("org.postgresql:postgresql:42.7.15")
}
```

Until version 0.1.0, Gradle must also look in your local Maven repository. The
[installation page](docs/installation.md#gradle) shows the lines to add.

`gradle classes` now generates the code and compiles it.

### Spring Boot

The starter needs Spring Boot 4. Import the versions of sqlcj under
`<dependencyManagement>` and `<dependencies>`:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-bom</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <type>pom</type>
    <scope>import</scope>
</dependency>
```

Add the starter to your dependencies. It replaces `sqlcj-runtime`:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-spring-boot-starter</artifactId>
</dependency>
```

You still need the PostgreSQL driver and the build plugin above. The
[Spring Boot guide](docs/guides/spring-boot.md) shows how to inject a
repository.

### Plain Java

You need no build tool to generate the code. Run this in the directory that
holds your `sqlcj.yaml`:

```bash
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar generate
```

After a build from source, this file is in `sqlcj/sqlcj-compiler/target`.
[Command line](docs/reference/commands.md#command-line) lists the other commands.

Compile the generated code together with your own. Your application needs three
libraries on its class path:

- `sqlcj-runtime`, which is in `sqlcj/sqlcj-runtime/target`
- `org.jspecify:jspecify`
- the PostgreSQL driver, `org.postgresql:postgresql`

Then create a repository from your `DataSource`:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/src/main/java/com/example/app/App.java -->
```java
UserRepository userRepository =
    new UserRepository(new JdbcQueryExecutor(dataSource));
```

## Documentation

- [Overview](docs/index.md)
- [Installation](docs/installation.md)
- [Quickstart](docs/quickstart.md)

### Guides

- [Reading rows](docs/guides/reading-rows.md)
- [Inserting rows](docs/guides/inserting-rows.md)
- [Updating and deleting rows](docs/guides/updating-and-deleting-rows.md)
- [Joining tables](docs/guides/joining-tables.md)
- [Dynamic queries](docs/guides/dynamic-queries.md)
- [Writing many rows](docs/guides/writing-many-rows.md)
- [Transactions](docs/guides/transactions.md)
- [Spring Boot](docs/guides/spring-boot.md)
- [Type overrides](docs/guides/type-overrides.md)
- [Testing](docs/guides/testing.md)
- [Checking in CI](docs/guides/checking-in-ci.md)
- [Application architecture](docs/guides/application-architecture.md)

### Reference

- [Configuration](docs/reference/configuration.md)
- [Queries](docs/reference/queries.md)
- [Generated code](docs/reference/generated-code.md)
- [Supported SQL](docs/reference/supported-sql.md)
- [PostgreSQL types](docs/reference/postgresql-types.md)
- [Schema input](docs/reference/schema-input.md)
- [Commands](docs/reference/commands.md)
- [Runtime](docs/reference/runtime.md)

## Contributing

Bug reports, ideas, and pull requests are welcome.
[CONTRIBUTING.md](CONTRIBUTING.md) explains how to build and test sqlcj.

## License

sqlcj is licensed under the [Apache License 2.0](LICENSE).
