package com.example.app;

import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.exception.UniqueViolationException;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The test of docs/guides/testing.md, which starts a database of its own. */
class UserRepositoryTest {
    private static PostgreSQLContainer<?> postgres;
    private static UserRepository userRepository;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());
        migrate(dataSource);
        userRepository = new UserRepository(new JdbcQueryExecutor(dataSource));
    }

    private static void migrate(DataSource dataSource) throws Exception {
        try (Stream<Path> files = Files.list(Path.of("sql/migrations"));
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()) {
            for (Path file : files.sorted().toList()) {
                statement.execute(Files.readString(file));
            }
        }
    }

    @AfterAll
    static void stopPostgres() {
        postgres.stop();
    }

    @Test
    void findsAUserByEmail() {
        UsersRow ada = userRepository.createUser("Ada Lovelace", "ada@example.com");

        assertEquals(
            Optional.of(ada),
            userRepository.findUserByEmail("ada@example.com")
        );
        assertEquals(
            Optional.empty(),
            userRepository.findUserByEmail("nobody@example.com")
        );
    }

    @Test
    void rejectsASecondUserWithTheSameEmail() {
        userRepository.createUser("Grace Hopper", "grace@example.com");

        assertThrows(
            UniqueViolationException.class,
            () -> userRepository.createUser("Grace", "grace@example.com")
        );
    }
}
