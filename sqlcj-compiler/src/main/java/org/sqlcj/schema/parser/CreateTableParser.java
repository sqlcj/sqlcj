package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.ColumnDef;
import org.sqlcj.pgparser.nodes.ConstrType;
import org.sqlcj.pgparser.nodes.Constraint;
import org.sqlcj.pgparser.nodes.CreateStmt;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TableLikeClause;
import org.sqlcj.pgparser.nodes.TypeName;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.ConstraintType;
import org.sqlcj.schema.DomainType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Table;

import java.util.ArrayList;
import java.util.List;

/**
 * Applies one {@code CREATE TABLE} and parses the table it states: its
 * columns, in written order, those a {@code LIKE} or {@code PARTITION OF}
 * copies, the nullability each declaration leaves, and the column and table
 * constraints sqlcj models. It reads the parser it belongs to for the lookups,
 * the diagnostics, and the column type mapping.
 */
final class CreateTableParser {

    /** The parser these tables are created for. */
    private final DdlSchemaParser parser;

    CreateTableParser(DdlSchemaParser parser) {
        this.parser = parser;
    }

    /**
     * Appends one table. A repeated table name fails, as PostgreSQL rejects it,
     * unless the statement declares {@code IF NOT EXISTS}. A clause that states
     * columns sqlcj cannot determine is rejected naming the clause. A table of
     * a schema sqlcj does not model is ignored.
     */
    void applyCreateTable(
        CreateStmt createTable,
        SourceStatement statement,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        SchemaNamespace namespace
    ) {
        RangeVar relation = createTable.relation();

        if (relation == null || !parser.support.isModeled(relation, namespace)) {
            return;
        }

        String tableName = parser.support.writtenName(written, relation, namespace);

        if (parser.support.indexOfTable(tables, tableName) >= 0) {
            if (createTable.ifNotExists()) {
                return;
            }

            throw parser.support.tableAlreadyExists(tableName);
        }

        rejectUnsupportedCreateTableClause(createTable, written, statement);

        tables.add(parseTable(createTable, written, tableName, enums, domains, tables, namespace));
    }

    /**
     * Rejects the {@code CREATE TABLE} clauses whose columns stand nowhere in
     * the schema source: a composite type, and an inherited table, whose
     * parent's columns PostgreSQL copies and keeps following. A query is
     * rejected where the statement itself is read; see
     * {@code CREATE TABLE ... AS SELECT}.
     */
    private void rejectUnsupportedCreateTableClause(
        CreateStmt createTable,
        WrittenText written,
        SourceStatement statement
    ) {
        TypeName ofType = createTable.ofTypename();

        if (ofType != null) {
            throw parser.support.unsupportedCreateTableClause(
                "OF " + written.typeSpelling(ofType),
                statement.line()
            );
        }

        if (createTable.partbound() == null && !createTable.inhRelations().isEmpty()) {
            throw parser.support.unsupportedCreateTableClause("INHERITS", statement.line());
        }
    }

    /**
     * Parses one table, whose columns come from its own column definitions, in
     * written order, from the modeled source of each {@code LIKE} at its
     * position in the element list, and, for a partition, from its parent
     * before all of them, as PostgreSQL creates them. A repeated column name
     * fails, as PostgreSQL rejects it.
     *
     * <p>A {@code LIKE}'s {@code INCLUDING} and {@code EXCLUDING} options
     * cannot change a copied column's type or nullability and are ignored, and
     * neither {@code LIKE} nor {@code PARTITION OF} copies its source's
     * recorded constraints. Only the table's own table constraints are
     * recorded, in a partition as in any other table.
     *
     * <p>A table-level {@code PRIMARY KEY} is read once every element has been,
     * so it marks the columns it lists non-null wherever they come from, the
     * element list, a {@code LIKE}, or a partition's parent.
     */
    private Table parseTable(
        CreateStmt createTable,
        WrittenText written,
        String tableName,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        SchemaNamespace namespace
    ) {
        List<Column> columns = new ArrayList<>();
        List<org.sqlcj.schema.Constraint> constraints = new ArrayList<>();
        String partitionOf = null;

        if (createTable.partbound() != null && !createTable.inhRelations().isEmpty()) {
            Table parent = referencedTable(tables, createTable.inhRelations().get(0), written, namespace);

            partitionOf = parent.name();
            columns.addAll(parent.columns());
        }

        for (Node element : createTable.tableElts()) {
            if (element instanceof ColumnDef definition) {
                addColumn(
                    columns,
                    tableName,
                    parseColumn(definition, written, enums, domains, namespace)
                );
                constraints.addAll(parseColumnConstraints(definition, written));
            } else if (element instanceof TableLikeClause like) {
                Table source = referencedTable(tables, like.relation(), written, namespace);

                for (Column column : source.columns()) {
                    addColumn(columns, tableName, column);
                }
            }
        }

        List<org.sqlcj.schema.Constraint> tableConstraints = parseTableConstraints(createTable);

        markPrimaryKeyColumnsNonNull(columns, tableConstraints);
        constraints.addAll(tableConstraints);

        return new Table(tableName, columns, constraints, partitionOf);
    }

