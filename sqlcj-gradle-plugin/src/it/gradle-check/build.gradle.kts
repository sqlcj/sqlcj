/*
 * The check of the published 'org.sqlcj' Gradle plugin, over the artifacts a
 * reactor build staged and the plugin it published beside them. Applying the
 * plugin is the whole of this project's generation: the plugin applies the
 * 'java' plugin, registers 'generateSqlcj' over the configuration file beside
 * this one, and adds what that task writes to the main source set, so a plugin
 * that stops generating, compiling, or staying up to date fails this build.
 * The rest is the project's purpose: it is a library with no main source of
 * its own, so the one test compiles and runs the generated repository against
 * PostgreSQL, and the driver is needed by that test alone.
 *
 * This project names no sqlcj version: the build that runs it passes the one
 * version of the staged repository as the 'sqlcjVersion' property, which the
 * plugin's own version in 'settings.gradle.kts' and the bill of materials
 * below both take, which is why there is no 'gradle.properties' beside this
 * file.
 */

plugins {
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
    implementation(platform("org.sqlcj:sqlcj-bom:$sqlcjVersion"))
    implementation("org.sqlcj:sqlcj-runtime")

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

tasks.compileJava {
    options.release.set(17)
    options.encoding = "UTF-8"
}

// The one test is a JUnit Jupiter test, so 'build' runs it on the JUnit
// Platform launcher the test runtime classpath provides.
tasks.test {
    useJUnitPlatform()
}
