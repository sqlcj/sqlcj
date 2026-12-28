package com.example.app;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/** A PostgreSQL with the project's migration, seen from outside the application. */
public final class TestDatabase implements QuarkusTestResourceLifecycleManager {

    static final int POOL_SIZE = 4;

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
        .withCopyFileToContainer(
            MountableFile.forHostPath("sql/migrations/V1__create_users_and_orders.sql"),
            "/docker-entrypoint-initdb.d/V1__create_users_and_orders.sql"
        );

    /** The committed rows of each table. */
    record Stored(long users, long orders, long notes) {
    }

    /** Starts the database and returns what replaces {@code application.properties}. */
    @Override
    public Map<String, String> start() {
        POSTGRES.start();

        return Map.of(
            "quarkus.datasource.jdbc.url", POSTGRES.getJdbcUrl(),
            "quarkus.datasource.username", POSTGRES.getUsername(),
            "quarkus.datasource.password", POSTGRES.getPassword(),
            "quarkus.datasource.jdbc.max-size", String.valueOf(POOL_SIZE),
            "quarkus.datasource.jdbc.acquisition-timeout", "5S"
        );
    }

    @Override
    public void stop() {
        POSTGRES.stop();
    }

    static void empty() {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            // Fails instead of waiting for a transaction that was left open.
            statement.execute("SET lock_timeout = '5s'");
            statement.execute("TRUNCATE users, orders, notes");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static Stored stored() {
        try (
            Connection connection = connect();
            Statement statement = connection.createStatement();
            ResultSet row = statement.executeQuery(
                "SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM orders), (SELECT count(*) FROM notes)"
            )
        ) {
            row.next();

            return new Stored(row.getLong(1), row.getLong(2), row.getLong(3));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
