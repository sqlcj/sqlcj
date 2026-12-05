/*
 * An external consumer of the sqlcj artifacts. This project is not part of the
 * sqlcj reactor and never puts the sqlcj source tree on its classpath: it
 * depends only on the published runtime artifact and the PostgreSQL driver,
 * and the published command line tool generates its sources during the build,
 * from the 'sqlcj.yaml' beside this file. The project names its sqlcj version
 * once, in the 'sqlcjVersion' property of 'gradle.properties': the bill of
 * materials it imports as a platform decides the version of the runtime and of
 * the command line tool alike.
 */

plugins {
    application
}

repositories {
    mavenCentral()
}

val sqlcjVersion = providers.gradleProperty("sqlcjVersion").get()

// The command line tool runs in a JVM of its own, so it is resolved through a
// configuration of its own and never reaches the application's classpath.
val sqlcj = configurations.create("sqlcj")

dependencies {
    implementation(platform("org.sqlcj:sqlcj-bom:$sqlcjVersion"))
    implementation("org.sqlcj:sqlcj-runtime")
    implementation("org.postgresql:postgresql:42.7.14")

    sqlcj(platform("org.sqlcj:sqlcj-bom:$sqlcjVersion"))
    sqlcj("org.sqlcj:sqlcj-cli")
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

application {
    mainClass.set("com.example.app.App")
}
