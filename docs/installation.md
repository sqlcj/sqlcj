---
description: Add sqlcj to a Maven, Gradle, Spring Boot, or plain Java project, and generate Java code from your SQL files.
---

# Installation

After this page, your build or the command line generates Java code from your
SQL files.

Choose the way that fits your project:

- [Maven](#maven)
- [Gradle](#gradle)
- [Spring Boot](#spring-boot), with Maven or Gradle
- [Plain Java](#plain-java), without a build plugin

See [Requirements](index.md#requirements) for the versions you need.

## Build sqlcj from source

sqlcj is not published yet, so you build it once from source, whichever way you
choose. Run this outside your project:

```bash
git clone https://github.com/sqlcj/pg-parser.git
git -C pg-parser checkout e6942b5cbe21ff2f3b4b5649e55379daab3c9ce3
(cd pg-parser && ./mvnw install -DskipTests)

git clone https://github.com/sqlcj/sqlcj.git
mvn -f sqlcj/pom.xml install -DskipTests "-Dinvoker.skip=true"
```

This step needs Maven, also when your own project uses Gradle. It also needs a
recent JDK: 17.0.19 or later, or 21.0.8 or later.

For a Gradle project, install the Gradle plugin too:

```bash
gradle --project-dir sqlcj/sqlcj-gradle-plugin publishToMavenLocal
```

## Maven

1. Add two dependencies to `pom.xml`, the sqlcj runtime and the PostgreSQL driver:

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

2. Add the plugin under `<build>` and `<plugins>`, not under
    `<pluginManagement>`:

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

3. Write your [`sqlcj.yaml` and SQL files](quickstart.md#configure-sqlcj).

4. Generate the code and compile it:

    ```bash
    mvn compile
    ```

## Gradle

1. Put this at the top of `settings.gradle.kts`, so that Gradle finds the plugin
    you installed:

    ```kotlin
    pluginManagement {
        repositories {
            mavenLocal()
            gradlePluginPortal()
        }
    }
    ```

2. In `build.gradle.kts`, add the plugin to the `plugins` block:

    <!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->

    ```kotlin
    id("org.sqlcj") version "0.1.0-SNAPSHOT"
    ```

3. Add your local Maven repository:

    ```kotlin
    repositories {
        mavenLocal()
        mavenCentral()
    }
    ```

4. Add the sqlcj runtime and the PostgreSQL driver:

    <!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->

    ```kotlin
    dependencies {
        implementation("org.sqlcj:sqlcj-runtime:0.1.0-SNAPSHOT")
        implementation("org.postgresql:postgresql:42.7.15")
    }
    ```

5. Write your [`sqlcj.yaml` and SQL files](quickstart.md#configure-sqlcj).

6. Generate the code and compile it:

    ```bash
    gradle classes
    ```

## Spring Boot

The starter needs Spring Boot 4. For an older version, see
[Without the starter](guides/spring-boot.md#without-the-starter).

1. Add the sqlcj plugin to your build, as for [Maven](#maven) or
    [Gradle](#gradle). Leave out the dependencies there, because the starter
    includes the sqlcj runtime and `spring-boot-starter-jdbc`.

2. Import the versions of sqlcj.

    **With Maven**, add this under `<dependencyManagement>` and `<dependencies>`:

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

    **With Gradle**, import them [as a platform](reference/commands.md#one-version).

3. Add the starter and the PostgreSQL driver to your dependencies.

    **With Maven**, add these. Spring Boot sets the version of the driver:

    <!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->

    ```xml
    <dependency>
        <groupId>org.sqlcj</groupId>
        <artifactId>sqlcj-spring-boot-starter</artifactId>
    </dependency>
    ```

    <!-- example: sqlcj-maven-plugin/src/it/spring-boot/pom.xml -->

    ```xml
    <dependency>
        <groupId>org.postgresql</groupId>
        <artifactId>postgresql</artifactId>
        <scope>runtime</scope>
    </dependency>
    ```

    **With Gradle**, add `org.sqlcj:sqlcj-spring-boot-starter` as
    `implementation` and `org.postgresql:postgresql` as `runtimeOnly`, both without
    a version.

4. Write your [`sqlcj.yaml` and SQL files](quickstart.md#configure-sqlcj).

5. Generate the code with `mvn compile` or `gradle classes`.

The [Spring Boot guide](guides/spring-boot.md) shows how to inject a repository.

## Plain Java

You need no build tool to generate the code.

1. Write your [`sqlcj.yaml` and SQL files](quickstart.md#configure-sqlcj).

2. Run this in the directory that holds `sqlcj.yaml`:

    ```bash
    java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar generate
    ```

    After the build from source, this file is in `sqlcj/sqlcj-compiler/target`.

    [Command line](reference/commands.md#command-line) lists the other commands.

3. Compile the generated code together with your own. Your application needs
    three libraries on its class path:

    - `sqlcj-runtime`, which is in `sqlcj/sqlcj-runtime/target`
    - `org.jspecify:jspecify`
    - the PostgreSQL driver, `org.postgresql:postgresql`

4. Create a repository from your `DataSource`:

    <!-- example: sqlcj-maven-plugin/src/it/quickstart/src/main/java/com/example/app/App.java -->

    ```java
    UserRepository userRepository =
        new UserRepository(new JdbcQueryExecutor(dataSource));
    ```

## Next steps

- [Quickstart](quickstart.md): run your first query with Maven or Gradle.
- [Commands and build plugins](reference/commands.md): every command and
  setting.
