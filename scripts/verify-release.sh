#!/usr/bin/env bash
#
# Verifies that clean external Maven and Gradle projects can consume staged
# sqlcj artifacts.
#
# The script stages the reactor into an isolated local Maven repository, runs
# the packaged CLI from that repository, and then copies examples/maven-postgresql
# outside the repository to generate, compile, and execute it against a running
# PostgreSQL 16 server. The sqlcj source tree, its reactor classes, and its
# target directories are never placed on the sample's classpath.
#
# Generation is verified repeatedly over the copied sample. The CLI first
# generates it with '--config' from an empty sibling directory, which must stay
# empty, and then generates it again to prove that the sources and the output
# manifest are byte-identical. One scratch configuration outside the sample
# then generates the query groups 'Author' and 'Library' into a scratch output
# directory of its own and next only 'Writer', proving that a renamed or
# removed entry leaves no stale repository and a manifest listing the surviving
# files alone, below the notice that says what the manifest is and the
# '# config:' owner line that follows it. Both entries share the one
# 'AuthorsRow' record and the one 'BookFormat' enum the package generates.
# Between those two runs a second configuration generates the package
# 'com.example.app.other' into the same scratch output directory, and its files
# must survive both runs. The final generation uses the sample's own
# 'sqlcj.yaml' from the sample directory and must restore the first generated
# output byte for byte, which is also the reference every later build of the
# sample is compared with. The sample's migrations declare an
# enum type and add an enum, an array, and a 'JSONB' column to 'books' and an
# 'updated_at' column to 'authors', so the generated package holds the shared
# 'AuthorsRow' and 'BooksRow' records in its 'rows' subpackage, the
# 'BookFormat' enum in its 'enums' subpackage, and in its 'repositories'
# subpackage one repository whose methods cover every named query, including
# the named parameter filter, the 'now()' rename, the grouped book count, the
# upsert, and the id-list read. Each kind of generated file is written to a
# subpackage of its own, so no file lands in the configured package itself.
#
# The staged runtime's own dependencies are verified before the samples, from a
# scratch project outside the repository that depends on the staged runtime
# alone: its resolved compile classpath must hold exactly the staged runtime JAR
# and one JSpecify JAR, the annotation-only artifact whose annotations the
# generated sources name.
#
# Each sample then builds through the staged sqlcj Maven plugin, which it
# declares, together with its sqlcj dependencies and the staged bill of
# materials it imports, from its one 'sqlcj.version' property. Every build
# starts from a fresh copy with no 'target' directory, so 'package' generates
# and compiles in one run, and the plugin's generated sources must equal the
# command line tool's reference output byte for byte. The plain sample is built
# and run this way on the system Maven and on each supported Maven, 3.8.7,
# 3.9.16, and 3.10.2, so that the supported range is verified on any machine,
# including a continuous integration runner whose own Maven is one of them.
# Each pinned distribution is downloaded from the Apache archive into the
# workspace and verified against the SHA-512 digest embedded below, read from
# the published '.sha512' file beside the archive; a digest fetched at run time
# from the host that serves the archive would prove nothing that host could not
# forge.
#
# Three handled failures are verified through the plugin, each in the directory
# the command line tool failed in or a copy of it, so that the plugin's lines
# can be compared with the tool's own: a missing configuration file, a query
# the compiler rejects, and a project whose resolved runtime is another sqlcj
# version, installed from the staged runtime JAR under that version. Each must
# fail the build with the tool's diagnostics, each prefixed '[ERROR] ', and
# leave neither a stack trace nor a generated source. Maven's own '[Help 1]'
# link names the mojo exception class, so a stack trace is recognized by its
# frames and its causes rather than by an exception name.
#
# The second external project, examples/spring-boot-postgresql, consumes the
# staged Spring Boot starter. It is verified once per supported Spring Boot
# version, each time from a fresh copy outside the repository: 'package'
# generates its two marked repositories and compiles them, the resolved
# classpath is checked to hold the staged starter and runtime and that
# version's 'spring-boot' jar but neither the source tree nor the command line
# tool, the schema is reset, and 'spring-boot:run' runs the application in a
# forked JVM, whose goal fails on a non-zero exit. The application configures
# nothing of sqlcj's: the starter registers both generated repositories as
# beans, so the run proves a write outside a transaction, a committed
# '@Transactional' write across both repositories, and a '@Transactional'
# rollback that undoes both of them.
#
# The third external project, examples/gradle-postgresql, consumes the staged
# command line tool from a Kotlin-DSL Gradle build instead of a plugin: one
# 'JavaExec' task runs the tool over the sample's 'sqlcj.yaml', declares that
# file and the SQL directory as its inputs and the configured 'java.out' as its
# output, and is a generated source directory of the main source set. The
# sample carries the plain sample's SQL and application, so its generated
# sources are compared with the command line tool's reference output byte for
# byte and its run prints the same success line. It is verified on each
# supported Gradle, 8.14.8 and 9.9.3, each time from a fresh copy outside the
# repository: 'build' generates and compiles, 'run' executes the application
# against PostgreSQL, and a second 'build' must report the generation task up
# to date. Every Gradle build runs with deprecation warnings as failures, so
# the recipe is shown to use no deprecated feature on either version. The
# sample declares Maven Central alone, as a user does after publication, and an
# init script adds the staged repository as the exclusive source of
# 'org.sqlcj', in a Gradle user home of its own, so no sqlcj artifact can come
# from anywhere else. Each distribution is downloaded from services.gradle.org
# and verified against the SHA-256 digest embedded below, read from the
# published '.sha256' file beside the archive, for the same reason as Maven's.
#
# Two handled failures are verified through the recipe, each in a sample copy
# the command line tool failed in, so that Gradle's lines can be compared with
# the tool's own: a query the compiler rejects and an unsupported configuration
# 'version'. Each must fail the build with the tool's diagnostics unchanged and
# leave neither a stack trace nor a generated source; Gradle creates the
# declared output directory itself, so only a file left behind is a failure. A
# missing configuration file or SQL directory is reported by Gradle's own
# validation of the declared inputs, before the tool runs, and is not checked
# here.
#
# Requirements: JDK 17 or later, Maven, curl, sha512sum, sha256sum, unzip,
# psql, and a reachable PostgreSQL server.
#
# Connection settings, defaulting to the values used by docs/quickstart.md:
#
#   SQLCJ_SAMPLE_JDBC_URL      jdbc:postgresql://localhost:5432/quickstart
#   SQLCJ_SAMPLE_DB_USER       quickstart
#   SQLCJ_SAMPLE_DB_PASSWORD   quickstart

