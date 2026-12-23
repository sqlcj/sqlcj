package com.example;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** A PostgreSQL with the project's migration, for one test class. */
public final class TestDatabase implements AutoCloseable {

    private final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
        .withCopyFileToContainer(
            MountableFile.forHostPath("sql/migrations/V1__create_users_and_orders.sql"),
            "/docker-entrypoint-initdb.d/V1__create_users_and_orders.sql"
        );

    public TestDatabase() {
        postgres.start();
    }

    /** The arguments that replace the values of {@code application.properties}. */
    public String[] arguments() {
        return new String[] {
            "--spring.datasource.url=" + postgres.getJdbcUrl(),
            "--spring.datasource.username=" + postgres.getUsername(),
            "--spring.datasource.password=" + postgres.getPassword()
        };
    }

    @Override
    public void close() {
        postgres.stop();
    }
}
