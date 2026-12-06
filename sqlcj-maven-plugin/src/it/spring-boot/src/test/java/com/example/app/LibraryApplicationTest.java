package com.example.app;

import com.example.app.db.repositories.AuthorRepository;
import com.example.app.db.repositories.BookRepository;
import com.example.app.db.rows.AuthorsRow;
import com.example.app.db.rows.BooksRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Starts the application against PostgreSQL and runs the repositories the sqlcj
 * Maven plugin generated from this project's {@code sqlcj.yaml} through the
 * beans the staged starter registers.
 *
 * <p>Three steps are checked, in order: a write made through a repository bean
 * outside any transaction is stored; the {@code @Transactional} method that
 * returns normally stores both the author and the book it writes; and the
 * {@code @Transactional} method that throws leaves both counts and the list of
 * authors exactly as they were, so Spring rolled both generated writes back.
 */
class LibraryApplicationTest {

    private static final String MIGRATION = "V1__create_authors_and_books.sql";

    private static PostgreSQLContainer<?> postgres;

    /** Starts the database and creates the two tables the queries read. */
    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

        postgres.start();

        try (
            Connection connection = DriverManager.getConnection(
                postgres.getJdbcUrl(),
                postgres.getUsername(),
                postgres.getPassword()
            );
            Statement statement = connection.createStatement()
        ) {
            statement.execute(Files.readString(Path.of("sql", "migrations", MIGRATION)));
        }
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    /**
     * Takes both generated repositories and the service by injection from an
     * application that declares no sqlcj bean, and checks the untransacted
     * write, the committed transaction, and the rolled back one.
     */
    @Test
    void shouldRunTheGeneratedRepositoriesThroughTheStartersBeans() {
        try (ConfigurableApplicationContext context = SpringApplication.run(
            App.class,
            "--spring.datasource.url=" + postgres.getJdbcUrl(),
            "--spring.datasource.username=" + postgres.getUsername(),
            "--spring.datasource.password=" + postgres.getPassword()
        )) {
            AuthorRepository authors = context.getBean(AuthorRepository.class);
            BookRepository books = context.getBean(BookRepository.class);
            LibraryService library = context.getBean(LibraryService.class);

            AuthorsRow outside = authors.createAuthor("Ada Lovelace", "First programmer");

            assertNotNull(outside.id(), "CreateAuthor returned no database-generated id");
            assertEquals("Ada Lovelace", outside.name());
            assertEquals("First programmer", outside.bio());
            assertEquals(1L, authors.countAuthors(), "CountAuthors after the untransacted write");
            assertEquals(0L, books.countBooks(), "CountBooks after the untransacted write");

            String committedTitle = "The Education of a Computer";

            AuthorsRow committed = library.createAuthorWithBook(
                "Grace Hopper",
                "Compiler pioneer",
                committedTitle
            );

            assertNotNull(committed.id(), "the committed author has no database-generated id");
            assertEquals("Grace Hopper", committed.name());
            assertEquals(2L, authors.countAuthors(), "CountAuthors after the committed transaction");
            assertEquals(1L, books.countBooks(), "CountBooks after the committed transaction");

            List<BooksRow> committedBooks = books.listAuthorBooks(committed.id());

            assertEquals(1, committedBooks.size(), "ListAuthorBooks row count");
            assertEquals(committed.id(), committedBooks.get(0).authorId(), "committed book author");
            assertEquals(committedTitle, committedBooks.get(0).title(), "committed book title");

            assertThrows(
                RuntimeException.class,
                () -> library.createAuthorWithBookAndFail(
                    "Temporary Author",
                    "never stored",
                    "Never Stored"
                ),
                "the failing transaction must let its exception reach the caller"
            );

            assertEquals(2L, authors.countAuthors(), "CountAuthors after the rolled back transaction");
            assertEquals(1L, books.countBooks(), "CountBooks after the rolled back transaction");

            List<AuthorsRow> remaining = authors.listAuthors();

            assertEquals(2, remaining.size(), "ListAuthors row count after the rollback");
            assertEquals(outside.id(), remaining.get(0).id(), "first remaining author id");
            assertEquals(committed.id(), remaining.get(1).id(), "second remaining author id");
        }
    }
}