set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "${script_dir}/.." && pwd)

jdbc_url=${SQLCJ_SAMPLE_JDBC_URL:-jdbc:postgresql://localhost:5432/quickstart}
db_user=${SQLCJ_SAMPLE_DB_USER:-quickstart}
db_password=${SQLCJ_SAMPLE_DB_PASSWORD:-quickstart}

workspace=$(mktemp -d "${TMPDIR:-/tmp}/sqlcj-verify-release.XXXXXXXXXX")
local_repo="${workspace}/repository"
sample_dir="${workspace}/sample"
maven_distributions="${workspace}/maven"
gradle_distributions="${workspace}/gradle"
gradle_init_script="${workspace}/sqlcj-staged-repository.init.gradle"

# Every Maven the plugin supports besides the system Maven, oldest first. The
# oldest is the plugin's declared required version.
pinned_maven_versions="3.8.7 3.9.16 3.10.2"

# Every Gradle the recipe supports, oldest first: the newest 8.x and the
# current 9.x.
pinned_gradle_versions="8.14.8 9.9.3"

trap 'rm -rf "${workspace}"' EXIT

log() {
    printf '\n=== %s\n' "$1"
}

fail() {
    printf 'verify-release: %s\n' "$1" >&2
    exit 1
}

sample_mvn() {
    mvn --batch-mode --no-transfer-progress \
        -f "${sample_dir}/pom.xml" \
        -Dmaven.repo.local="${local_repo}" \
        -Dsqlcj.version="${version}" \
        "$@"
}

# Runs the Maven under verification over the plain sample copy of that Maven,
# pinning the staged sqlcj artifacts.
plugin_sample_mvn() {
    "${mvn_command}" --batch-mode --no-transfer-progress \
        -f "${plugin_sample_dir}/pom.xml" \
        -Dmaven.repo.local="${local_repo}" \
        -Dsqlcj.version="${version}" \
        "$@"
}

# Runs Maven over the Spring Boot sample copy of the version under
# verification, pinning both the staged sqlcj artifacts and that Spring Boot
# version.
spring_sample_mvn() {
    mvn --batch-mode --no-transfer-progress \
        -f "${spring_sample_dir}/pom.xml" \
        -Dmaven.repo.local="${local_repo}" \
        -Dsqlcj.version="${version}" \
        -Dspring-boot.version="${spring_boot_version}" \
        "$@"
}

# Runs Maven in a scratch project directory, so that the plugin resolves a
# configuration file exactly where the command line tool resolved one.
scratch_mvn() {
    local scratch_directory=$1
    shift

    (cd "${scratch_directory}" && mvn --batch-mode --no-transfer-progress \
        -Dmaven.repo.local="${local_repo}" \
        "$@")
}

# Runs the Gradle under verification over one copy of the Gradle sample,
# resolving every 'org.sqlcj' artifact from the staged repository alone, in a
# Gradle user home of the workspace, and failing on any deprecated Gradle
# feature.
sample_gradle() {
    local project_directory=$1
    shift

    "${gradle_distributions}/gradle-${gradle_version}/bin/gradle" \
        --no-daemon \
        --console=plain \
        --warning-mode=fail \
        --gradle-user-home "${workspace}/gradle-home" \
        --init-script "${gradle_init_script}" \
        "-Dmaven.repo.local=${local_repo}" \
        "-PsqlcjVersion=${version}" \
        --project-dir "${project_directory}" \
        "$@"
}

# The SHA-512 digest published beside one pinned Maven archive, read from its
# '.sha512' file on 2026-12-05. Embedding the digests keeps a download from
# being verified by the host that served it.
maven_sha512() {
    case $1 in
        3.8.7)
            printf '%s' \
                '21c2be0a180a326353e8f6d12289f74bc7cd53080305f05358936f3a1b6dd4d91203f4cc799e81761cf5c53c5bbe9dcc13bdb27ec8f57ecf21b2f9ceec3c8d27'
            ;;
        3.9.16)
            printf '%s' \
                '831a8591fe20c8243b1dbe7d71e3244f31d1665b0804b2e825e38cbbe5ce0cafb8338851f90780735568773e0a6cd07bbec107cda0b896b008b861075358b6f6'
            ;;
        3.10.2)
            printf '%s' \
                '57d2db6b37e7582119137ade544557bba741b29e62109ef81539a2bdfd6d0e641fdd5d8edb014af1816d0510deac6fac8f347433b3a1aa36316ba85aa77b8119'
            ;;
        *)
            fail "no SHA-512 digest is embedded for Maven $1"
            ;;
    esac
}

# Downloads, verifies, and extracts one pinned Maven distribution into the
# workspace.
install_maven() {
    local maven_version=$1
    local archive="${maven_distributions}/apache-maven-${maven_version}-bin.tar.gz"
    local expected_digest
    local actual_digest

    curl --fail --location --silent --show-error \
        --output "${archive}" \
        "https://archive.apache.org/dist/maven/maven-3/${maven_version}/binaries/apache-maven-${maven_version}-bin.tar.gz" \
        || fail "could not download Maven ${maven_version}"

    expected_digest=$(maven_sha512 "${maven_version}")
    actual_digest=$(sha512sum "${archive}" | cut -d ' ' -f 1)

    [ "${actual_digest}" = "${expected_digest}" ] \
        || fail "the downloaded Maven ${maven_version} archive has SHA-512 ${actual_digest} instead of ${expected_digest}"

    tar --extract --gzip --file "${archive}" --directory "${maven_distributions}"

    [ -x "${maven_distributions}/apache-maven-${maven_version}/bin/mvn" ] \
        || fail "the extracted Maven ${maven_version} has no launcher"
}

