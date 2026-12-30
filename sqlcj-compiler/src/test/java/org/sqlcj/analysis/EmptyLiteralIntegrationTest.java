package org.sqlcj.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.sqlcj.TestPostgres;
import org.sqlcj.schema.ColumnType;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Proves that the types {@link PlaceholderResolver} accepts an empty literal for
 * are exactly those PostgreSQL reads one as a value of.
 */
@EnabledIf("dockerAvailable")
class EmptyLiteralIntegrationTest {

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean("sqlcj.test.requireDocker")) {
            throw new IllegalStateException("Docker is unavailable, but these tests are required to run.");
        }

        return available;
    }

    @Test
    void shouldAcceptAnEmptyLiteralForTheTypesPostgresDoes() throws Exception {
        Set<ColumnType> accepted = EnumSet.noneOf(ColumnType.class);

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE)) {
            postgres.start();

            try (
                Connection connection = DriverManager.getConnection(
                    postgres.getJdbcUrl(),
                    postgres.getUsername(),
                    postgres.getPassword()
                );
                Statement statement = connection.createStatement()
            ) {
                statement.execute("CREATE EXTENSION citext");

                for (ColumnType type : EnumSet.complementOf(EnumSet.of(ColumnType.ENUM))) {
                    if (readsEmpty(statement, QueryParameter.scalarTypeName(type, null))) {
                        accepted.add(type);
                    }
                }
            }
        }

        assertEquals(PlaceholderResolver.TYPES_WITH_EMPTY_VALUE, accepted);
    }

    private static boolean readsEmpty(Statement statement, String type) throws SQLException {
        try {
            return statement.execute("SELECT ''::" + type);
        } catch (SQLException e) {
            assertEquals("22", e.getSQLState().substring(0, 2), type + ": " + e.getMessage());

            return false;
        }
    }
}
