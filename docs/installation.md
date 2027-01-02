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

## Maven

1. Add two dependencies to `pom.xml`, the sqlcj runtime and the PostgreSQL driver:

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

2. Add the plugin under `<build>` and `<plugins>`, not under
    `<pluginManagement>`:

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

3. Write your [`sqlcj.yaml` and SQL files](quickstart.md#configure-sqlcj).

4. Generate the code and compile it:

    ```bash
    mvn compile
    ```

## Gradle

The build file is `build.gradle.kts` in Kotlin and `build.gradle` in Groovy.

1. Add the plugin to the `plugins` block. Gradle loads it from the
    [Gradle Plugin Portal](https://plugins.gradle.org/plugin/org.sqlcj).

    In `build.gradle.kts`:

    <!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->

    ```kotlin
    id("org.sqlcj") version "0.3.0"
    ```

    In `build.gradle`:

    <!-- example: sqlcj-gradle-plugin/src/it/gradle-check-groovy/build.gradle -->

    ```groovy
    id 'org.sqlcj' version '0.3.0'
    ```

2. Add Maven Central, where the libraries come from. This block is the same in
    both files:

    ```kotlin
    repositories {
        mavenCentral()
    }
    ```

3. Add the sqlcj runtime and the PostgreSQL driver.

    In `build.gradle.kts`:

    <!-- example: sqlcj-gradle-plugin/src/it/gradle-check/build.gradle.kts -->

    ```kotlin
    dependencies {
        implementation("org.sqlcj:sqlcj-runtime:0.3.0")
        implementation("org.postgresql:postgresql:42.7.15")
    }
    ```

    In `build.gradle`:

    <!-- example: sqlcj-gradle-plugin/src/it/gradle-check-groovy/build.gradle -->

    ```groovy
    dependencies {
        implementation 'org.sqlcj:sqlcj-runtime:0.3.0'
        implementation 'org.postgresql:postgresql:42.7.15'
    }
    ```

4. Write your [`sqlcj.yaml` and SQL files](quickstart.md#configure-sqlcj).

5. Generate the code and compile it:

    ```bash
    gradle classes
    ```

## Spring Boot

The starter needs Spring Boot 3.0 or later. Spring Boot 3 needs sqlcj 0.4.0.

Your build must set the Spring Boot version for all of Spring Boot's modules:

- **With Maven**, use `spring-boot-starter-parent` as the parent, or import the
  BOM `spring-boot-dependencies`.
- **With Gradle**, add `spring-boot-dependencies` as a platform.

> [!WARNING]
> A version on a single dependency, such as `spring-boot-starter-web`, is not
> enough. The starter then brings parts of Spring Boot 3.0.0, and the application
> fails at startup or starts without a `QueryExecutor`.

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
        <version>0.3.0</version>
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

2. Download
    [sqlcj-compiler-0.3.0.jar](https://repo1.maven.org/maven2/org/sqlcj/sqlcj-compiler/0.3.0/sqlcj-compiler-0.3.0.jar)
    into the directory that holds `sqlcj.yaml`, and run this there:

    ```bash
    java -jar sqlcj-compiler-0.3.0.jar generate
    ```

    [Command line](reference/commands.md#command-line) lists the other commands.

3. Compile the generated code together with your own. Your application needs
    three libraries from Maven Central on its class path:

    - `org.sqlcj:sqlcj-runtime:0.3.0`
    - `org.jspecify:jspecify:1.0.1`
    - the PostgreSQL driver, `org.postgresql:postgresql:42.7.15`

4. Create a repository from your `DataSource`:

    <!-- example: sqlcj-maven-plugin/src/it/quickstart/src/main/java/com/example/app/App.java -->

    ```java
    UserRepository userRepository =
        new UserRepository(new JdbcQueryExecutor(dataSource));
    ```

## Next steps

- [Quickstart](quickstart.md): run your first query with Maven or Gradle.
- [Commands](reference/commands.md): every command and
  setting.