# The SHA-256 digest published beside one pinned Gradle distribution, read from
# its '.sha256' file on 2026-12-05, embedded for the same reason as Maven's.
gradle_sha256() {
    case $1 in
        8.14.8)
            printf '%s' \
                '94da89692fc3ca6d2d0ce6bb48548762ea0f1897ba444286f5c7f3759c7af651'
            ;;
        9.9.3)
            printf '%s' \
                '4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b'
            ;;
        *)
            fail "no SHA-256 digest is embedded for Gradle $1"
            ;;
    esac
}

# Downloads, verifies, and extracts one pinned Gradle distribution into the
# workspace, and checks that its launcher is the version it was downloaded for.
install_gradle() {
    local gradle_distribution_version=$1
    local archive="${gradle_distributions}/gradle-${gradle_distribution_version}-bin.zip"
    local expected_digest
    local actual_digest
    local gradle_banner

    curl --fail --location --silent --show-error \
        --output "${archive}" \
        "https://services.gradle.org/distributions/gradle-${gradle_distribution_version}-bin.zip" \
        || fail "could not download Gradle ${gradle_distribution_version}"

    expected_digest=$(gradle_sha256 "${gradle_distribution_version}")
    actual_digest=$(sha256sum "${archive}" | cut -d ' ' -f 1)

    [ "${actual_digest}" = "${expected_digest}" ] \
        || fail "the downloaded Gradle ${gradle_distribution_version} archive has SHA-256 ${actual_digest} instead of ${expected_digest}"

    unzip -q "${archive}" -d "${gradle_distributions}"

    [ -x "${gradle_distributions}/gradle-${gradle_distribution_version}/bin/gradle" ] \
        || fail "the extracted Gradle ${gradle_distribution_version} has no launcher"

    gradle_banner=$(
        "${gradle_distributions}/gradle-${gradle_distribution_version}/bin/gradle" \
            --quiet --version | grep '^Gradle '
    )

    printf '%s\n' "${gradle_banner}"

    [ "${gradle_banner}" = "Gradle ${gradle_distribution_version}" ] \
        || fail "the pinned launcher reports '${gradle_banner}' instead of Gradle ${gradle_distribution_version}"
}

# Fails where a Maven run printed a stack trace. Maven's own '[Help 1]' link
# names the mojo exception class, so only frames and causes can be matched,
# unlike in the command line tool's own output.
check_no_stack_trace() {
    if printf '%s\n' "$1" | grep -qE '^[[:space:]]+at .*\(|Caused by:'; then
        fail "$2 printed a stack trace: $1"
    fi
}

# Verifies one handled failure of the Gradle recipe over a sample copy the
# command line tool is run in first, so that the build must fail with the tool's
# own diagnostics, each of them a whole line of the build output.
check_gradle_failure() {
    local failure_sample_dir=$1
    local description=$2
    local cli_output
    local cli_status
    local diagnostics
    local build_output
    local build_status
    local leftover

    set +e
    cli_output=$(cd "${failure_sample_dir}" && java -jar "${cli_jar}" generate 2>&1)
    cli_status=$?
    set -e

    [ "${cli_status}" -eq 1 ] \
        || fail "${description} exited with ${cli_status} instead of 1: ${cli_output}"

    diagnostics=$(printf '%s\n' "${cli_output}" | grep '^sqlcj: ')

    [ -n "${diagnostics}" ] \
        || fail "${description} printed no 'sqlcj: ' diagnostic: ${cli_output}"

    printf '%s\n' "${diagnostics}"

    set +e
    build_output=$(sample_gradle "${failure_sample_dir}" build 2>&1)
    build_status=$?
    set -e

    [ "${build_status}" -ne 0 ] \
        || fail "${description} did not fail the build on Gradle ${gradle_version}: ${build_output}"

    while IFS= read -r diagnostic; do
        printf '%s\n' "${build_output}" | grep -qxF "${diagnostic}" \
            || fail "Gradle ${gradle_version} did not report '${diagnostic}': ${build_output}"
    done <<< "${diagnostics}"

    check_no_stack_trace "${build_output}" "${description} on Gradle ${gradle_version}"

    # Gradle creates the output directory the task declares before running it,
    # so only a generated file left behind is a failure.
    if [ -d "${failure_sample_dir}/build/generated-sources" ]; then
        leftover=$(find "${failure_sample_dir}/build/generated-sources" -type f | sort)

        [ -z "${leftover}" ] \
            || fail "${description} left ${leftover} behind"
    fi
}

# Applies the plain sample's migrations to a freshly dropped schema, since the
# sample expects empty tables on every run.
#
# psql accepts the JDBC URL as a connection URI once the 'jdbc:' prefix is
# removed, so the sample and the migration reset share one setting.
reset_sample_schema() {
    PGPASSWORD="${db_password}" psql \
        --set=ON_ERROR_STOP=1 \
        --quiet \
        --username "${db_user}" \
        --command 'DROP TABLE IF EXISTS books, authors; DROP TYPE IF EXISTS book_format;' \
        --file "$1/sql/migrations/V1__create_authors_and_books.sql" \
        --file "$1/sql/migrations/V2__add_author_created_at_and_book_index.sql" \
        --file "$1/sql/migrations/V3__add_book_format_tags_and_details.sql" \
        --file "$1/sql/migrations/V4__add_author_updated_at.sql" \
        "${jdbc_url#jdbc:}"
}

command -v psql >/dev/null 2>&1 || fail "psql is required to apply the sample migrations"
command -v curl >/dev/null 2>&1 \
    || fail "curl is required to download the pinned Maven and Gradle distributions"
