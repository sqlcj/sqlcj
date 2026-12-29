package org.sqlcj.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.sqlcj.TestPostgres;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.DdlSchemaParser;
import org.sqlcj.sql.SqlParser;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves that sqlcj states for each aggregate and each call over an expression
 * the type and the name PostgreSQL does, and calls none of them non-null that
 * PostgreSQL returns {@code NULL} for.
 */
@EnabledIf("dockerAvailable")
class InferredTypesIntegrationTest {

    private static final String SCHEMA = """
        CREATE EXTENSION citext;

        CREATE TABLE facts (
            id BIGINT PRIMARY KEY,
            small SMALLINT NOT NULL,
            small_null SMALLINT,
            whole INTEGER NOT NULL,
            whole_null INTEGER,
            big BIGINT NOT NULL,
            amount NUMERIC(10, 2) NOT NULL,
            amount_null NUMERIC(10, 2),
            single REAL NOT NULL,
            twice DOUBLE PRECISION NOT NULL,
            label TEXT NOT NULL,
            note TEXT,
            name VARCHAR(20) NOT NULL,
            code CHAR(4) NOT NULL,
            day DATE NOT NULL,
            clock TIME NOT NULL,
            local_at TIMESTAMP NOT NULL,
            at TIMESTAMPTZ NOT NULL,
            at_null TIMESTAMPTZ,
            pause INTERVAL NOT NULL,
            active BOOLEAN NOT NULL,
            days DATERANGE NOT NULL,
            days_null DATERANGE,
            wholes INT4RANGE NOT NULL,
            bigs INT8RANGE NOT NULL,
            amounts NUMRANGE NOT NULL,
            locals TSRANGE NOT NULL,
            zoned TSTZRANGE NOT NULL,
            many_days DATEMULTIRANGE NOT NULL,
            handle CITEXT NOT NULL
        );
        """;

    private static final String ROWS = """
        INSERT INTO facts VALUES
            (1, 1, 1, 2, 2, 3, 4.5, 4.5, 1.5, 2.5, 'a', 'n', 'b', 'c', '2026-01-02', '10:00',
             '2026-01-02 10:00', '2026-01-02 10:00Z', '2026-01-02 10:00Z', '1 day', true,
             '[2026-01-01,2026-02-01)', '[2026-01-01,2026-02-01)', '[1,5)', '[1,5)', '[1.5,2.5)',
             '[2026-01-01,2026-02-01)', '[2026-01-01,2026-02-01)', '{[2026-01-01,2026-02-01)}', 'h'),
            (2, 1, NULL, 2, NULL, 3, 4.5, NULL, 1.5, 2.5, 'a', NULL, 'b', 'c', '2026-01-02', '10:00',
             '2026-01-02 10:00', '2026-01-02 10:00Z', NULL, '1 day', false,
             'empty', NULL, '(,)', '(,)', '(,)', '(,)', '(,)', '{}', 'h')
        """;

    /** The numbers, each of which is multiplied with each other one. */
    private static final List<String> NUMBERS = List.of(
        "small",
        "small_null",
        "whole",
        "whole_null",
        "big",
        "amount",
        "amount_null",
        "single",
        "twice"
    );

    private static final List<String> RANGES = List.of(
        "days",
        "days_null",
        "wholes",
        "bigs",
        "amounts",
        "locals",
        "zoned",
        "many_days"
    );

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean("sqlcj.test.requireDocker")) {
            throw new IllegalStateException("Docker is unavailable, but these tests are required to run.");
        }

        return available;
    }

    @Test
    void shouldStateWhatPostgresReturns() throws Exception {
        SqlParser parser = new SqlParser();
        QueryAnalyzer analyzer = new QueryAnalyzer(parser);
        Schema schema = new DdlSchemaParser().parse(new Schema("public"), SCHEMA);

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
                statement.execute(SCHEMA);
                statement.execute(ROWS);

                for (String item : items()) {
                    for (String where : List.of("", " WHERE id = 2", " WHERE false")) {
                        String sql = "SELECT " + item + " FROM facts" + where;

                        QueryColumn column = analyzer.analyze(
                            new Query("ReadFacts", QueryType.MANY, sql),
                            parser.parse(sql),
                            schema
                        )
                            .columns()
                            .get(0);

                        assertPostgresAgrees(statement, sql, column);
                    }
                }
            }
        }
    }

    private static void assertPostgresAgrees(Statement statement, String sql, QueryColumn column)
        throws SQLException {
        try (ResultSet result = statement.executeQuery(sql)) {
            assertEquals(
                result.getMetaData().getColumnTypeName(1),
                QueryParameter.scalarTypeName(column.type(), column.enumType()),
                sql
            );
            assertEquals(result.getMetaData().getColumnLabel(1), column.name(), sql);

            while (result.next()) {
                assertTrue(result.getObject(1) != null || column.nullable(), sql + " reads NULL");
            }
        }
    }

    private static List<String> items() {
        List<String> items = new ArrayList<>();

        for (String left : NUMBERS) {
            for (String right : NUMBERS) {
                String product = left + " * " + right;

                items.add("sum(" + product + ")");
                items.add("avg(" + product + ")");
                items.add("max(" + product + ") OVER ()");
                items.add("coalesce(sum(" + product + "), 0)");
                items.add("coalesce(" + product + ", 0)");
                items.add("abs(" + product + ")");
                items.add("round(" + product + ")");
            }
        }

        for (String range : RANGES) {
            items.add("lower(" + range + ")");
            items.add("upper(" + range + ")");
            items.add("max(lower(" + range + "))");
        }

        items.addAll(
            List.of(
                "sum(CASE WHEN active THEN amount ELSE 0 END)",
                "sum(CASE WHEN active THEN whole END)",
                "coalesce(sum(CASE WHEN active THEN 1 ELSE 0 END), 0)",
                "round(amount * 1.19, 2)",
                "round(avg(whole * 1.5), 1)",
                "round(sum(amount * whole) / count(*), 2)",
                "min(day - 1)",
                "max(at - at_null)",
                "avg(at - at_null)",
                "sum(pause * 2)",
                "min(at + pause)",
                "max(label || note)",
                "min(lower(name))",
                "string_agg(label, ', ')",
                "string_agg(name, ', ')",
                "string_agg(code, ', ')",
                "string_agg(note, ', ')",
                "string_agg(handle, ', ')",
                "string_agg(label, handle)",
                "max(lower(handle))",
                "string_agg(DISTINCT label, ', ' ORDER BY label)",
                "string_agg(label || name, label)",
                "string_agg(whole::text, ', ') OVER ()",
                "coalesce(string_agg(note, ', '), '')",
                "coalesce(whole_null + 1, whole)",
                "coalesce(whole > whole_null, false)",
                "greatest(whole + 1, small)",
                "coalesce(at_null, current_timestamp)",
                "current_timestamp",
                "current_timestamp(3)",
                "localtimestamp",
                "localtimestamp(0)",
                "localtime",
                "localtime(0)",
                "date_trunc('day', current_timestamp)",
                "extract(epoch FROM current_timestamp - at)",
                "to_char(amount * 2, '999.99')",
                "lower(daterange('2026-01-01', '2026-02-01'))",
                "upper('[1,3)'::int8range)",
                "coalesce(upper(days), current_date)",
                "sum(CASE WHEN active THEN amount ELSE 0 - amount END)"
            )
        );

        return items;
    }
}
