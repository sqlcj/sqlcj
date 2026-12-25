// Post-build check of the reference service. The invoker binds 'basedir' to the
// cloned project. The queries must have run in plain Java and in Spring Boot,
// each on both versions of PostgreSQL, which is one test case for each run.

def fail = { String message -> throw new AssertionError(message) }

File reportsDirectory = new File(basedir, 'target/surefire-reports')
List<File> reports = (reportsDirectory.listFiles() ?: [] as File[]).findAll {
    it.name.startsWith('TEST-') && it.name.endsWith('.xml')
}

int tests = 0
int failures = 0
int errors = 0
int skipped = 0

reports.each { report ->
    def suite = new groovy.xml.XmlSlurper().parse(report)

    tests += suite.testcase.size()
    failures += suite.@failures.toInteger()
    errors += suite.@errors.toInteger()
    skipped += suite.@skipped.toInteger()
}

if (tests != 4 || failures != 0 || errors != 0 || skipped != 0) {
    fail(
        "expected 4 test cases with no failures, errors, or skips, but ran ${tests} "
            + "with ${failures} failures, ${errors} errors, and ${skipped} skips"
    )
}

println "Reference service tests: ${tests}, failures: 0, errors: 0, skipped: 0"

return true