command -v sha512sum >/dev/null 2>&1 || fail "sha512sum is required to verify the pinned Maven distributions"
command -v sha256sum >/dev/null 2>&1 || fail "sha256sum is required to verify the pinned Gradle distributions"
command -v unzip >/dev/null 2>&1 || fail "unzip is required to extract the pinned Gradle distributions"

log "Staging the reactor into ${local_repo}"

mvn --batch-mode --no-transfer-progress \
    -f "${repo_root}/pom.xml" \
    -Dmaven.repo.local="${local_repo}" \
    -Dmaven.test.skip=true \
    install

version=$(
    mvn --batch-mode --no-transfer-progress --quiet \
        -f "${repo_root}/pom.xml" \
        -Dmaven.repo.local="${local_repo}" \
        -Dexpression=project.version \
        -DforceStdout \
        help:evaluate | tail -n 1 | tr -d '[:space:]'
)

[ -n "${version}" ] || fail "could not determine the reactor version"

log "Verifying the staged artifacts for version ${version}"

cli_jar="${local_repo}/org/sqlcj/sqlcj-cli/${version}/sqlcj-cli-${version}.jar"
runtime_jar="${local_repo}/org/sqlcj/sqlcj-runtime/${version}/sqlcj-runtime-${version}.jar"
starter_jar="${local_repo}/org/sqlcj/sqlcj-spring-boot-starter/${version}/sqlcj-spring-boot-starter-${version}.jar"
plugin_jar="${local_repo}/org/sqlcj/sqlcj-maven-plugin/${version}/sqlcj-maven-plugin-${version}.jar"
bom_pom="${local_repo}/org/sqlcj/sqlcj-bom/${version}/sqlcj-bom-${version}.pom"

[ -f "${cli_jar}" ] || fail "the staged CLI is missing: ${cli_jar}"
[ -f "${runtime_jar}" ] || fail "the staged runtime is missing: ${runtime_jar}"
[ -f "${starter_jar}" ] || fail "the staged Spring Boot starter is missing: ${starter_jar}"
[ -f "${plugin_jar}" ] || fail "the staged Maven plugin is missing: ${plugin_jar}"
[ -f "${bom_pom}" ] || fail "the staged bill of materials is missing: ${bom_pom}"

reported_version=$(java -jar "${cli_jar}" version | tr -d '[:space:]')

[ "${reported_version}" = "${version}" ] \
    || fail "the packaged CLI reports '${reported_version}' instead of '${version}'"

log "Downloading the pinned Maven distributions"

mkdir -p "${maven_distributions}"

for maven_version in ${pinned_maven_versions}; do
    install_maven "${maven_version}"
done

log "Downloading the pinned Gradle distributions"

mkdir -p "${gradle_distributions}"

for gradle_version in ${pinned_gradle_versions}; do
    install_gradle "${gradle_version}"
done

log "Pinning the staged repository for the Gradle builds"

# The Gradle sample declares Maven Central alone, so the staged repository is
# added here, as the only source of 'org.sqlcj'. 'mavenLocal()' reads the
# '-Dmaven.repo.local' every Gradle build below passes.
cat > "${gradle_init_script}" <<'INIT'
allprojects {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroup 'org.sqlcj' }
        }
    }
}
INIT

log "Verifying the staged runtime's dependencies"

runtime_consumer_dir="${workspace}/runtime-consumer"
mkdir -p "${runtime_consumer_dir}"

cat > "${runtime_consumer_dir}/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>sqlcj-runtime-consumer</artifactId>
    <version>1.0.0-SNAPSHOT</version>

    <dependencies>
        <dependency>
            <groupId>org.sqlcj</groupId>
            <artifactId>sqlcj-runtime</artifactId>
            <version>${version}</version>
        </dependency>
    </dependencies>
</project>
POM

runtime_classpath_file="${workspace}/runtime-consumer-classpath.txt"

mvn --batch-mode --no-transfer-progress \
    -f "${runtime_consumer_dir}/pom.xml" \
    -Dmaven.repo.local="${local_repo}" \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
    "-Dmdep.outputFile=${runtime_classpath_file}"

runtime_dependencies=$(tr ':' '\n' < "${runtime_classpath_file}" | sed '/^[[:space:]]*$/d')

tr ':' '\n' < "${runtime_classpath_file}"

runtime_dependency_count=$(printf '%s\n' "${runtime_dependencies}" | wc -l)

[ "${runtime_dependency_count}" -eq 2 ] \
    || fail "a consumer of the staged runtime resolves ${runtime_dependency_count} artifacts instead of 2: ${runtime_dependencies}"

printf '%s\n' "${runtime_dependencies}" | grep -q "/sqlcj-runtime-${version}\.jar$" \
    || fail "a consumer of the staged runtime does not resolve it: ${runtime_dependencies}"

jspecify_count=$(printf '%s\n' "${runtime_dependencies}" | grep -c '/org/jspecify/jspecify/' || true)

[ "${jspecify_count}" -eq 1 ] \
    || fail "a consumer of the staged runtime resolves ${jspecify_count} JSpecify artifacts instead of 1: ${runtime_dependencies}"

log "Verifying the handled configuration failure"

failure_dir="${workspace}/handled-failure"
mkdir -p "${failure_dir}"

set +e
failure_output=$(cd "${failure_dir}" && java -jar "${cli_jar}" generate 2>&1)
failure_status=$?
set -e

[ "${failure_status}" -eq 1 ] \
    || fail "a missing configuration file exited with ${failure_status} instead of 1"

printf '%s\n' "${failure_output}" | grep -q '^sqlcj: ' \
    || fail "the handled failure did not print an 'sqlcj: ' diagnostic: ${failure_output}"

if printf '%s\n' "${failure_output}" | grep -qE 'Exception|^[[:space:]]+at .*\('; then
    fail "the handled failure printed a stack trace: ${failure_output}"
fi

failure_diagnostic=$(printf '%s\n' "${failure_output}" | grep '^sqlcj: ')

log "Verifying the handled configuration failure of the plugin"

