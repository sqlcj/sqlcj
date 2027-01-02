// Post-build check of the Jakarta EE project. The invoker binds 'basedir' to the
// cloned project. A build without its tests must not pass, so this counts them.

def fail = { String message -> throw new AssertionError(message) }

// The same eleven tests on each of the two servers.
int expected = 22

File reportsDirectory = new File(basedir, 'target/surefire-reports')
List<File> reports = (reportsDirectory.listFiles() ?: [] as File[]).findAll {
    it.name.startsWith('TEST-') && it.name.endsWith('.xml')
}

int tests = 0
int unsuccessful = 0

reports.each { report ->
    def suite = new groovy.xml.XmlSlurper().parse(report)

    tests += suite.@tests.toInteger()
    unsuccessful += suite.@failures.toInteger() + suite.@errors.toInteger() + suite.@skipped.toInteger()
}

if (tests != expected || unsuccessful != 0) {
    fail(
        "expected ${expected} successful tests, but ran ${tests}, "
            + "of which ${unsuccessful} failed or were skipped"
    )
}

println "Jakarta EE tests: ${tests}, all successful"

return true
