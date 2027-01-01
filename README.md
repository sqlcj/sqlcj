# sqlcj: SQL compiler for Java

[![Tests](https://github.com/sqlcj/sqlcj/actions/workflows/tests.yml/badge.svg?branch=master)](https://github.com/sqlcj/sqlcj/actions/workflows/tests.yml)
[![Maven Central](https://img.shields.io/maven-central/v/org.sqlcj/sqlcj-runtime?label=Maven%20Central)](https://central.sonatype.com/artifact/org.sqlcj/sqlcj-runtime)
[![Gradle Plugin Portal](https://img.shields.io/gradle-plugin-portal/v/org.sqlcj?label=Gradle%20Plugin%20Portal)](https://plugins.gradle.org/plugin/org.sqlcj)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
[![Java 17+](https://img.shields.io/badge/Java-17%2B-blue)](docs/index.md#requirements)

[sqlcj](https://sqlcj.org) generates type-safe Java code from your PostgreSQL queries.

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

Follow the part for your project. After that, you write a `sqlcj.yaml` and your
SQL files, as the [quickstart](docs/quickstart.md#configure-sqlcj) shows.

### Maven

Add the sqlcj runtime and the PostgreSQL driver to your dependencies:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-runtime</artifactId>
    <version>0.3.0</version>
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
    <version>0.3.0</version>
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

Add the plugin from the [Gradle Plugin Portal](https://plugins.gradle.org/plugin/org.sqlcj)
to `build.gradle.kts`:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->
```kotlin
plugins {
    application
    id("org.sqlcj") version "0.3.0"
}
```

Add the sqlcj runtime and the PostgreSQL driver:

<!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->
```kotlin
dependencies {
    implementation("org.sqlcj:sqlcj-runtime:0.3.0")
    implementation("org.postgresql:postgresql:42.7.15")
}
```

The libraries come from Maven Central, so `repositories` needs `mavenCentral()`.

A `build.gradle` in Groovy works too. [Installation](docs/installation.md#gradle)
shows both.

`gradle classes` now generates the code and compiles it.

### Spring Boot

The starter needs Spring Boot 3.0 or later. Spring Boot 3 needs sqlcj 0.4.0.

Import the versions of sqlcj under `<dependencyManagement>` and
`<dependencies>`:

<!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-bom</artifactId>
    <version>0.3.0</version>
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

### Quarkus

You need Quarkus 3.7 or later. Add `sqlcj-cdi` in place of `sqlcj-runtime`, and
the extension in place of the PostgreSQL driver:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-cdi</artifactId>
    <version>0.3.0</version>
</dependency>
<dependency>
    <groupId>io.quarkus</groupId>
    <artifactId>quarkus-jdbc-postgresql</artifactId>
</dependency>
```

Then inject a repository. There is nothing to declare:

<!-- example: sqlcj-maven-plugin/src/it/quarkus/src/main/java/com/example/app/UserService.java -->
```java
@ApplicationScoped
public class UserService {
    private final UserRepository userRepository;
    private final OrderRepository orderRepository;

    public UserService(
        UserRepository userRepository,
        OrderRepository orderRepository
    ) {
        this.userRepository = userRepository;
        this.orderRepository = orderRepository;
    }
```

You still need the build plugin above. The
[Quarkus guide](docs/guides/quarkus.md) shows the database and transactions.

### Micronaut

You need Micronaut 4.0 or later. Add `sqlcj-micronaut` in place of
`sqlcj-runtime`:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-micronaut</artifactId>
    <version>0.3.0</version>
</dependency>
```

Add a connection pool and the transactions:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/pom.xml -->
```xml
<dependency>
    <groupId>io.micronaut.sql</groupId>
    <artifactId>micronaut-jdbc-hikari</artifactId>
</dependency>
<dependency>
    <groupId>io.micronaut.data</groupId>
    <artifactId>micronaut-data-tx-jdbc</artifactId>
</dependency>
```

With the parent `micronaut-parent`, add both annotation processors to the
`maven-compiler-plugin`:

<!-- example: sqlcj-maven-plugin/src/it/micronaut/pom.xml -->
```xml
<annotationProcessorPaths combine.children="append">
    <path>
        <groupId>org.sqlcj</groupId>
        <artifactId>sqlcj-micronaut</artifactId>
        <version>0.3.0</version>
    </path>
    <path>
        <groupId>io.micronaut.data</groupId>
        <artifactId>micronaut-data-processor</artifactId>
        <version>${micronaut.data.version}</version>
    </path>
</annotationProcessorPaths>
```

You still need the PostgreSQL driver and the build plugin above. The
[Micronaut guide](docs/guides/micronaut.md) shows Gradle, the database, and how to
inject a repository.

### Jakarta EE

You need Jakarta EE 10 or later, on WildFly or Open Liberty. Add `sqlcj-cdi` in
place of `sqlcj-runtime`. The server brings the PostgreSQL driver:

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/pom.xml -->
```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-cdi</artifactId>
    <version>0.3.0</version>
</dependency>
```

Declare the data source of the server as a bean, once. Then inject the
repositories:

<!-- example: sqlcj-maven-plugin/src/it/jakarta-ee/src/main/java/com/example/app/Database.java -->
```java
@ApplicationScoped
public class Database {
    @Produces
    @Resource(lookup = "java:comp/DefaultDataSource")
    private DataSource dataSource;
}
```

You still need the build plugin above. The
[Jakarta EE guide](docs/guides/jakarta-ee.md) shows how to create the data source
on each server.

### Plain Java

You need no build tool to generate the code. Download
[sqlcj-compiler-0.3.0.jar](https://repo1.maven.org/maven2/org/sqlcj/sqlcj-compiler/0.3.0/sqlcj-compiler-0.3.0.jar)
into the directory that holds your `sqlcj.yaml`, and run this there:

```bash
java -jar sqlcj-compiler-0.3.0.jar generate
```

[Command line](docs/reference/commands.md#command-line) lists the other commands.

Compile the generated code together with your own. Your application needs three
libraries from Maven Central on its class path:

- `org.sqlcj:sqlcj-runtime`
- `org.jspecify:jspecify`
- the PostgreSQL driver, `org.postgresql:postgresql`

Then create a repository from your `DataSource`:

<!-- example: sqlcj-maven-plugin/src/it/quickstart/src/test/java/com/example/app/AppTest.java -->
```java
UserRepository userRepository = new UserRepository(new JdbcQueryExecutor(dataSource));
```

## Documentation

Read the documentation of the latest release at
[sqlcj.org](https://sqlcj.org/docs/latest/). The pages in this repository can
already describe the next one:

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
- [Quarkus](docs/guides/quarkus.md)
- [Micronaut](docs/guides/micronaut.md)
- [Jakarta EE](docs/guides/jakarta-ee.md)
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
