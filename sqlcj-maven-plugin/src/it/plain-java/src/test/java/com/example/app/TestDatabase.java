package com.example.app;

import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One PostgreSQL for every test class but {@link UserRepositoryTest}, which
 * starts its own because the testing guide shows it. Testcontainers removes the
 * container when the tests' JVM ends.
 */
final class TestDatabase {

    private static final PostgreSQLContainer<?> POSTGRES = start();

    private TestDatabase() {
    }

    /** The database without rows, whose next ids are 1. */
    static PGSimpleDataSource empty() throws SQLException {
        PGSimpleDataSource dataSource = dataSource(POSTGRES);

        execute(dataSource, "TRUNCATE users, orders RESTART IDENTITY");

        return dataSource;
    }

    static void execute(PGSimpleDataSource dataSource, String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static PostgreSQLContainer<?> start() {
        PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

        postgres.start();

        try (Stream<Path> files = Files.list(Path.of("sql", "migrations"))) {
            List<Path> migrations = files
                .sorted(Comparator.comparingInt(TestDatabase::migrationVersion))
                .toList();

            assertEquals(5, migrations.size(), "migration count");

            for (Path migration : migrations) {
                execute(dataSource(postgres), Files.readString(migration));
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        return postgres;
    }

    private static PGSimpleDataSource dataSource(PostgreSQLContainer<?> postgres) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();

        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());

        return dataSource;
    }

    /** Reads the version of a migration named {@code V<version>__<description>.sql}. */
    private static int migrationVersion(Path migration) {
        String name = migration.getFileName().toString();

        return Integer.parseInt(name.substring(1, name.indexOf("__")));
    }
}