    /**
     * The modeled table a {@code LIKE} or {@code PARTITION OF} names as the
     * source of its columns. A source sqlcj does not model fails as a missing
     * table, because the created table's columns would otherwise be unknown.
     *
     * <p>A source qualified with a schema sqlcj does not model is compared with
     * no candidate, because what fails is its schema and not its spelling.
     */
    private Table referencedTable(
        List<Table> tables,
        Node referenced,
        WrittenText written,
        SchemaNamespace namespace
    ) {
        if (!(referenced instanceof RangeVar relation)) {
            throw parser.support.tableNotFound("", tables);
        }

        int index = parser.support.indexOfReferencedTable(tables, relation, namespace);

        if (index < 0) {
            throw parser.support.tableNotFound(
                parser.support.declaredName(written, relation, namespace),
                parser.support.isModeled(relation, namespace)
                    ? tables
                    : List.of()
            );
        }

        return tables.get(index);
    }

    /**
     * Marks every column a {@code PRIMARY KEY} constraint lists non-null, in
     * its position, because PostgreSQL sets {@code NOT NULL} on a key column.
     * A listed column the table does not have is left alone, as the constraint
     * itself is recorded as written.
     */
    private void markPrimaryKeyColumnsNonNull(
        List<Column> columns,
        List<org.sqlcj.schema.Constraint> constraints
    ) {
        for (org.sqlcj.schema.Constraint constraint : constraints) {
            if (constraint.type() != ConstraintType.PRIMARY_KEY) {
                continue;
            }

            for (String columnName : constraint.columns()) {
                int index = parser.support.indexOfColumn(columns, columnName);

                if (index >= 0) {
                    columns.set(index, parser.support.withNullability(columns.get(index), false));
                }
            }
        }
    }

    private void addColumn(List<Column> columns, String tableName, Column column) {
        if (parser.support.indexOfColumn(columns, column.name()) >= 0) {
            throw parser.support.columnAlreadyExists(tableName, column.name());
        }

        columns.add(column);
    }

    /**
     * Parses one column, whose declared type the shared column type mapping
     * resolves or records with its declared type text instead of failing the
     * schema. The column's own name is read from its token, because the tree
     * reports only the name PostgreSQL stores, which the column carries beside
     * it.
     */
    Column parseColumn(
        ColumnDef definition,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        SchemaNamespace namespace
    ) {
        ColumnTypeMapping.MappedType mappedType = mappedType(
            definition,
            written,
            enums,
            domains,
            namespace
        );

        return new Column(
            columnName(definition, written),
            mappedType.type(),
            isNullableColumn(definition, mappedType.typeName()),
            mappedType.unsupportedType(),
            mappedType.enumType(),
            mappedType.array(),
            mappedType.blankPadded(),
            definition.colname()
        );
    }

    /**
     * The type one column declaration states, read from the spelling the
     * statement writes for it and the array dimensions the tree reports, and
     * mapped or recorded by the shared column type mapping. A declaration that
     * states no type at all, as a {@code WITH OPTIONS} column of a typed table
     * does, maps as the empty spelling.
     */
    private ColumnTypeMapping.MappedType mappedType(
        ColumnDef definition,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        SchemaNamespace namespace
    ) {
        TypeName type = definition.typeName();

        if (type == null) {
            return parser.columnTypeMapping.map("", 0, enums, domains, namespace);
        }

        return parser.columnTypeMapping.map(
            written.typeSpelling(type),
            type.arrayBounds().size(),
            enums,
            domains,
            namespace
        );
    }