# A project in the directory the command line tool just failed in, so that the
# plugin must report the tool's own diagnostic. The runtime-version check comes
# before the configuration file, so the project declares the staged runtime.
cat > "${failure_dir}/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>sqlcj-configuration-failure</artifactId>
    <version>1.0.0-SNAPSHOT</version>

    <dependencies>
        <dependency>
            <groupId>org.sqlcj</groupId>
            <artifactId>sqlcj-runtime</artifactId>
            <version>${version}</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.sqlcj</groupId>
                <artifactId>sqlcj-maven-plugin</artifactId>
                <version>${version}</version>
                <executions>
                    <execution>
                        <goals>
                            <goal>generate</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
        </plugins>
    </build>
</project>
POM

set +e
plugin_failure_output=$(scratch_mvn "${failure_dir}" generate-sources 2>&1)
plugin_failure_status=$?
set -e

[ "${plugin_failure_status}" -ne 0 ] \
    || fail "a missing configuration file did not fail the build: ${plugin_failure_output}"

printf '%s\n' "${plugin_failure_output}" | grep -qF "[ERROR] ${failure_diagnostic}" \
    || fail "the plugin did not report '${failure_diagnostic}': ${plugin_failure_output}"

printf '%s\n' "${plugin_failure_output}" \
    | grep -qF 'sqlcj generation failed; see the diagnostics above' \
    || fail "the plugin did not fail with its own message: ${plugin_failure_output}"

check_no_stack_trace "${plugin_failure_output}" "the missing configuration file"

log "Copying the external sample to ${sample_dir}"

cp -R "${repo_root}/examples/maven-postgresql" "${sample_dir}"
rm -rf "${sample_dir}/target"

generated_root="${sample_dir}/target/generated-sources/sqlcj"
generated_package="${generated_root}/com/example/app/db"
manifest_file="${generated_package}/sqlcj-manifest.txt"

elsewhere_dir="${workspace}/elsewhere"
first_generation="${workspace}/first-generation"

mkdir -p "${elsewhere_dir}"

log "Generating with --config from another working directory"

(cd "${elsewhere_dir}" && java -jar "${cli_jar}" generate --config ../sample/sqlcj.yaml)

[ -f "${generated_package}/repositories/AuthorRepository.java" ] \
    || fail "generating with --config did not write \
${generated_package}/repositories/AuthorRepository.java"

[ -f "${manifest_file}" ] \
    || fail "generating with --config did not write ${manifest_file}"

elsewhere_entries=$(ls -A "${elsewhere_dir}")

[ -z "${elsewhere_entries}" ] \
    || fail "generating with --config wrote into the working directory: ${elsewhere_entries}"

cp -R "${generated_root}" "${first_generation}"

log "Regenerating to compare the generated bytes"

(cd "${elsewhere_dir}" && java -jar "${cli_jar}" generate --config ../sample/sqlcj.yaml)

diff -r "${first_generation}" "${generated_root}" \
    || fail "regenerating the sample did not reproduce the previous output byte for byte"

log "Verifying stale repository cleanup"

regeneration_dir="${workspace}/regeneration"
mkdir -p "${regeneration_dir}"

regeneration_root="${regeneration_dir}/generated"
regeneration_package="${regeneration_root}/com/example/app/db"
other_package="${regeneration_root}/com/example/app/other"
regeneration_manifest="${regeneration_package}/sqlcj-manifest.txt"

cat > "${regeneration_dir}/sqlcj.yaml" <<'YAML'
version: "1"
sql:
  - name: Author
    schema: ../sample/sql/migrations
    queries: ../sample/sql/queries.sql
  - name: Library
    schema: ../sample/sql/migrations
    queries: ../sample/sql/queries.sql
java:
  package: com.example.app.db
  out: generated
YAML

cat > "${regeneration_dir}/other.yaml" <<'YAML'
version: "1"
sql:
  - name: Other
    schema: ../sample/sql/migrations
    queries: ../sample/sql/queries.sql
java:
  package: com.example.app.other
  out: generated
YAML

(cd "${elsewhere_dir}" && java -jar "${cli_jar}" generate \
    --config ../regeneration/sqlcj.yaml)

for generated in repositories/AuthorRepository repositories/LibraryRepository \
    rows/AuthorsRow rows/BooksRow enums/BookFormat; do
    [ -f "${regeneration_package}/${generated}.java" ] \
        || fail "the renamed-entry setup is missing ${regeneration_package}/${generated}.java"
done

shared_row_count=$(find "${regeneration_package}" -type f -name 'AuthorsRow.java' | wc -l)

[ "${shared_row_count}" -eq 1 ] \
    || fail "expected the two entries to share 1 row record but found ${shared_row_count}"

shared_enum_count=$(find "${regeneration_package}" -type f -name 'BookFormat.java' | wc -l)

[ "${shared_enum_count}" -eq 1 ] \
    || fail "expected the two entries to share 1 enum but found ${shared_enum_count}"

log "Generating a second configuration into the same output directory"

(cd "${elsewhere_dir}" && java -jar "${cli_jar}" generate \
    --config ../regeneration/other.yaml)

for generated in repositories/OtherRepository rows/AuthorsRow rows/BooksRow \
    enums/BookFormat; do
    [ -f "${other_package}/${generated}.java" ] \
        || fail "the second configuration is missing ${other_package}/${generated}.java"
done

for generated in repositories/AuthorRepository repositories/LibraryRepository \
    rows/AuthorsRow rows/BooksRow enums/BookFormat; do
    [ -f "${regeneration_package}/${generated}.java" ] \
        || fail "the second configuration deleted ${regeneration_package}/${generated}.java"
done

other_files=$(cd "${other_package}" && find . -type f | sort)

cat > "${regeneration_dir}/sqlcj.yaml" <<'YAML'
version: "1"
sql:
  - name: Writer
    schema: ../sample/sql/migrations
    queries: ../sample/sql/queries.sql
java:
  package: com.example.app.db
  out: generated
YAML

(cd "${elsewhere_dir}" && java -jar "${cli_jar}" generate \
    --config ../regeneration/sqlcj.yaml)

