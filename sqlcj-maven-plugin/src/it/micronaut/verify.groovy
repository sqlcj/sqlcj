// Post-build check of the Micronaut project. The invoker binds 'basedir' to the
// cloned project. A build without its tests must not pass, so this counts them.

def fail = { String message -> throw new AssertionError(message) }

['target/jdbc': 6, 'target/jpa': 8].each { directory, expected ->
    File reportsDirectory = new File(basedir, "${directory}/surefire-reports")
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
            "expected ${expected} successful tests in ${directory}, but ran ${tests}, "
                + "of which ${unsuccessful} failed or were skipped"
        )
    }

    println "Micronaut tests in ${directory}: ${tests}, all successful"
}

return true
