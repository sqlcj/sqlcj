# Commands and build plugins

Use this page to look up how to run sqlcj from the command line, Maven, or
Gradle.

| Task | Command line | Maven | Gradle |
| --- | --- | --- | --- |
| Generate the Java code | `generate` | `sqlcj:generate` | `generateSqlcj` |
| Check the SQL, write nothing | `check` | `sqlcj:check` | `checkSqlcj` |
| Fail if the generated code is out of date | `diff` | `sqlcj:diff` | `diffSqlcj` |

All three read the same [`sqlcj.yaml`](configuration.md) and report the same
errors.

## Command line

```bash
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar generate
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar check --config config/sqlcj.yaml
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar version
```

- `--config <file>` works with `generate`, `check`, and `diff`. A relative path
  starts at the current directory.
- `--help` or `-h` works with every command. `--version` or `-v` prints the
  version, as `version` does.

After you [build sqlcj from source](../quickstart.md#install-sqlcj), the file is
in `sqlcj/sqlcj-compiler/target`.

### Exit codes

| Code | Meaning |
| --- | --- |
| `0` | Success. For `diff`, the generated code is up to date. |
| `1` | An error in the configuration, the schema, or a query |
| `2` | A wrong command or option |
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

Add the runtime and the plugin as in the [quickstart](../quickstart.md#maven).
The goal `generate` runs in the phase `generate-sources`, before Java is
compiled, and adds `java.out` to your sources. So `mvn compile` is all you need.

Run the other goals by name, as in `mvn sqlcj:check`.

| Setting | On the command line | Meaning |
| --- | --- | --- |
| `configFile` | `-Dsqlcj.config=...` | The configuration file. A relative path starts at the directory of the `pom.xml`. |
| `skip` | `-Dsqlcj.skip` | Skips the goal. A skipped `generate` still adds `java.out` to your sources, so Maven compiles the code of an earlier run. |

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

Add the plugin and the runtime as in the [quickstart](../quickstart.md#gradle).
The plugin applies Gradle's `java` plugin and adds the generated code to your
main sources. So `gradle build` is all you need.

- `generateSqlcj` runs before Java is compiled. If neither `sqlcj.yaml` nor the
  SQL files changed, it is `UP-TO-DATE`.
- `checkSqlcj` and `diffSqlcj` run only when you call them. If a build also runs
  `generateSqlcj`, they run first.
- The plugin loads `sqlcj-compiler` from your project's repositories.

To use another configuration file, set it in `build.gradle.kts`. A relative path
starts at the project directory:

```kotlin
sqlcj {
    configFile = file("config/sqlcj.yaml")
}
```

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

sqlcj does not include a JDBC driver. Add `org.postgresql:postgresql` yourself.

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
