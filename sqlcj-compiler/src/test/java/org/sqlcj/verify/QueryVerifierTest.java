package org.sqlcj.verify;

import org.junit.jupiter.api.Test;
import org.sqlcj.analysis.QueryColumn;
import org.sqlcj.analysis.QueryModel;
import org.sqlcj.analysis.QueryParameter;
import org.sqlcj.parser.QueryType;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.EnumType;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The comparison alone; {@link QueryVerifierIntegrationTest} asks PostgreSQL. */
class QueryVerifierTest {

    private static final PostgresType TEXT = new PostgresType("text", false, false);

    private static final PostgresType INT8 = new PostgresType("int8", false, false);

    @Test
    void shouldReportADifferentNumberOfColumnsAndParameters() {
        QueryModel query = query(
            List.of(new QueryColumn("name", ColumnType.TEXT, false)),
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT))
        );

        assertEquals(
            Set.of(
                "sqlcj reads 1 result columns, but PostgreSQL returns 2",
                "sqlcj binds 1 parameters, but PostgreSQL expects 0"
            ),
            QueryVerifier.findings(
                query,
                List.of(),
                new StatementDescription(List.of(TEXT, INT8), List.of(), null)
            )
        );
    }

    /** Only the flag of the analysis excuses a type, never a parameter's name. */
    @Test
    void shouldReportAnIntegerNamedLimitThatCountsNoRows() {
        QueryModel query = query(
            List.of(),
            List.of(new QueryParameter(1, "limit", ColumnType.INTEGER))
        );

        assertEquals(
            Set.of("parameter $1 is int4 in sqlcj, but int8 in PostgreSQL"),
            QueryVerifier.findings(
                query,
                List.of(),
                new StatementDescription(List.of(), List.of(INT8), null)
            )
        );
    }

    @Test
    void shouldCompareAnEnumByItsStoredName() {
        QueryModel query = query(
            List.of(new QueryColumn("mood", ColumnType.ENUM, false, "Mood")),
            List.of()
        );
        List<EnumType> enums = List.of(new EnumType("Mood", List.of("ok"), "mood"));

        assertEquals(Set.of(), QueryVerifier.findings(query, enums, returning(new PostgresType("mood", false, true))));

        assertEquals(
            Set.of("result column 'mood' is mood in sqlcj, but Mood in PostgreSQL"),
            QueryVerifier.findings(query, enums, returning(new PostgresType("Mood", false, true)))
        );
    }

    private static StatementDescription returning(PostgresType type) {
        return new StatementDescription(List.of(type), List.of(), null);
    }

    private static QueryModel query(List<QueryColumn> columns, List<QueryParameter> parameters) {
        return new QueryModel(
            "GetUser",
            QueryType.MANY,
            "users",
            "SELECT name FROM users WHERE id = ?",
            parameters.stream().map(QueryParameter::index).toList(),
            columns,
            parameters,
            null
        );
    }
}
