/*
 * The check of the Gradle recipe documented in the quickstart, over the
 * artifacts a reactor build staged. The 'repositories' block, the 'sqlcj'
 * configuration, the bill of materials imported twice, the 'generateSqlcj'
 * task, the source set wiring, and the compiler settings below are the
 * recipe's, so a recipe that stops generating, compiling, or staying up to
 * date fails this build. The differences are the project's purpose: it is a
 * library with no 'App.java' and no main source of its own, so the one test
 * compiles and runs the generated repository, and the driver the recipe puts
 * on the application's classpath is needed by that test alone.
 *
 * This project names no sqlcj version: the build that runs it passes the one
 * version of the staged repository as the 'sqlcjVersion' property, which is
 * why there is no 'gradle.properties' beside this file.
 */

plugins {
    java
}

repositories {
    exclusiveContent {
        forRepository { mavenLocal() }
        filter { includeGroup("org.sqlcj") }
    }
    mavenCentral()
}

val sqlcjVersion = providers.gradleProperty("sqlcjVersion").get()

// The command line tool runs in a JVM of its own, so it is resolved through a
// configuration of its own and never reaches the application's classpath.
val sqlcj = configurations.create("sqlcj")

dependencies {
    implementation(platform("org.sqlcj:sqlcj-bom:$sqlcjVersion"))
    implementation("org.sqlcj:sqlcj-runtime")

    sqlcj(platform("org.sqlcj:sqlcj-bom:$sqlcjVersion"))
    sqlcj("org.sqlcj:sqlcj-compiler")

    testImplementation(platform("org.junit:junit-bom:6.1.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testImplementation("org.postgresql:postgresql:42.7.14")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    /*
     * Testcontainers pulls commons-compress 1.24.0, which carries
     * CVE-2024-25710 and CVE-2024-26308, so the reactor's version is required
     * here too, as the Maven integration projects require it.
     */
    constraints {
        testImplementation("org.apache.commons:commons-compress:1.28.0")
    }
}

/*
 * Generation is one task that runs the command line tool over the
 * configuration file beside this one. The configuration file and the SQL it
 * names are the task's inputs, matched by their paths relative to the project,
 * and the 'java.out' directory of that configuration file is its output, so
 * Gradle regenerates when the SQL or the configuration changes and skips
 * generation when neither has. Gradle cannot read 'java.out' from
 * 'sqlcj.yaml', so the task repeats it; a value that disagrees with the
 * configuration file leaves the generated sources out of the compilation.
 */
val generateSqlcj = tasks.register<JavaExec>("generateSqlcj") {
    classpath = sqlcj
    mainClass.set("org.sqlcj.Main")
    args("generate", "--config", "sqlcj.yaml")

    inputs.file("sqlcj.yaml")
        .withPropertyName("sqlcjConfiguration")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("sql")
        .withPropertyName("sqlDirectory")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(layout.buildDirectory.dir("generated-sources/sqlcj"))
}

// The generated directory is a source directory of the main source set, named
// by the task that produces it, so every compilation generates first and the
// compiler needs no configuration of its own.
sourceSets {
    main {
        java.srcDir(generateSqlcj)
    }
}

tasks.compileJava {
    options.release.set(17)
    options.encoding = "UTF-8"
}

// The one test is a JUnit Jupiter test, so 'build' runs it on the JUnit
// Platform launcher the test runtime classpath provides.
tasks.test {
    useJUnitPlatform()
}