    /** The written name of one column, without its SQL identifier delimiters. */
    private String columnName(ColumnDef definition, WrittenText written) {
        String name = written.name(written.tokenAt(definition.location()));

        return name == null
            ? definition.colname()
            : parser.support.unquote(name);
    }

    /**
     * PostgreSQL defines the serial spellings as an integer type with a
     * sequence default and {@code NOT NULL}, so such a column is never
     * nullable.
     */
    private boolean isSerial(String typeName) {
        return switch (typeName) {
            case "SERIAL", "BIGSERIAL", "SMALLSERIAL", "SERIAL2", "SERIAL4", "SERIAL8" -> true;
            default -> false;
        };
    }

    /**
     * Reports whether one column declaration leaves the column nullable.
     * PostgreSQL sets {@code NOT NULL} on a serial column, on a column
     * declared {@code PRIMARY KEY}, and on an identity column, so a column
     * that states any of them is non-null however it is written. A generated
     * column states an expression rather than an identity and stays nullable,
     * as PostgreSQL leaves it.
     */
    private boolean isNullableColumn(ColumnDef definition, String typeName) {
        return !isSerial(typeName)
            && !states(definition, ConstrType.CONSTR_NOTNULL)
            && !states(definition, ConstrType.CONSTR_PRIMARY)
            && !states(definition, ConstrType.CONSTR_IDENTITY);
    }

    private boolean states(ColumnDef definition, ConstrType type) {
        return definition.constraints().stream()
            .anyMatch(constraint -> constraint instanceof Constraint declared && declared.contype() == type);
    }

    /**
     * The constraints one column declaration records: a column-level
     * {@code PRIMARY KEY} and a column-level {@code UNIQUE}, each listing the
     * column alone. Every other column constraint is accepted without being
     * modeled, because it cannot affect the generated Java types.
     */
    List<org.sqlcj.schema.Constraint> parseColumnConstraints(
        ColumnDef definition,
        WrittenText written
    ) {
        List<org.sqlcj.schema.Constraint> constraints = new ArrayList<>();

        for (Node node : definition.constraints()) {
            if (!(node instanceof Constraint declared)) {
                continue;
            }

            ConstraintType type = modeledConstraintType(declared.contype());

            if (type != null) {
                constraints.add(
                    new org.sqlcj.schema.Constraint(type, List.of(columnName(definition, written)))
                );
            }
        }

        return constraints;
    }

    /**
     * The table constraints one {@code CREATE TABLE} records. A foreign key, a
     * check, and an exclusion constraint are accepted but not modeled, because
     * they do not affect the generated Java types.
     */
    private List<org.sqlcj.schema.Constraint> parseTableConstraints(CreateStmt createTable) {
        List<org.sqlcj.schema.Constraint> constraints = new ArrayList<>();

        for (Node element : createTable.tableElts()) {
            if (!(element instanceof Constraint declared)) {
                continue;
            }

            ConstraintType type = modeledConstraintType(declared.contype());

            if (type != null) {
                constraints.add(new org.sqlcj.schema.Constraint(type, keyColumns(declared)));
            }
        }

        return constraints;
    }

    /**
     * The modeled kind of one declared constraint, or {@code null} for a kind
     * sqlcj accepts without modeling it.
     */
    ConstraintType modeledConstraintType(ConstrType type) {
        return switch (type) {
            case CONSTR_PRIMARY -> ConstraintType.PRIMARY_KEY;
            case CONSTR_UNIQUE -> ConstraintType.UNIQUE;
            default -> null;
        };
    }

    /** The columns one key or unique constraint lists, in written order. */
    List<String> keyColumns(Constraint constraint) {
        List<String> columns = new ArrayList<>();

        for (Node key : constraint.keys()) {
            if (key instanceof StringValue name) {
                columns.add(name.sval());
            }
        }

        return List.copyOf(columns);
    }
}
