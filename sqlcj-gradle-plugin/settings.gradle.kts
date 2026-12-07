/*
 * The Gradle plugin is a build of its own beside the Maven reactor, because
 * the Gradle API is not published to Maven Central. It has no wrapper: the
 * pinned Gradle releases the plugin supports run it, as the CI job does.
 */
rootProject.name = "sqlcj-gradle-plugin"
