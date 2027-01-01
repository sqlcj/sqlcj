// Post-build check of the Spring Boot project. The invoker binds 'basedir' to
// the cloned project, 'localRepositoryPath' to its isolated local repository,
// and 'sqlcjVersion' to the reactor's version. It runs after the last
// invocation, so each Spring Boot version's own build directory is read here.

def fail = { String message -> throw new AssertionError(message) }

File buildLog = new File(basedir, 'build.log')
String mavenVersion = buildLog.readLines().find { it.startsWith('Apache Maven ') }

if (mavenVersion == null) {
    fail("build.log names no Maven version")
}

println "Forked build: ${mavenVersion}"

File repositoryRoot = new File(localRepositoryPath.toString()).canonicalFile

/** The classpath entries that come from one directory of the repository. */
def entriesUnder = { List<File> classpath, String directory ->
    String prefix = new File(repositoryRoot, directory).canonicalPath + File.separator

    return classpath.findAll { it.path.startsWith(prefix) }
}

[
    '3.0.13', '3.1.12', '3.2.12', '3.3.13', '3.4.13', '3.5.16',
    '4.0.11', '4.1.4', '4.2.1'
].each { springBootVersion ->
    File buildDirectory = new File(basedir, "target/spring-boot-${springBootVersion}")

    if (!buildDirectory.isDirectory()) {
        fail("Spring Boot ${springBootVersion} built nothing at ${buildDirectory}")
    }

    // The runtime classpath must come only from the isolated repository.
    File classpathFile = new File(buildDirectory, 'runtime-classpath.txt')

    if (!classpathFile.isFile()) {
        fail("no runtime classpath was written to ${classpathFile}")
    }

    List<File> classpath = classpathFile.text.trim()
        .split(File.pathSeparator)
        .findAll { !it.isBlank() }
        .collect { new File(it).canonicalFile }

    List<File> foreign = classpath.findAll {
        !it.path.startsWith(repositoryRoot.path + File.separator)
    }

    if (!foreign.isEmpty()) {
        fail(
            "Spring Boot ${springBootVersion} resolves ${foreign} from outside "
                + "${repositoryRoot}"
        )
    }

    // It runs on its own Spring Boot.
    File springBoot = new File(
        repositoryRoot,
        "org/springframework/boot/spring-boot/${springBootVersion}"
            + "/spring-boot-${springBootVersion}.jar"
    ).canonicalFile

    if (!classpath.contains(springBoot)) {
        fail(
            "the runtime classpath does not hold ${springBoot} of Spring Boot "
                + "${springBootVersion}: ${classpath}"
        )
    }

    // Of sqlcj it holds exactly the staged starter and runtime.
    Set<File> sqlcj = entriesUnder(classpath, 'org/sqlcj').toSet()

    Set<File> staged = [
        new File(
            repositoryRoot,
            "org/sqlcj/sqlcj-spring-boot-starter/${sqlcjVersion}"
                + "/sqlcj-spring-boot-starter-${sqlcjVersion}.jar"
        ).canonicalFile,
        new File(
            repositoryRoot,
            "org/sqlcj/sqlcj-runtime/${sqlcjVersion}/sqlcj-runtime-${sqlcjVersion}.jar"
        ).canonicalFile
    ].toSet()

    if (sqlcj != staged) {
        fail(
            "Spring Boot ${springBootVersion} holds ${sqlcj} of org.sqlcj instead "
                + "of ${staged}"
        )
    }

    // None of the command line tool's compiler libraries reaches it.
    [
        'org/sqlcj/pg-parser',
        'com/dylibso/chicory',
        'info/picocli',
        'tools/jackson/dataformat/jackson-dataformat-yaml'
    ].each { library ->
        List<File> reached = entriesUnder(classpath, library)

        if (!reached.isEmpty()) {
            fail("Spring Boot ${springBootVersion} reaches ${reached} under ${library}")
        }
    }

    // The tests ran, and none failed, errored, or was skipped.
    File reportsDirectory = new File(buildDirectory, 'surefire-reports')
    List<File> reports = (reportsDirectory.listFiles() ?: [] as File[]).findAll {
        it.name.startsWith('TEST-') && it.name.endsWith('.xml')
    }

    // Both tests ran, with the starter and without it.
    ['app.AppTest', 'config.SqlcjConfigurationTest'].each { test ->
        if (!reports.any { it.name == "TEST-com.example.${test}.xml" }) {
            fail("${test} left no report in ${reportsDirectory}")
        }
    }

    int tests = 0
    int failures = 0
    int errors = 0
    int skipped = 0

    reports.each { report ->
        def suite = new groovy.xml.XmlSlurper().parse(report)

        tests += suite.@tests.toInteger()
        failures += suite.@failures.toInteger()
        errors += suite.@errors.toInteger()
        skipped += suite.@skipped.toInteger()
    }

    if (tests == 0 || failures != 0 || errors != 0 || skipped != 0) {
        fail(
            "expected the tests of Spring Boot ${springBootVersion} to run with no "
                + "failures, errors, or skips, but ran ${tests} with ${failures} "
                + "failures, ${errors} errors, and ${skipped} skips"
        )
    }

    println "Spring Boot ${springBootVersion} runtime classpath: ${classpath}"
    println(
        "Spring Boot ${springBootVersion} tests: ${tests}, failures: ${failures}, "
            + "errors: ${errors}, skipped: ${skipped}"
    )
}

// The plugin generated both repositories.
['UserRepository', 'OrderRepository'].each { repository ->
    File source = new File(
        basedir,
        "target/generated-sources/sqlcj/com/example/app/db/repositories/${repository}.java"
    )

    if (!source.isFile()) {
        fail("the plugin generated no repository at ${source}")
    }
}

return true
