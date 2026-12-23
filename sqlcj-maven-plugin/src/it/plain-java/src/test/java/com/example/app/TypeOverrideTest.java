package com.example.app;

import com.example.app.overrides.repositories.LibraryRepository;
import com.example.app.overrides.rows.BooksRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Runs the repository the second execution of the sqlcj Maven plugin generated
 * from {@code sqlcj-overrides.yaml} against PostgreSQL, through the converters
 * in this project's own sources. It has a database of its own, because
 * {@link AuthorRepositoryTest} counts the rows of its database.
 */
class TypeOverrideTest {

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
            // Every version is one digit, so name order is version order.
            for (Path migration : files.sorted().toList()) {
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

    @Test
    void shouldReadAndBindTheApplicationsTypes() {
        LibraryRepository library = new LibraryRepository(new JdbcQueryExecutor(dataSource));
        JsonNode details = JsonMapper.shared().readTree("{\"pages\": 3, \"topics\": [\"notes\"]}");

        AuthorId ada = library.createAuthor("Ada Lovelace");
        AuthorId charles = library.createAuthor("Charles Babbage");
        AuthorId mary = library.createAuthor("Mary Somerville");

        BooksRow detailed = library.createBook(ada, "Note G", details);
        BooksRow plain = library.createBook(charles, "Passages", null);

        library.createBook(mary, "Mechanism of the Heavens", null);

        assertEquals(ada, detailed.authorId());
        assertEquals(details, detailed.details());
        assertEquals(charles, plain.authorId());
        assertNull(plain.details());

        assertEquals(
            List.of(detailed, plain),
            library.listBooksByAuthors(List.of(ada, charles))
        );
    }
}
