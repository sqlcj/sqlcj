---
description: Look up each sqlcj command, generate, check, diff, and verify, with its form for the command line, Maven, and Gradle.
---

# Commands

Use this page to look up what each command does, and how to run it from the
command line, Maven, or Gradle.

| Command | What it does | Maven | Gradle |
| --- | --- | --- | --- |
| [`generate`](#generate) | Writes the Java code | `sqlcj:generate` | `generateSqlcj` |
| [`check`](#check) | Checks the SQL and writes nothing | `sqlcj:check` | `checkSqlcj` |
| [`diff`](#diff) | Fails if the generated code is out of date | `sqlcj:diff` | `diffSqlcj` |
| [`verify`](#verify) | Compares the queries with a PostgreSQL database | `sqlcj:verify` | `verifySqlcj` |

All four read the same [`sqlcj.yaml`](configuration.md) and report the same
errors. Only `verify` also connects to a database.

## generate

Checks your SQL and writes the Java code. With Maven and Gradle, it is part of the
build, so you compile as usual:

```bash
java -jar sqlcj-compiler-0.2.0.jar generate
```

```bash
mvn compile
```

```bash
gradle build
```

If there is an error, it writes no code.

## check

Reports the same errors as `generate`, but writes nothing:

```bash
java -jar sqlcj-compiler-0.2.0.jar check
```

```bash
mvn sqlcj:check
```

```bash
gradle checkSqlcj
```

## diff

If you commit the generated code, run `diff` in your CI. It fails if `generate`
would change a file:

```bash
java -jar sqlcj-compiler-0.2.0.jar diff
```

```bash
mvn sqlcj:diff
```

```bash
gradle diffSqlcj
```

It lists each of these files as `added`, `changed`, or `removed`:

```text
changed /app/src/main/generated/com/example/app/db/repositories/UserRepository.java
added /app/src/main/generated/com/example/app/db/rows/OrdersRow.java
changed /app/src/main/generated/com/example/app/db/sqlcj-manifest.txt
```

Run `diff` before a build that generates code. After it, there is nothing left to
report.

## verify

Compares each query with a database that already has your migrations. It does not
run the queries and changes nothing:

```bash
java -jar sqlcj-compiler-0.2.0.jar verify
```

```bash
mvn sqlcj:verify
```

```bash
gradle verifySqlcj
```

Tell it how to connect. The guide
[Checking in CI](../guides/checking-in-ci.md#check-the-queries-against-postgresql)
has an example.

| Variable | Command line | Maven | Gradle |
| --- | --- | --- | --- |
| `SQLCJ_DATABASE_URL` | `--url` | `url`, `-Dsqlcj.url` | `url`, `--url` |
| `SQLCJ_DATABASE_USER` | `--user` | `user`, `-Dsqlcj.user` | `user`, `--user` |
| `SQLCJ_DATABASE_PASSWORD` | | | |

- The URL is a JDBC URL, such as `jdbc:postgresql://localhost:5432/app`.
- The password has no setting, and a URL that holds a password is refused.

A setting wins over its variable. In Gradle, `url` and `user` are properties of
the task `verifySqlcj`.

`verify` reports a query that PostgreSQL rejects. For every other query, it
compares the number, the order, and the types of the parameters and the results.

- A domain counts as its base type. `text`, `varchar`, and `char` count as one
  type.
- If an entry sets a [`namespace`](configuration.md#fields), PostgreSQL looks up
  names there first.
- It does not compare whether a value can be null, or the labels of an enum.

## Command line

To get the file `sqlcj-compiler-0.2.0.jar`, see
[Plain Java](../installation.md#plain-java).

| Option | Commands | Meaning |
| --- | --- | --- |
| `--config <file>` | `generate`, `check`, `diff`, `verify` | The configuration file. A relative path starts at the current directory. |
| `--url`, `--user` | `verify` | The [connection](#verify) |
| `--help`, `-h` | every command | Shows the help |
| `--version`, `-v` | without a command | Prints the version, as the command `version` does |

## Exit codes

| Code | Meaning |
| --- | --- |
| `0` | Success. For `diff`, the generated code is up to date. |
| `1` | An error in the configuration, the schema, or a query. For `verify`, also a difference from the database, or a failed connection. |
| `2` | A wrong command or option. For `verify`, also a missing or refused URL. |
| `3` | `diff` only: the generated code is out of date |

## Maven

Add the runtime and the plugin as in [Installation](../installation.md#maven).
The goal `generate` runs in the phase `generate-sources`, before Java is
compiled, and adds `java.out` to your sources. So `mvn compile` is all you need.

Run the other goals by name, as in `mvn sqlcj:check`.

| Setting | On the command line | Meaning |
| --- | --- | --- |
| `configFile` | `-Dsqlcj.config=...` | The configuration file. A relative path starts at the directory of the `pom.xml`. |
| `skip` | `-Dsqlcj.skip` | Skips the goal. A skipped `generate` still adds `java.out` to your sources, so Maven compiles the code of an earlier run. |

`sqlcj:verify` has [two more settings](#verify).

```xml
<configuration>
    <configFile>config/sqlcj.yaml</configFile>
</configuration>
```

Maven 3.8.7 uses an old version of the compiler plugin, which ignores
`maven.compiler.release`. Set a newer one:

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <version>3.15.0</version>
</plugin>
```

## Gradle

Add the plugin and the runtime as in [Installation](../installation.md#gradle).
The plugin applies Gradle's `java` plugin and adds the generated code to your
main sources. So `gradle build` is all you need.

- `generateSqlcj` runs before Java is compiled. If neither `sqlcj.yaml` nor the
  SQL files changed, it is `UP-TO-DATE`.
- `checkSqlcj`, `diffSqlcj`, and `verifySqlcj` run only when you call them. If a
  build also runs `generateSqlcj`, the first two run before it.
- The plugin loads `sqlcj-compiler` from your project's repositories.

To use another configuration file, set it in your build file. A relative path
starts at the project directory.

In `build.gradle.kts`:

```kotlin
sqlcj {
    configFile = file("config/sqlcj.yaml")
}
```

In `build.gradle`:

```groovy
sqlcj {
    configFile = file('config/sqlcj.yaml')
}
```

## Artifacts

All artifacts have the group `org.sqlcj`:

| Artifact | Use |
| --- | --- |
| `sqlcj-runtime` | The library that the generated code calls. Its only dependency is `org.jspecify:jspecify`. |
| `sqlcj-spring-boot-starter` | The [Spring Boot starter](../guides/spring-boot.md). It includes the runtime. |
| `sqlcj-cdi` | The [CDI extension](runtime.md#cdi-extension) for [Quarkus](../guides/quarkus.md) and [Jakarta EE](../guides/jakarta-ee.md). It includes the runtime. |
| `sqlcj-micronaut` | The [Micronaut module](runtime.md#micronaut-module) for [Micronaut](../guides/micronaut.md). It includes the runtime. |
| `sqlcj-maven-plugin` | The Maven plugin |
| `sqlcj-gradle-plugin` | The Gradle plugin, with the plugin ID `org.sqlcj` |
| `sqlcj-compiler` | The command line. The build plugins use it. It is not part of your application. |
| `sqlcj-bom` | One [version](#one-version) for dependencies on `sqlcj-runtime`, `sqlcj-spring-boot-starter`, `sqlcj-cdi`, `sqlcj-micronaut`, `sqlcj-compiler`, and `sqlcj-maven-plugin` |

`sqlcj-compiler` contains the PostgreSQL JDBC driver, but only for `verify`. Your
application does not get it, so add `org.postgresql:postgresql` yourself.

## One version

Use the same version for the plugin and the runtime. The plugins stop the build
if the two differ.

If you use several sqlcj artifacts, import `sqlcj-bom`, and leave out the
version of each. In Maven, add it under `<dependencyManagement>` and
`<dependencies>`:

```xml
<dependency>
    <groupId>org.sqlcj</groupId>
    <artifactId>sqlcj-bom</artifactId>
    <version>0.2.0</version>
    <type>pom</type>
    <scope>import</scope>
</dependency>
```

In Gradle, use it as a platform.

In `build.gradle.kts`:

```kotlin
dependencies {
    implementation(platform("org.sqlcj:sqlcj-bom:0.2.0"))
    implementation("org.sqlcj:sqlcj-runtime")
}
```

In `build.gradle`:

```groovy
dependencies {
    implementation platform('org.sqlcj:sqlcj-bom:0.2.0')
    implementation 'org.sqlcj:sqlcj-runtime'
}
```

The BOM does not set the version of a plugin that you declare under `<plugins>`
or in the Gradle `plugins` block. Write that one yourself.
