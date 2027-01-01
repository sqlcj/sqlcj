package org.sqlcj.verify;

import org.sqlcj.analysis.QueryColumn;
import org.sqlcj.analysis.QueryModel;
import org.sqlcj.analysis.QueryParameter;
import org.sqlcj.compiler.AnalyzedSource;
import org.sqlcj.compiler.CompilationException;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.EnumType;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Compares each analyzed query with PostgreSQL's own description of it, on a
 * database the user has already migrated. No query is executed, and nothing in
 * the database changes.
 */
public final class QueryVerifier {

    private static final PostgresType INTEGER = new PostgresType("int4", false, false);

    private static final PostgresType BIGINT = new PostgresType("int8", false, false);

    /**
     * Verifies every query of every entry.
     *
     * @throws CompilationException with every finding, in the order of the
     *     entries and of their queries, or with the failure of the connection
     */
    public void verify(List<AnalyzedSource> sources, ConnectionSettings settings) {
        List<String> findings = new ArrayList<>();

        try (DatabaseConnection database = DatabaseConnection.open(settings)) {
            for (AnalyzedSource source : sources) {
                for (QueryModel query : source.group().queries()) {
                    StatementDescription description = database.describe(query.executableSql(), source.namespace());

                    for (String finding : findings(query, source.group().enums(), description)) {
                        findings.add(
                            "%s:%d: Invalid query '%s': %s"
                                .formatted(source.queriesPath(), query.line(), query.name(), finding)
                        );
                    }
                }
            }
        } catch (SQLException e) {
            findings.add("The database connection failed: " + DatabaseConnection.reason(e));
        }

        if (!findings.isEmpty()) {
            throw new CompilationException(findings);
        }
    }

    /**
     * What PostgreSQL's description of one query says differently from the
     * analyzed query. A parameter that disagrees in the same way at several
     * positions is one finding.
     */
    static Set<String> findings(QueryModel query, List<EnumType> enums, StatementDescription description) {
        if (description.rejection() != null) {
            return Set.of("PostgreSQL rejects it: " + description.rejection());
        }

        Set<String> findings = new LinkedHashSet<>();

        compareColumns(query, enums, description.columns(), findings);
        compareParameters(query, enums, description.parameters(), findings);

        return findings;
    }

    private static void compareColumns(
        QueryModel query,
        List<EnumType> enums,
        List<PostgresType> described,
        Set<String> findings
    ) {
        List<ResultColumn> columns = resultColumns(query, enums);

        if (columns.size() != described.size()) {
            findings.add(
                "sqlcj reads %d result columns, but PostgreSQL returns %d"
                    .formatted(columns.size(), described.size())
            );

            return;
        }

        for (int index = 0; index < columns.size(); index++) {
            ResultColumn column = columns.get(index);

            if (!column.type().agreesWith(described.get(index))) {
                findings.add(
                    "result column '%s' is %s in sqlcj, but %s in PostgreSQL"
                        .formatted(column.name(), column.type(), described.get(index))
                );
            }
        }
    }

    /** The columns a query's result holds, each embedded row as its own columns. */
    private static List<ResultColumn> resultColumns(QueryModel query, List<EnumType> enums) {
        List<ResultColumn> columns = new ArrayList<>();

        for (QueryColumn column : query.columns()) {
            if (!column.row()) {
                columns.add(new ResultColumn(column.name(), type(column, enums)));

                continue;
            }

            for (QueryColumn rowColumn : column.rowColumns()) {
                columns.add(new ResultColumn(column.name() + "." + rowColumn.name(), type(rowColumn, enums)));
            }
        }

        return columns;
    }

    private static void compareParameters(
        QueryModel query,
        List<EnumType> enums,
        List<PostgresType> described,
        Set<String> findings
    ) {
        List<Integer> positions = query.bindingParameterIndexes();

        if (positions.size() != described.size()) {
            findings.add(
                "sqlcj binds %d parameters, but PostgreSQL expects %d"
                    .formatted(positions.size(), described.size())
            );

            return;
        }

        for (int position = 0; position < positions.size(); position++) {
            int index = positions.get(position) - 1;
            QueryParameter parameter = query.positionParameters().get(position);
            PostgresType type = type(
                parameter.scalarTypeName(),
                parameter.array(),
                parameter.type(),
                enums
            );
            PostgresType expected = described.get(position);

            // PostgreSQL counts the rows of a LIMIT and an OFFSET as a bigint,
            // which every Integer of the generated method fits.
            boolean counted = query.parameters().get(index).rowCount()
                && type.equals(INTEGER)
                && expected.equals(BIGINT);

            // PostgreSQL has no operators of its own for cidr, so it compares such
            // a column as an inet, which every value of the parameter is.
            boolean network = type.name().equals("cidr")
                && expected.name().equals("inet")
                && type.array() == expected.array();

            if (!counted && !network && !type.agreesWith(expected)) {
                findings.add(
                    "parameter %s is %s in sqlcj, but %s in PostgreSQL"
                        .formatted(query.placeholders().get(index), type, expected)
                );
            }
        }
    }

    private static PostgresType type(QueryColumn column, List<EnumType> enums) {
        return type(column.scalarTypeName(), column.array(), column.type(), enums);
    }

    /** One analyzed type, where an enum goes by the name PostgreSQL stores. */
    private static PostgresType type(
        String name,
        boolean array,
        ColumnType type,
        List<EnumType> enums
    ) {
        if (type != ColumnType.ENUM) {
            return new PostgresType(name, array, false);
        }

        String storedName = enums.stream()
            .filter(enumType -> enumType.name().equalsIgnoreCase(name))
            .map(EnumType::sqlName)
            .findFirst()
            .orElse(name);

        return new PostgresType(storedName, array, true);
    }

    private record ResultColumn(String name, PostgresType type) {
    }
}
