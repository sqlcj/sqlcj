import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

plugins {
    `java-gradle-plugin`
    `maven-publish`
}

/**
 * The version the reactor's POM states, which is this plugin's own version:
 * the generated code a plugin release produces always calls the sqlcj runtime
 * of that release, so the two versions can never be configured apart.
 *
 * Only the `<version>` directly inside `<project>` is read, so a version
 * stated anywhere else in the POM cannot be taken for the reactor's.
 */
fun reactorVersion(pom: String): String {
    val factory = DocumentBuilderFactory.newInstance()
    factory.isNamespaceAware = false
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)

    val project = factory.newDocumentBuilder()
        .parse(InputSource(StringReader(pom)))
        .documentElement
    val children = project.childNodes

    for (index in 0 until children.length) {
        val child = children.item(index)

        if (child.nodeName == "version") {
            return child.textContent.trim()
        }
    }

    throw GradleException("the reactor POM states no <project><version>")
}

group = "org.sqlcj"

// Reading the POM through a provider makes it a tracked input of this build
// rather than a file read behind Gradle's back.
version = reactorVersion(
    providers.fileContents(layout.projectDirectory.file("../pom.xml")).asText.get()
)

val pluginVersion = version.toString()

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    /*
     * Testcontainers pulls commons-compress 1.24.0, which carries
     * CVE-2024-25710 and CVE-2024-26308, so the reactor's version is required
     * here too.
     */
    constraints {
        testImplementation("org.apache.commons:commons-compress:1.28.0")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}

gradlePlugin {
    plugins {
        create("sqlcj") {
            id = "org.sqlcj"
            implementationClass = "org.sqlcj.gradle.SqlcjPlugin"
        }
    }
}

// The plugin reads its own version at run time, to default the sqlcj command
// line tool it runs and to check the runtime a project resolves against it.
tasks.processResources {
    inputs.property("pluginVersion", pluginVersion)

    filesMatching("org/sqlcj/gradle/sqlcj-gradle-plugin.properties") {
        expand("version" to pluginVersion)
    }
}

/*
 * The functional projects resolve 'org.sqlcj' from the repository a reactor
 * build staged, which the build that runs these tests passes as
 * 'maven.repo.local', and they apply the plugin at the version above.
 */
tasks.test {
    useJUnitPlatform()

    systemProperty("sqlcj.version", pluginVersion)

    val mavenRepositoryLocal = providers.systemProperty("maven.repo.local")

    if (mavenRepositoryLocal.isPresent) {
        systemProperty("maven.repo.local", mavenRepositoryLocal.get())
    }
}