for repository in AuthorRepository LibraryRepository; do
    if [ -e "${regeneration_package}/repositories/${repository}.java" ]; then
        fail "regenerating left the stale \
${regeneration_package}/repositories/${repository}.java behind"
    fi
done

stale_count=$(find "${regeneration_package}" -type f -name '*.java' | wc -l)

[ "${stale_count}" -eq 4 ] \
    || fail "expected 4 generated sources after the rename but found ${stale_count}"

for generated in repositories/WriterRepository rows/AuthorsRow rows/BooksRow \
    enums/BookFormat; do
    [ -f "${regeneration_package}/${generated}.java" ] \
        || fail "the surviving generated sources are missing \
${regeneration_package}/${generated}.java"
done

surviving_other_files=$(cd "${other_package}" && find . -type f | sort)

[ "${other_files}" = "${surviving_other_files}" ] \
    || fail "regenerating one package changed the other package: ${surviving_other_files}"

expected_manifest="${workspace}/expected-manifest.txt"
cat > "${expected_manifest}" <<'MANIFEST'
# Code generated by sqlcj. DO NOT EDIT.
# sqlcj reads this file when it next generates this package: it deletes the
# files listed below that it no longer generates, and it refuses to generate
# this package from any configuration file other than the one named below.
# This file is safe to delete only together with the files it lists, for
# example with the whole output directory.
# config: ../sqlcj.yaml
com/example/app/db/enums/BookFormat.java
com/example/app/db/repositories/WriterRepository.java
com/example/app/db/rows/AuthorsRow.java
com/example/app/db/rows/BooksRow.java
MANIFEST

cmp "${expected_manifest}" "${regeneration_manifest}" \
    || fail "the manifest does not list the surviving files alone: \
$(cat "${regeneration_manifest}")"

log "Generating sources with the packaged CLI"

(cd "${sample_dir}" && java -jar "${cli_jar}" generate)

for generated in repositories/AuthorRepository rows/AuthorsRow rows/BooksRow \
    enums/BookFormat; do
    [ -f "${generated_package}/${generated}.java" ] \
        || fail "the expected generated source is missing: ${generated_package}/${generated}.java"
done

generated_count=$(find "${generated_root}" -type f -name '*.java' | wc -l)

[ "${generated_count}" -eq 4 ] \
    || fail "expected 4 generated sources but found ${generated_count}"

for method in createAuthor getAuthor findAuthor listAuthors updateAuthorBio deleteAuthor \
    searchAuthors countAuthors listAuthorPage createBook listAuthorBooks \
    createCatalogedBook listBooksByFormat filterAuthors renameAuthor \
    countBooksByAuthor upsertAuthor listAuthorsByIds; do
    grep -q " ${method}(" "${generated_package}/repositories/AuthorRepository.java" \
        || fail "the generated repository is missing the ${method} method"
done

grep -q "LocalDateTime createdAt" "${generated_package}/rows/AuthorsRow.java" \
    || fail "the generated row is missing the column the second migration adds"

grep -q "LocalDateTime updatedAt" "${generated_package}/rows/AuthorsRow.java" \
    || fail "the generated row is missing the column the fourth migration adds"

diff -r "${first_generation}" "${generated_root}" \
    || fail "generating from the sample directory did not restore its first generated output"

find "${generated_root}" -type f -name '*.java' | sort

log "Verifying the sample dependency classpath"

classpath_file="${workspace}/sample-classpath.txt"

sample_mvn org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
    "-Dmdep.outputFile=${classpath_file}"

grep -q "sqlcj-runtime-${version}.jar" "${classpath_file}" \
    || fail "the sample classpath does not use the staged runtime artifact"

if grep -q "${repo_root}" "${classpath_file}"; then
    fail "the sample classpath references the sqlcj source tree: $(cat "${classpath_file}")"
fi

tr ':' '\n' < "${classpath_file}"

export SQLCJ_SAMPLE_JDBC_URL="${jdbc_url}"
export SQLCJ_SAMPLE_DB_USER="${db_user}"
export SQLCJ_SAMPLE_DB_PASSWORD="${db_password}"

for maven_label in system ${pinned_maven_versions}; do
    if [ "${maven_label}" = "system" ]; then
        mvn_command=mvn
    else
        mvn_command="${maven_distributions}/apache-maven-${maven_label}/bin/mvn"

        maven_banner=$("${mvn_command}" --batch-mode --version | head -n 1)

        printf '%s\n' "${maven_banner}"

        case "${maven_banner}" in
            "Apache Maven ${maven_label} "*) ;;
            *) fail "the pinned launcher reports '${maven_banner}' instead of Maven ${maven_label}" ;;
        esac
    fi

    log "Copying the external sample for the ${maven_label} Maven"

    plugin_sample_dir="${workspace}/plugin-sample-${maven_label}"

    cp -R "${repo_root}/examples/maven-postgresql" "${plugin_sample_dir}"
    rm -rf "${plugin_sample_dir}/target"

    log "Applying the sample migrations to ${jdbc_url}"

    reset_sample_schema "${plugin_sample_dir}"

    log "Packaging the sample with the plugin on the ${maven_label} Maven"

    plugin_sample_mvn package

    plugin_generated_root="${plugin_sample_dir}/target/generated-sources/sqlcj"

    diff -r "${first_generation}" "${plugin_generated_root}" \
        || fail "the plugin on the ${maven_label} Maven did not generate the command line tool's output byte for byte"

    log "Running the sample built on the ${maven_label} Maven against PostgreSQL"

    plugin_sample_output="${workspace}/plugin-sample-output-${maven_label}.txt"

    plugin_sample_mvn exec:java | tee "${plugin_sample_output}"

    grep -q 'sqlcj sample verification passed' "${plugin_sample_output}" \
        || fail "the sample built on the ${maven_label} Maven did not report a successful run"
done

log "Verifying the handled query failure of the plugin"

query_failure_dir="${workspace}/handled-query-failure"

