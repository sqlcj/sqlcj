package org.sqlcj.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.sqlcj.TestPostgres;
import org.sqlcj.schema.ColumnType;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves that {@link Arithmetic} states for every operator and every pair of
 * the types it reads exactly what PostgreSQL does, a missing operator included.
 */
@EnabledIf("dockerAvailable")
class ArithmeticIntegrationTest {

    private static final Map<ColumnType, String> TYPES = types();

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean("sqlcj.test.requireDocker")) {
            throw new IllegalStateException("Docker is unavailable, but these tests are required to run.");
        }

        return available;
    }

    @Test
    void shouldStateTheTypePostgresReturnsForEveryPair() throws Exception {
        Map<String, String> expected = new LinkedHashMap<>();
        Map<String, String> actual = new LinkedHashMap<>();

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
                for (String operator : List.of("+", "-", "*", "/", "%")) {
                    for (Map.Entry<ColumnType, String> left : TYPES.entrySet()) {
                        for (Map.Entry<ColumnType, String> right : TYPES.entrySet()) {
                            String operation = "NULL::%s %s NULL::%s"
                                .formatted(left.getValue(), operator, right.getValue());
                            ColumnType type = Arithmetic.result(operator, left.getKey(), right.getKey());

                            expected.put(operation, postgresType(statement, operation));
                            actual.put(operation, type == null ? "none" : TYPES.get(type));
                        }
                    }
                }
            }
        }

        assertEquals(expected, actual);
    }

    private static String postgresType(Statement statement, String operation) throws SQLException {
        try (ResultSet result = statement.executeQuery("SELECT pg_typeof(" + operation + ")::text")) {
            result.next();

            return result.getString(1);
        } catch (SQLException e) {
            assertTrue(Set.of("42883", "42725").contains(e.getSQLState()), operation + ": " + e.getMessage());

            return "none";
        }
    }

    private static Map<ColumnType, String> types() {
        Map<ColumnType, String> types = new LinkedHashMap<>();

        types.put(ColumnType.SMALLINT, "smallint");
        types.put(ColumnType.INTEGER, "integer");
        types.put(ColumnType.BIGINT, "bigint");
        types.put(ColumnType.DECIMAL, "numeric");
        types.put(ColumnType.REAL, "real");
        types.put(ColumnType.DOUBLE_PRECISION, "double precision");
        types.put(ColumnType.DATE, "date");
        types.put(ColumnType.TIME, "time without time zone");
        types.put(ColumnType.TIMESTAMP, "timestamp without time zone");
        types.put(ColumnType.TIMESTAMP_WITH_TIME_ZONE, "timestamp with time zone");
        types.put(ColumnType.INTERVAL, "interval");
        types.put(ColumnType.TEXT, "text");
        types.put(ColumnType.BOOLEAN, "boolean");

        return types;
    }
}
