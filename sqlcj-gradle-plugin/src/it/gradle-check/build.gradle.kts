/*
 * The Gradle project of docs/quickstart.md, over the artifacts a reactor build
 * staged and the plugin it published beside them. A plugin that stops
 * generating, compiling, or staying up to date fails this build, whose one
 * test runs the page's program against PostgreSQL.
 *
 * docs/installation.md shows the build parts. This project names no sqlcj
 * version, where that page writes one out: the build that runs it passes the
 * version of the staged repository as the 'sqlcjVersion' property, which
 * 'settings.gradle.kts' and the runtime dependency below take. The
 * repositories are restricted, so that 'org.sqlcj' is resolved from the staged
 * one alone. The test that compares this file with the pages knows both
 * differences.
 */

plugins {
    application
    id("org.sqlcj")
}

repositories {
    exclusiveContent {
        forRepository { mavenLocal() }
        filter { includeGroup("org.sqlcj") }
    }
    mavenCentral()
}

val sqlcjVersion = providers.gradleProperty("sqlcjVersion").get()

dependencies {
    implementation("org.sqlcj:sqlcj-runtime:$sqlcjVersion")
    implementation("org.postgresql:postgresql:42.7.15")
}

application {
    mainClass = "com.example.app.App"
}

// What the test needs, which the page leaves out.
dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.testcontainers:postgresql:1.21.4")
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

tasks.compileJava {
    options.release.set(17)
    options.encoding = "UTF-8"
}

// The one test is a JUnit Jupiter test, so 'build' runs it on the JUnit
// Platform launcher the test runtime classpath provides.
tasks.test {
    useJUnitPlatform()
}