cp -R "${repo_root}/examples/maven-postgresql" "${query_failure_dir}"
rm -rf "${query_failure_dir}/target"

# A query whose placeholders start past the first one, which the compiler
# rejects by name, so both the command line tool and the plugin must report it
# with the same file, line, and reason.
cat >> "${query_failure_dir}/sql/queries.sql" <<'SQL'

-- name: BrokenAuthor :one
SELECT *
FROM authors
WHERE id = $2;
SQL

set +e
query_failure_output=$(cd "${query_failure_dir}" && java -jar "${cli_jar}" generate 2>&1)
query_failure_status=$?
set -e

[ "${query_failure_status}" -eq 1 ] \
    || fail "a rejected query exited with ${query_failure_status} instead of 1: ${query_failure_output}"

query_failure_diagnostics=$(printf '%s\n' "${query_failure_output}" | grep '^sqlcj: ')

[ -n "${query_failure_diagnostics}" ] \
    || fail "a rejected query printed no 'sqlcj: ' diagnostic: ${query_failure_output}"

printf '%s\n' "${query_failure_diagnostics}"

set +e
query_build_output=$(scratch_mvn "${query_failure_dir}" \
    -Dsqlcj.version="${version}" \
    package 2>&1)
query_build_status=$?
set -e

[ "${query_build_status}" -ne 0 ] \
    || fail "a rejected query did not fail the build: ${query_build_output}"

while IFS= read -r diagnostic; do
    printf '%s\n' "${query_build_output}" | grep -qF "[ERROR] ${diagnostic}" \
        || fail "the plugin did not report '${diagnostic}': ${query_build_output}"
done <<< "${query_failure_diagnostics}"

check_no_stack_trace "${query_build_output}" "the rejected query"

if [ -e "${query_failure_dir}/target/generated-sources" ]; then
    fail "the rejected query left \
$(find "${query_failure_dir}/target/generated-sources" -type f | sort) behind"
fi

log "Verifying the refused build on another sqlcj runtime version"

mismatch_runtime_version=0.0.0-mismatch
mismatch_dir="${workspace}/runtime-mismatch"
mkdir -p "${mismatch_dir}"

# The staged runtime JAR, installed under another version, is the cheapest
# runtime a project can resolve that the plugin does not match.
(cd "${workspace}" && mvn --batch-mode --no-transfer-progress \
    -Dmaven.repo.local="${local_repo}" \
    org.apache.maven.plugins:maven-install-plugin:3.1.4:install-file \
    -Dfile="${runtime_jar}" \
    -DgroupId=org.sqlcj \
    -DartifactId=sqlcj-runtime \
    -Dversion="${mismatch_runtime_version}" \
    -Dpackaging=jar)

cat > "${mismatch_dir}/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>sqlcj-runtime-mismatch</artifactId>
    <version>1.0.0-SNAPSHOT</version>

    <dependencies>
        <dependency>
            <groupId>org.sqlcj</groupId>
            <artifactId>sqlcj-runtime</artifactId>
            <version>${mismatch_runtime_version}</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.sqlcj</groupId>
                <artifactId>sqlcj-maven-plugin</artifactId>
                <version>${version}</version>
                <executions>
                    <execution>
                        <goals>
                            <goal>generate</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
        </plugins>
    </build>
</project>
POM

set +e
mismatch_output=$(scratch_mvn "${mismatch_dir}" generate-sources 2>&1)
mismatch_status=$?
set -e

[ "${mismatch_status}" -ne 0 ] \
    || fail "another runtime version did not fail the build: ${mismatch_output}"

mismatch_diagnostic="The project uses sqlcj-runtime ${mismatch_runtime_version}, but \
sqlcj-maven-plugin is ${version}; use one sqlcj version for both, for example by \
importing org.sqlcj:sqlcj-bom ${version} and setting the plugin to the same version"

printf '%s\n' "${mismatch_output}" | grep -qF "[ERROR] sqlcj: ${mismatch_diagnostic}" \
    || fail "the plugin did not report '${mismatch_diagnostic}': ${mismatch_output}"

check_no_stack_trace "${mismatch_output}" "another runtime version"

if [ -e "${mismatch_dir}/target/generated-sources" ]; then
    fail "another runtime version left \
$(find "${mismatch_dir}/target/generated-sources" -type f | sort) behind"
fi

