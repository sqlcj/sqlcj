---
description: Run sqlcj from the command line, Maven, or Gradle, and look up its commands, settings, and exit codes.
---

# Commands and build plugins

Use this page to look up how to run sqlcj from the command line, Maven, or
Gradle.

| Task | Command line | Maven | Gradle |
| --- | --- | --- | --- |
| Generate the Java code | `generate` | `sqlcj:generate` | `generateSqlcj` |
| Check the SQL, write nothing | `check` | `sqlcj:check` | `checkSqlcj` |
| Fail if the generated code is out of date | `diff` | `sqlcj:diff` | `diffSqlcj` |
| Compare the queries with a PostgreSQL database | `verify` | `sqlcj:verify` | `verifySqlcj` |

All four read the same [`sqlcj.yaml`](configuration.md) and report the same
errors. Only `verify` also [connects to a database](#checking-against-postgresql).

## Command line

```bash
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar generate
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar check --config config/sqlcj.yaml
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar version
```

- `--config <file>` works with `generate`, `check`, `diff`, and `verify`. A
  relative path starts at the current directory.
- `--url` and `--user` work with `verify` only. See
  [Checking against PostgreSQL](#checking-against-postgresql).
- `--help` or `-h` works with every command. `--version` or `-v` prints the
  version, as `version` does.

To get this file, see [Plain Java](../installation.md#plain-java).

### Exit codes

| Code | Meaning |
| --- | --- |
| `0` | Success. For `diff`, the generated code is up to date. |
| `1` | An error in the configuration, the schema, or a query. For `verify`, also a difference from the database, or a failed connection. |
| `2` | A wrong command or option. For `verify`, also a missing or refused URL. |
| `3` | `diff` only: the generated code is out of date |

### Checking committed code

If you commit the generated code, run `diff` in your CI. It lists each file that
`generate` would change:

```text
changed /app/src/main/generated/com/example/app/db/repositories/UserRepository.java
added /app/src/main/generated/com/example/app/db/rows/OrdersRow.java
```

A file is `added`, `changed`, or `removed`. Run `diff` before a build that
generates code. After it, there is nothing left to report.

## Maven

Add the runtime and the plugin as in [Installation](../installation.md#maven).
The goal `generate` runs in the phase `generate-sources`, before Java is
compiled, and adds `java.out` to your sources. So `mvn compile` is all you need.

Run the other goals by name, as in `mvn sqlcj:check`.

| Setting | On the command line | Meaning |
| --- | --- | --- |
| `configFile` | `-Dsqlcj.config=...` | The configuration file. A relative path starts at the directory of the `pom.xml`. |
| `skip` | `-Dsqlcj.skip` | Skips the goal. A skipped `generate` still adds `java.out` to your sources, so Maven compiles the code of an earlier run. |

`sqlcj:verify` has [two more settings](#checking-against-postgresql).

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

To use another configuration file, set it in `build.gradle.kts`. A relative path
starts at the project directory:

```kotlin
sqlcj {
    configFile = file("config/sqlcj.yaml")
}
```

## Checking against PostgreSQL

`verify` compares each query with a database that already has your migrations.
It does not run the queries and changes nothing. The guide
[Checking in CI](../guides/checking-in-ci.md#check-the-queries-against-postgresql)
has an example.

| Variable | Command line | Maven | Gradle | Meaning |
| --- | --- | --- | --- | --- |
| `SQLCJ_DATABASE_URL` | `--url` | `url`, `-Dsqlcj.url` | `url`, `--url` | The JDBC URL, such as `jdbc:postgresql://localhost:5432/app` |
| `SQLCJ_DATABASE_USER` | `--user` | `user`, `-Dsqlcj.user` | `user`, `--user` | The user |
| `SQLCJ_DATABASE_PASSWORD` | | | | The password. It has no setting, and a URL that holds a password is refused. |

A setting wins over its variable. In Gradle, `url` and `user` are properties of
the task `verifySqlcj`.

`verify` reports a query that PostgreSQL rejects. For every other query, it
compares the number, the order, and the types of the parameters and the results.

- A domain counts as its base type. `text`, `varchar`, and `char` count as one
  type.
- If an entry sets a [`namespace`](configuration.md#fields), PostgreSQL looks up
  names there first.
- It does not compare whether a value can be null, or the labels of an enum.

## Artifacts

All artifacts have the group `org.sqlcj`:

| Artifact | Use |
| --- | --- |
| `sqlcj-runtime` | The library that the generated code calls. Its only dependency is `org.jspecify:jspecify`. |
| `sqlcj-spring-boot-starter` | The [Spring Boot starter](../guides/spring-boot.md). It includes the runtime. |
| `sqlcj-maven-plugin` | The Maven plugin |
| `sqlcj-gradle-plugin` | The Gradle plugin, with the plugin ID `org.sqlcj` |
| `sqlcj-compiler` | The command line. The build plugins use it. It is not part of your application. |
| `sqlcj-bom` | The versions of the other artifacts |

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
    <version>0.1.0-SNAPSHOT</version>
    <type>pom</type>
    <scope>import</scope>
</dependency>
```

In Gradle, use it as a platform:

```kotlin
dependencies {
    implementation(platform("org.sqlcj:sqlcj-bom:0.1.0-SNAPSHOT"))
    implementation("org.sqlcj:sqlcj-runtime")
}
```

The BOM does not set the version of a plugin. Write that one yourself.
