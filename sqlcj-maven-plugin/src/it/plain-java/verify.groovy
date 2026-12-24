// Post-build check of the plain-Java project. The invoker binds 'basedir' to
// the cloned project, 'localRepositoryPath' to its isolated local repository,
// and 'sqlcjVersion' to the reactor's version.

def fail = { String message -> throw new AssertionError(message) }

File buildLog = new File(basedir, 'build.log')
String mavenVersion = buildLog.readLines().find { it.startsWith('Apache Maven ') }

if (mavenVersion == null) {
    fail("build.log names no Maven version")
}

println "Forked build: ${mavenVersion}"

// The runtime classpath must be the staged runtime and one JSpecify artifact.
File classpathFile = new File(basedir, 'target/runtime-classpath.txt')

if (!classpathFile.isFile()) {
    fail("no runtime classpath was written to ${classpathFile}")
}

List<File> classpath = classpathFile.text.trim()
    .split(File.pathSeparator)
    .findAll { !it.isBlank() }
    .collect { new File(it).canonicalFile }

if (classpath.size() != 2) {
    fail("the runtime classpath holds ${classpath.size()} artifacts instead of 2: ${classpath}")
}

File stagedRuntime = new File(
    localRepositoryPath,
    "org/sqlcj/sqlcj-runtime/${sqlcjVersion}/sqlcj-runtime-${sqlcjVersion}.jar"
).canonicalFile

if (!classpath.contains(stagedRuntime)) {
    fail("the runtime classpath does not hold the staged runtime ${stagedRuntime}: ${classpath}")
}

File jspecifyDirectory = new File(localRepositoryPath, 'org/jspecify/jspecify').canonicalFile
List<File> jspecify = classpath.findAll {
    it.path.startsWith(jspecifyDirectory.path + File.separator) && it.name.endsWith('.jar')
}

if (jspecify.size() != 1) {
    fail("the runtime classpath holds ${jspecify.size()} JSpecify artifacts instead of 1: ${classpath}")
}

// The plugin generated each package's repository, row record, and manifest.
File generatedSources = new File(basedir, 'target/generated-sources/sqlcj')

[
    'com/example/app/db/repositories/UserRepository.java',
    'com/example/app/db/repositories/OrderRepository.java',
    'com/example/app/db/rows/UsersRow.java',
    'com/example/app/db/rows/OrdersRow.java',
    'com/example/app/db/enums/OrderStatus.java',
    'com/example/app/db/sqlcj-manifest.txt',
    'com/example/app/admin/db/repositories/UserRepository.java',
    'com/example/app/admin/db/rows/UsersRow.java',
    'com/example/app/admin/db/sqlcj-manifest.txt',
    'com/example/app/billing/db/repositories/OrderRepository.java',
    'com/example/app/billing/db/rows/OrdersRow.java',
    'com/example/app/billing/db/sqlcj-manifest.txt',
    'com/example/app/account/db/repositories/UserRepository.java',
    'com/example/app/account/db/rows/UsersRow.java',
    'com/example/app/account/db/rows/OrdersRow.java',
    'com/example/app/account/db/sqlcj-manifest.txt'
].each { path ->
    File generated = new File(generatedSources, path)

    if (!generated.isFile()) {
        fail("the plugin generated no file at ${generated}")
    }
}

// 'sqlcj:diff' listed every file of the configuration nothing generates, and
// wrote none of them.
File neverGenerated = new File(basedir, 'target/never-generated')
List<String> logLines = buildLog.readLines()

[
    'com/example/app/never/enums/OrderStatus.java',
    'com/example/app/never/repositories/OrderRepository.java',
    'com/example/app/never/rows/OrdersRow.java',
    'com/example/app/never/sqlcj-manifest.txt'
].each { path ->
    String line = "added ${new File(neverGenerated, path)}"

    if (!logLines.any { it.endsWith(line) }) {
        fail("build.log does not hold '${line}'")
    }
}

if (neverGenerated.exists()) {
    fail("sqlcj:diff wrote ${neverGenerated}")
}

// 'sqlcj:verify' reached the driver of the plugin's own class path.
String connectionFailure = 'sqlcj: The database connection failed: '

if (!logLines.any { it.contains(connectionFailure) }) {
    fail("build.log does not hold '${connectionFailure}'")
}

// The tests ran, and none failed, errored, or was skipped.
File reportsDirectory = new File(basedir, 'target/surefire-reports')
List<File> reports = (reportsDirectory.listFiles() ?: [] as File[]).findAll {
    it.name.startsWith('TEST-') && it.name.endsWith('.xml')
}

// Every test class ran, the type overrides' included.
[
    'OrderServiceTest', 'QueriesTest', 'TypeOverrideTest', 'UserRepositoryTest', 'UserServiceTest'
].each { test ->
    if (!reports.any { it.name == "TEST-com.example.app.${test}.xml" }) {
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
        "expected tests to run with no failures, errors, or skips, but ran ${tests} "
            + "with ${failures} failures, ${errors} errors, and ${skipped} skips"
    )
}

println "Runtime classpath: ${classpath}"
println "Tests: ${tests}, failures: ${failures}, errors: ${errors}, skipped: ${skipped}"

return true
