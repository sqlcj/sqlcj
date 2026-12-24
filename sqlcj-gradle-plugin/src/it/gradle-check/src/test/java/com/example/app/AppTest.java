package com.example.app;

import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the quickstart's own program against PostgreSQL, which loads the
 * quickstart's schema when it starts, as the page's container does.
 */
class AppTest {

    @Test
    void shouldPrintTheSameUserOnEveryRun() {
        try (
            PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withCopyFileToContainer(
                    MountableFile.forHostPath("sql/schema.sql"),
                    "/docker-entrypoint-initdb.d/schema.sql"
                )
        ) {
            postgres.start();

            // The container's URL already has a query string.
            String url = postgres.getJdbcUrl()
                + "&user=" + postgres.getUsername()
                + "&password=" + postgres.getPassword();

            String firstRun = run(url);

            assertTrue(
                firstRun.matches("UsersRow\\[id=1, name=Ada Lovelace, email=ada@example\\.com, createdAt=\\S+Z]"),
                firstRun
            );
            assertEquals(firstRun, run(url));

            PGSimpleDataSource dataSource = new PGSimpleDataSource();

            dataSource.setUrl(url);

            UserRepository userRepository =
                new UserRepository(new JdbcQueryExecutor(dataSource));

            Optional<UsersRow> user = userRepository.findUserByEmail("ada@example.com");

            assertEquals(List.of(user.orElseThrow()), userRepository.listUsers());
        }
    }

    /** Runs the program and returns what it printed. */
    private static String run(String url) {
        PrintStream standardOutput = System.out;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();

        System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));

        try {
            App.main(new String[] {url});
        } finally {
            System.setOut(standardOutput);
        }

        return printed.toString(StandardCharsets.UTF_8).trim();
    }
}
