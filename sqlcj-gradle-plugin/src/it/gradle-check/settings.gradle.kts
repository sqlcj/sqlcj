/*
 * The plugin under check is resolved as a published plugin: from the
 * repository a reactor build staged and the plugin's own
 * 'publishToMavenLocal' published it into, which the build that runs this
 * project passes as 'maven.repo.local', and from nowhere else. Its version is
 * the one version of that repository, which the same build passes as the
 * 'sqlcjVersion' property, which is why there is no 'gradle.properties'
 * beside this file.
 */
pluginManagement {
    repositories {
        mavenLocal()
    }

    plugins {
        id("org.sqlcj") version providers.gradleProperty("sqlcjVersion").get()
    }
}

rootProject.name = "sqlcj-gradle-check-it"
