package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.rows.AuthorsRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the repository the staged command line tool generated from this
 * project's {@code sqlcj.yaml}, through the Gradle recipe's
 * {@code generateSqlcj} task, against PostgreSQL and the staged runtime's
 * {@link JdbcQueryExecutor}.
 */
class AuthorRepositoryTest {

    private static PostgreSQLContainer<?> postgres;

    private static PGSimpleDataSource dataSource;

    /** Starts the database and applies the migrations in version order. */
    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

        postgres.start();

        dataSource = new PGSimpleDataSource();

        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());

        try (
            Stream<Path> files = Files.list(Path.of("sql", "migrations"));
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()
        ) {
            List<Path> migrations = files
                .sorted(Comparator.comparingInt(AuthorRepositoryTest::migrationVersion))
                .toList();

            assertEquals(4, migrations.size(), "migration count");

            for (Path migration : migrations) {
                statement.execute(Files.readString(migration));
            }
        }
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    /**
     * Inserts an author, reads it back with {@code :one}, {@code :many}, and
     * {@code :optional} queries, updates it with an {@code :exec} query, and
     * reads a missing id as an empty result.
     */
    @Test
    void shouldRunTheGeneratedRepositoryAgainstPostgres() {
        AuthorRepository authors = new AuthorRepository(new JdbcQueryExecutor(dataSource));

        AuthorsRow created = authors.createAuthor("Ada Lovelace", "First programmer");

        assertNotNull(created.id(), "CreateAuthor returned no database-generated id");
        assertEquals("Ada Lovelace", created.name());
        assertEquals("First programmer", created.bio());

        AuthorsRow read = authors.getAuthor(created.id());

        assertEquals(created.id(), read.id());
        assertEquals("Ada Lovelace", read.name());

        List<AuthorsRow> listed = authors.listAuthors();

        assertEquals(1, listed.size());
        assertEquals(created.id(), listed.get(0).id());

        Optional<AuthorsRow> found = authors.findAuthor(created.id());

        assertTrue(found.isPresent(), "FindAuthor returned no row for the created author");
        assertEquals("Ada Lovelace", found.get().name());

        assertTrue(authors.findAuthor(-1L).isEmpty(), "FindAuthor returned a row for a missing id");

        assertEquals(1, authors.updateAuthorBio(created.id(), "Mathematician"));
        assertEquals("Mathematician", authors.getAuthor(created.id()).bio());
    }

    /** Reads the version of a migration named {@code V<version>__<description>.sql}. */
    private static int migrationVersion(Path migration) {
        String name = migration.getFileName().toString();

        return Integer.parseInt(name.substring(1, name.indexOf("__")));
    }
}