for spring_boot_version in 4.0.9 4.1.2; do
    log "Copying the external Spring Boot sample for Spring Boot ${spring_boot_version}"

    spring_sample_dir="${workspace}/spring-boot-sample-${spring_boot_version}"

    cp -R "${repo_root}/examples/spring-boot-postgresql" "${spring_sample_dir}"
    rm -rf "${spring_sample_dir}/target"

    spring_generated_root="${spring_sample_dir}/target/generated-sources/sqlcj"
    spring_generated_package="${spring_generated_root}/com/example/app/db"

    log "Packaging the Spring Boot sample with the plugin"

    spring_sample_mvn package

    for generated in repositories/AuthorRepository repositories/BookRepository \
        rows/AuthorsRow rows/BooksRow; do
        [ -f "${spring_generated_package}/${generated}.java" ] \
            || fail "the Spring Boot sample is missing ${spring_generated_package}/${generated}.java"
    done

    spring_generated_count=$(find "${spring_generated_root}" -type f -name '*.java' | wc -l)

    [ "${spring_generated_count}" -eq 4 ] \
        || fail "expected 4 generated Spring Boot sample sources but found ${spring_generated_count}"

    find "${spring_generated_root}" -type f -name '*.java' | sort

    # The marker is printed rather than matched quietly, so the run records
    # that both repositories import and carry the annotation the starter scans for.
    for repository in AuthorRepository BookRepository; do
        repository_file="${spring_generated_package}/repositories/${repository}.java"
        { grep -H '^import org\.sqlcj\.runtime\.GeneratedRepository;$' "${repository_file}" \
            && grep -H '^@GeneratedRepository$' "${repository_file}"; } \
            || fail "the generated ${repository} does not carry the marker the starter scans for"
    done

    log "Verifying the Spring Boot sample dependency classpath"

    spring_classpath_file="${workspace}/spring-boot-sample-classpath-${spring_boot_version}.txt"

    spring_sample_mvn org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
        "-Dmdep.outputFile=${spring_classpath_file}"

    grep -q "sqlcj-spring-boot-starter-${version}.jar" "${spring_classpath_file}" \
        || fail "the Spring Boot sample classpath does not use the staged starter artifact"

    grep -q "sqlcj-runtime-${version}.jar" "${spring_classpath_file}" \
        || fail "the Spring Boot sample classpath does not use the staged runtime artifact"

    grep -q "/spring-boot-${spring_boot_version}.jar" "${spring_classpath_file}" \
        || fail "the Spring Boot sample classpath does not run on Spring Boot ${spring_boot_version}"

    if grep -q "${repo_root}" "${spring_classpath_file}"; then
        fail "the Spring Boot sample classpath references the sqlcj source tree: $(cat "${spring_classpath_file}")"
    fi

    # The starter's dependency on the command line tool is test scope, so it
    # must not reach a consumer of the published starter.
    if grep -q 'sqlcj-cli-' "${spring_classpath_file}"; then
        fail "the Spring Boot sample classpath reaches the command line tool: $(cat "${spring_classpath_file}")"
    fi

    tr ':' '\n' < "${spring_classpath_file}"

    log "Resetting the Spring Boot sample schema in ${jdbc_url}"

    PGPASSWORD="${db_password}" psql \
        --set=ON_ERROR_STOP=1 \
        --quiet \
        --username "${db_user}" \
        --command 'DROP TABLE IF EXISTS books, authors; DROP TYPE IF EXISTS book_format;' \
        --file "${spring_sample_dir}/sql/migrations/V1__create_authors_and_books.sql" \
        "${jdbc_url#jdbc:}"

    log "Running the Spring Boot sample on Spring Boot ${spring_boot_version}"

    spring_sample_output="${workspace}/spring-boot-sample-output-${spring_boot_version}.txt"

    spring_sample_mvn spring-boot:run | tee "${spring_sample_output}"

    grep -q '^rolled back: ' "${spring_sample_output}" \
        || fail "the Spring Boot sample did not report a rolled back transaction"

    grep -q 'sqlcj spring boot sample verification passed' "${spring_sample_output}" \
        || fail "the Spring Boot sample did not report a successful run"
done

for gradle_version in ${pinned_gradle_versions}; do
    log "Copying the external Gradle sample for Gradle ${gradle_version}"

    gradle_sample_dir="${workspace}/gradle-sample-${gradle_version}"

    cp -R "${repo_root}/examples/gradle-postgresql" "${gradle_sample_dir}"

    log "Applying the sample migrations to ${jdbc_url}"

    reset_sample_schema "${gradle_sample_dir}"

    log "Building the Gradle sample on Gradle ${gradle_version}"

    sample_gradle "${gradle_sample_dir}" build

    gradle_generated_root="${gradle_sample_dir}/build/generated-sources/sqlcj"

    diff -r "${first_generation}" "${gradle_generated_root}" \
        || fail "Gradle ${gradle_version} did not generate the command line tool's output byte for byte"

    log "Running the Gradle sample built on Gradle ${gradle_version} against PostgreSQL"

    gradle_sample_output="${workspace}/gradle-sample-output-${gradle_version}.txt"

    sample_gradle "${gradle_sample_dir}" run | tee "${gradle_sample_output}"

    grep -q 'sqlcj sample verification passed' "${gradle_sample_output}" \
        || fail "the sample built on Gradle ${gradle_version} did not report a successful run"

    log "Rebuilding the Gradle sample on Gradle ${gradle_version}"

    gradle_rebuild_output="${workspace}/gradle-sample-rebuild-${gradle_version}.txt"

    sample_gradle "${gradle_sample_dir}" build | tee "${gradle_rebuild_output}"

    grep -qxF '> Task :generateSqlcj UP-TO-DATE' "${gradle_rebuild_output}" \
        || fail "rebuilding on Gradle ${gradle_version} did not report the generation task up to \
date: $(cat "${gradle_rebuild_output}")"

    log "Verifying the handled query failure of the Gradle recipe on Gradle ${gradle_version}"

    gradle_query_failure_dir="${workspace}/gradle-query-failure-${gradle_version}"

    cp -R "${repo_root}/examples/gradle-postgresql" "${gradle_query_failure_dir}"

    # The query the plugin checks are run with, so that both build integrations
    # are shown to report one rejected query the same way.
    cat >> "${gradle_query_failure_dir}/sql/queries.sql" <<'SQL'

-- name: BrokenAuthor :one
SELECT *
FROM authors
WHERE id = $2;
SQL

    check_gradle_failure "${gradle_query_failure_dir}" "a rejected query"

    log "Verifying the handled configuration failure of the Gradle recipe on Gradle ${gradle_version}"

    gradle_config_failure_dir="${workspace}/gradle-configuration-failure-${gradle_version}"

    cp -R "${repo_root}/examples/gradle-postgresql" "${gradle_config_failure_dir}"

    # The one configuration value the loader rejects without touching the SQL,
    # so that the recipe's diagnostic comes from the configuration file alone.
    sed 's/^version: "1"$/version: "2"/' "${gradle_config_failure_dir}/sqlcj.yaml" \
        > "${workspace}/gradle-configuration-failure-${gradle_version}.yaml"

    mv "${workspace}/gradle-configuration-failure-${gradle_version}.yaml" \
        "${gradle_config_failure_dir}/sqlcj.yaml"

    grep -q '^version: "2"$' "${gradle_config_failure_dir}/sqlcj.yaml" \
        || fail "the configuration failure copy still declares a supported version: \
$(cat "${gradle_config_failure_dir}/sqlcj.yaml")"

    check_gradle_failure "${gradle_config_failure_dir}" "an unsupported configuration version"
done

log "Release verification passed for version ${version}"
