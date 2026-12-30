package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.AlterObjectSchemaStmt;
import org.sqlcj.pgparser.nodes.AlterTableCmd;
import org.sqlcj.pgparser.nodes.AlterTableStmt;
import org.sqlcj.pgparser.nodes.AlterTableType;
import org.sqlcj.pgparser.nodes.ColumnDef;
import org.sqlcj.pgparser.nodes.ConstrType;
import org.sqlcj.pgparser.nodes.Constraint;
import org.sqlcj.pgparser.nodes.DropStmt;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ObjectType;
import org.sqlcj.pgparser.nodes.PartitionCmd;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.RenameStmt;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.DomainType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Applies the {@code ALTER TABLE} and {@code DROP TABLE} statements of a
 * schema source: the added, dropped, renamed, retyped, and renullified
 * columns of one table and of every partition that follows it, the actions
 * that leave a modeled column alone, the partition links, and the tables one
 * statement drops. It reads the parser it belongs to for the lookups, the
 * diagnostics, the column parsing of a created table, and the view updates a
 * dropped {@code NOT NULL} makes.
 */
final class AlterTableParser {

    /** The parser these tables are altered for. */
    private final DdlSchemaParser parser;

    AlterTableParser(DdlSchemaParser parser) {
        this.parser = parser;
    }

    /**
     * Removes every named table, and every partition of one, keeping the order
     * of the remaining ones. A name a preceding name of the same statement
     * already removed as a partition of it is left alone, because it is dropped
     * either way.
     */
    void applyDropTable(
        DropStmt drop,
        WrittenText written,
        List<Table> tables,
        TemporaryTables temporary,
        SchemaNamespace namespace
    ) {
        for (String tableName : droppedTableNames(drop, written, tables, temporary, namespace)) {
            int index = parser.support.indexOfTable(tables, tableName);

            if (index >= 0) {
                dropTable(tables, index);
            }
        }
    }

    /**
     * The modeled names of one {@code DROP TABLE}, all resolved against the
     * tables as they stand before it drops anything, as PostgreSQL resolves
     * every name of one statement before deleting any of them. A name that is
     * not modeled fails, unless the statement declares {@code IF EXISTS}.
     *
     * <p>A name qualified with a schema sqlcj does not model names a table it
     * leaves unmodeled and is skipped without failing, because the statement
     * may name a modeled table beside it. A name of a temporary table is skipped
     * as well, also where a modeled table has the same one.
     *
     * <p>Each name is quoted as the statement writes it, read from the tokens
     * the statement writes it in: the names stand after the opening words and
     * the optional {@code IF EXISTS}, one per comma-separated group, in the
     * order the tree reports them.
     */
    private List<String> droppedTableNames(
        DropStmt drop,
        WrittenText written,
        List<Table> tables,
        TemporaryTables temporary,
        SchemaNamespace namespace
    ) {
        List<String> names = new ArrayList<>();
        List<int[]> groups = written.actions(firstDroppedNameToken(drop, written));
        int group = 0;

        for (Node dropped : drop.objects()) {
            String tableName = parser.support.modeledName(dropped, namespace);
            int[] droppedName = group < groups.size()
                ? groups.get(group)
                : new int[] { -1, -1 };

            boolean dropsTemporary = drop.removeType() == ObjectType.OBJECT_TABLE
                && temporary.drop(parser.support.nameParts(dropped));

            group++;

            if (tableName == null || dropsTemporary) {
                continue;
            }

            String declaredName = written.writtenNameOf(
                droppedName[0],
                droppedName[1],
                tableName
            );

            if (declaredName != null) {
                tableName = declaredName;
            }

            if (parser.support.indexOfTable(tables, tableName) < 0) {
                if (drop.missingOk()) {
                    continue;
                }

                throw parser.support.tableNotFound(tableName, tables);
            }

            names.add(tableName);
        }

        return names;
    }

    /**
     * The token one {@code DROP TABLE} writes its first name at, which stands
     * after {@code DROP [FOREIGN] TABLE} and the optional {@code IF EXISTS},
     * where the grammar writes it.
     */
    private int firstDroppedNameToken(DropStmt drop, WrittenText written) {
        List<String> words = written.words(0, written.lastToken());

        int index = drop.removeType() == ObjectType.OBJECT_FOREIGN_TABLE
            ? 3
            : 2;

        return parser.support.statesWords(words, index, "IF", "EXISTS")
            ? index + 2
            : index;
    }

    /**
     * Removes one table and, recursively, every partition of it, as PostgreSQL
     * drops the partitions of a partitioned table along with it.
     */
    private void dropTable(List<Table> tables, int index) {
        String tableName = tables.get(index).name();

        tables.remove(index);

        int partition = indexOfPartition(tables, tableName);

        while (partition >= 0) {
            dropTable(tables, partition);

            partition = indexOfPartition(tables, tableName);
        }
    }

    /** The first partition of {@code parentName}, or {@code -1}. */
    private int indexOfPartition(List<Table> tables, String parentName) {
        for (int i = 0; i < tables.size(); i++) {
            String parent = tables.get(i).partitionOf();

            if (parent != null && parent.equalsIgnoreCase(parentName)) {
                return i;
            }
        }

        return -1;
    }

    /**
     * Applies the actions of one {@code ALTER TABLE} in order, in the position
     * of the altered table. {@code ALTER TABLE IF EXISTS} covers only the table,
     * so a missing column of an existing table still fails.
     *
     * <p>PostgreSQL accepts {@code ALTER TABLE} for a view, a materialized view,
     * and a sequence as well, and {@code pg_dump} writes their owners so up to
     * version 15. A statement whose relation is no modeled table but one the
     * schema source is known to create is ignored, because it cannot change a
     * column sqlcj models. Any other missing table fails.
     *
     * <p>A statement that drops a {@code NOT NULL} marks every view recorded
     * before it, once its actions are applied; see
     * {@link ViewParser#markViewColumnsNullable(List)}.
     */
    void applyAlterTable(
        AlterTableStmt alter,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        List<View> views,
        UnmodeledNames unmodeled,
        SchemaNamespace namespace
    ) {
        RangeVar relation = alter.relation();
        String tableName = parser.support.writtenName(written, relation, namespace);

        int index = parser.support.indexOfTable(tables, tableName);

        if (index < 0) {
            if (alter.missingOk() || unmodeled.isKnown(relation.relname(), views)) {
                return;
            }

            throw parser.support.tableNotFound(tableName, tables);
        }

        List<int[]> actions = written.actions(written.afterName(written.tokenAt(relation.location())));
        List<Node> commands = alter.cmds();

        for (int i = 0; i < commands.size(); i++) {
            if (!(commands.get(i) instanceof AlterTableCmd command)) {
                continue;
            }

            applyToTableAndPartitions(
                command,
                action(actions, i),
                written,
                enums,
                domains,
                tables,
                index,
                namespace
            );
        }

        if (commands.stream().anyMatch(this::dropsNotNull)) {
            parser.viewParser.markViewColumnsNullable(views);
        }
    }

    /**
     * The tokens of the action the command at {@code index} was written as,
     * which is the action group at the same position, because PostgreSQL reports
     * one command per written action in written order.
     */
    private int[] action(List<int[]> actions, int index) {
        return index < actions.size()
            ? actions.get(index)
            : new int[] { -1, -1 };
    }

    /**
     * Reports whether one {@code ALTER TABLE} action is an
     * {@code ALTER COLUMN ... DROP NOT NULL}, which makes a column of a
     * modeled table nullable.
     */
    private boolean dropsNotNull(Node command) {
        return command instanceof AlterTableCmd action
            && action.subtype() == AlterTableType.AT_DropNotNull;
    }

    /**
     * Moves one table out of the schema model, because sqlcj models the tables
     * of one namespace alone: the table is removed, keeping the order of the
     * remaining ones, and a move into the namespace it models leaves the table
     * where it already is.
     *
     * <p>A table with modeled partitions is rejected naming the action, because
     * its partitions would stay in the modeled namespace following a parent
     * sqlcj no longer models.
     */
    void moveTableToSchema(
        AlterObjectSchemaStmt move,
        SourceStatement statement,
        WrittenText written,
        List<Table> tables,
        SchemaNamespace namespace
    ) {
        RangeVar relation = move.relation();

        if (relation == null) {
            return;
        }

        String tableName = parser.support.writtenName(written, relation, namespace);
        int index = parser.support.indexOfTable(tables, tableName);

        if (index < 0) {
            if (move.missingOk()) {
                return;
            }

            throw parser.support.tableNotFound(tableName, tables);
        }

        if (namespace.isModeled(move.newschema())) {
            return;
        }

        if (indexOfPartition(tables, tables.get(index).name()) >= 0) {
            throw parser.support.unsupportedAlterTableAction(
                statement.line(),
                "SET SCHEMA " + move.newschema()
            );
        }

        tables.remove(index);
    }

    /**
     * Renames one table in its position, keeping its columns and constraints,
     * and names the new name in every partition of it, so a partition keeps
     * following its parent.
     */
    void renameTable(
        RenameStmt rename,
        String newName,
        WrittenText written,
        List<Table> tables,
        SchemaNamespace namespace
    ) {
        RangeVar relation = rename.relation();

        if (relation == null) {
            return;
        }

        String tableName = parser.support.writtenName(written, relation, namespace);
        int index = parser.support.indexOfTable(tables, tableName);

        if (index < 0) {
            if (rename.missingOk()) {
                return;
            }

            throw parser.support.tableNotFound(tableName, tables);
        }

        int existing = parser.support.indexOfTable(tables, newName);

        if (existing >= 0 && existing != index) {
            throw parser.support.tableAlreadyExists(newName);
        }

        Table table = tables.get(index);

        tables.replaceAll(partition -> renamePartitionParent(partition, table.name(), newName));

        tables.set(
            index,
            new Table(
                newName,
                table.columns(),
                table.constraints(),
                table.partitionOf(),
                rename.newname()
            )
        );
    }

    /**
     * Renames one column in its position and in the constraints that list it,
     * and in every partition of the altered table, recursively, because
     * PostgreSQL renames a partitioned table's column in its partitions.
     */
    void renameColumn(
        RenameStmt rename,
        WrittenText written,
        List<Table> tables,
        SchemaNamespace namespace
    ) {
        RangeVar relation = rename.relation();

        if (relation == null) {
            return;
        }

        String tableName = parser.support.writtenName(written, relation, namespace);
        int index = parser.support.indexOfTable(tables, tableName);

        if (index < 0) {
            if (rename.missingOk()) {
                return;
            }

            throw parser.support.tableNotFound(tableName, tables);
        }

        renameColumnOfTableAndPartitions(
            rename.subname(),
            parser.support.unquote(written.lastName()),
            rename.newname(),
            columnNameToken(
                new int[] { written.afterName(written.tokenAt(relation.location())), written.lastToken() },
                written
            ),
            written,
            tables,
            index
        );
    }

    private void renameColumnOfTableAndPartitions(
        String oldName,
        String newName,
        String storedName,
        int[] names,
        WrittenText written,
        List<Table> tables,
        int index
    ) {
        Table table = tables.get(index);

        tables.set(index, renamedColumn(table, oldName, newName, storedName, names, written));

        for (int i = 0; i < tables.size(); i++) {
            String parent = tables.get(i).partitionOf();

            if (parent != null && parent.equalsIgnoreCase(table.name())) {
                renameColumnOfTableAndPartitions(
                    oldName,
                    newName,
                    storedName,
                    names,
                    written,
                    tables,
                    i
                );
            }
        }
    }

    private Table renamedColumn(
        Table table,
        String oldName,
        String newName,
        String storedName,
        int[] names,
        WrittenText written
    ) {
        int index = parser.support.indexOfColumn(table.columns(), oldName);

        if (index < 0) {
            throw columnNotFound(table, oldName, names, written);
        }

        int existing = parser.support.indexOfColumn(table.columns(), newName);

        if (existing >= 0 && existing != index) {
            throw parser.support.columnAlreadyExists(table.name(), newName);
        }

        List<Column> columns = new ArrayList<>(table.columns());
        Column column = columns.get(index);

        columns.set(
            index,
            new Column(
                newName,
                column.type(),
                column.nullable(),
                column.unsupportedType(),
                column.enumType(),
                column.array(),
                column.blankPadded(),
                storedName,
                column.domain(),
                column.override()
            )
        );

        List<org.sqlcj.schema.Constraint> constraints = table.constraints().stream()
            .map(constraint -> renameConstraintColumn(constraint, oldName, newName))
            .toList();

        return new Table(
            table.name(),
            columns,
            constraints,
            table.partitionOf(),
            table.sqlName()
        );
    }

    /** Names {@code newName} as the parent of a partition of {@code oldName}. */
    private Table renamePartitionParent(Table table, String oldName, String newName) {
        if (table.partitionOf() == null || !table.partitionOf().equalsIgnoreCase(oldName)) {
            return table;
        }

        return new Table(
            table.name(),
            table.columns(),
            table.constraints(),
            newName,
            table.sqlName()
        );
    }

    /**
     * Applies one {@code ALTER TABLE} action to the table at {@code index} and,
     * when the action changes a modeled column, to every partition of that
     * table, recursively, because PostgreSQL applies a partitioned table's
     * column changes to its partitions.
     */
    private void applyToTableAndPartitions(
        AlterTableCmd command,
        int[] action,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        int index,
        SchemaNamespace namespace
    ) {
        String tableName = tables.get(index).name();

        tables.set(
            index,
            applyCommand(command, action, written, enums, domains, tables, index, namespace)
        );

        if (!propagatesToPartitions(command)) {
            return;
        }

        for (int i = 0; i < tables.size(); i++) {
            String parent = tables.get(i).partitionOf();

            if (parent != null && parent.equalsIgnoreCase(tableName)) {
                applyToTableAndPartitions(
                    command,
                    action,
                    written,
                    enums,
                    domains,
                    tables,
                    i,
                    namespace
                );
            }
        }
    }

    /**
     * Reports whether one {@code ALTER TABLE} action changes a modeled column
     * and therefore reaches the partitions of its table: {@code ADD COLUMN},
     * {@code DROP COLUMN}, a new column type, {@code SET NOT NULL},
     * {@code DROP NOT NULL}, and an added {@code PRIMARY KEY}, which PostgreSQL
     * applies to every partition as well.
     */
    private boolean propagatesToPartitions(AlterTableCmd command) {
        return switch (command.subtype()) {
            case AT_AddColumn,
                AT_AddColumnToView,
                AT_DropColumn,
                AT_AlterColumnType,
                AT_SetNotNull,
                AT_DropNotNull -> true;
            case AT_AddConstraint -> addsPrimaryKey(command);
            default -> false;
        };
    }

    /**
     * Applies one {@code ALTER TABLE} action and returns the altered table.
     *
     * <p>An action that cannot change a modeled column's existence, name, type,
     * or nullability is accepted and leaves the table unchanged. An added
     * {@code PRIMARY KEY} whose columns the statement lists marks them non-null
     * and records no constraint, because PostgreSQL sets {@code NOT NULL} on a
     * key column; a key form that lists none, such as
     * {@code PRIMARY KEY USING INDEX}, stays ignored, so its columns keep the
     * nullability their own declarations state.
     *
     * <p>{@code ALTER COLUMN ... SET DATA TYPE} states the same command as
     * {@code ALTER COLUMN ... TYPE} and is applied as one.
     */
    private Table applyCommand(
        AlterTableCmd command,
        int[] action,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        List<Table> tables,
        int index,
        SchemaNamespace namespace
    ) {
        Table table = tables.get(index);

        return switch (command.subtype()) {
            case AT_AddColumn, AT_AddColumnToView -> addColumn(
                command,
                action,
                written,
                enums,
                domains,
                table,
                namespace
            );
            case AT_DropColumn -> dropColumn(command, action, written, table);
            case AT_AlterColumnType -> changeColumnType(
                command,
                action,
                written,
                enums,
                domains,
                table,
                namespace
            );
            case AT_SetNotNull -> changeNullability(
                List.of(command.name()),
                false,
                table,
                columnNameToken(action, written),
                written
            );
            case AT_DropNotNull -> changeNullability(
                List.of(command.name()),
                true,
                table,
                columnNameToken(action, written),
                written
            );
            case AT_AddConstraint -> addConstraint(command, action, written, table);
            case AT_AttachPartition, AT_DetachPartition, AT_DetachPartitionFinalize ->
                changePartitionLink(command, tables, table, namespace);
            default -> table;
        };
    }

    /**
     * Links or unlinks one partition of the altered table, leaving the altered
     * table itself unchanged. {@code ATTACH PARTITION} links the stated table to
     * the altered one, so it follows its column changes from then on, and
     * {@code DETACH PARTITION} ends that link. A partition sqlcj does not model
     * is ignored, like any other statement about an unmodeled table.
     */
    private Table changePartitionLink(
        AlterTableCmd command,
        List<Table> tables,
        Table table,
        SchemaNamespace namespace
    ) {
        if (!(command.def() instanceof PartitionCmd partition) || partition.name() == null) {
            return table;
        }

        RangeVar relation = partition.name();

        int index = parser.support.indexOfReferencedTable(tables, relation, namespace);

        if (index < 0) {
            return table;
        }

        Table attached = tables.get(index);

        tables.set(
            index,
            new Table(
                attached.name(),
                attached.columns(),
                attached.constraints(),
                command.subtype() == AlterTableType.AT_AttachPartition
                    ? table.name()
                    : null,
                attached.sqlName()
            )
        );

        return table;
    }

    /**
     * Reports whether one {@code ALTER TABLE} action adds a {@code PRIMARY KEY}
     * whose columns the statement lists, which PostgreSQL sets {@code NOT NULL}
     * on.
     */
    private boolean addsPrimaryKey(AlterTableCmd command) {
        return command.def() instanceof Constraint constraint
            && constraint.contype() == ConstrType.CONSTR_PRIMARY
            && !constraint.keys().isEmpty();
    }

    /**
     * Marks the columns of an added {@code PRIMARY KEY} non-null. Every other
     * added constraint is accepted without being modeled, because it cannot
     * affect the generated Java types; dropping a key's constraint leaves its
     * columns non-null, as PostgreSQL leaves them.
     */
    private Table addConstraint(
        AlterTableCmd command,
        int[] action,
        WrittenText written,
        Table table
    ) {
        if (!addsPrimaryKey(command)) {
            return table;
        }

        Constraint constraint = (Constraint) command.def();

        return changeNullability(
            parser.createTableParser.keyColumns(constraint),
            false,
            table,
            keyColumnNames(action, written),
            written
        );
    }

    /**
     * Appends one added column, typed exactly as a {@code CREATE TABLE} column
     * of the same declaration, and records its column-level constraints.
     */
    private Table addColumn(
        AlterTableCmd command,
        int[] action,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        Table table,
        SchemaNamespace namespace
    ) {
        if (!(command.def() instanceof ColumnDef definition)) {
            return table;
        }

        List<Column> columns = new ArrayList<>(table.columns());
        List<org.sqlcj.schema.Constraint> constraints = new ArrayList<>(table.constraints());

        Column column = parser.createTableParser.parseColumn(
            definition,
            written,
            enums,
            domains,
            namespace
        );

        if (parser.support.indexOfColumn(columns, column.name()) >= 0) {
            if (command.missingOk()) {
                return table;
            }

            throw parser.support.columnAlreadyExists(table.name(), column.name());
        }

        columns.add(column);
        constraints.addAll(parser.createTableParser.parseColumnConstraints(definition, written));

        return new Table(
            table.name(),
            columns,
            constraints,
            table.partitionOf(),
            table.sqlName()
        );
    }

    /** Removes one column and every constraint that lists it. */
    private Table dropColumn(
        AlterTableCmd command,
        int[] action,
        WrittenText written,
        Table table
    ) {
        String columnName = command.name();

        int index = parser.support.indexOfColumn(table.columns(), columnName);

        if (index < 0) {
            if (command.missingOk()) {
                return table;
            }

            throw columnNotFound(table, columnName, columnNameToken(action, written), written);
        }

        List<Column> columns = new ArrayList<>(table.columns());

        columns.remove(index);

        List<org.sqlcj.schema.Constraint> constraints = table.constraints().stream()
            .filter(constraint -> !listsColumn(constraint, columnName))
            .toList();

        return new Table(
            table.name(),
            columns,
            constraints,
            table.partitionOf(),
            table.sqlName()
        );
    }

    /**
     * Retypes one column in its position, mapping or recording the new type as a
     * {@code CREATE TABLE} column of the same type would be, and keeping the
     * column's nullability and the name PostgreSQL stores for it, neither of
     * which a type change states.
     */
    private Table changeColumnType(
        AlterTableCmd command,
        int[] action,
        WrittenText written,
        List<EnumType> enums,
        List<DomainType> domains,
        Table table,
        SchemaNamespace namespace
    ) {
        if (!(command.def() instanceof ColumnDef definition)) {
            return table;
        }

        String columnName = command.name();

        int index = parser.support.indexOfColumn(table.columns(), columnName);

        if (index < 0) {
            throw columnNotFound(table, columnName, columnNameToken(action, written), written);
        }

        Column column = table.columns().get(index);

        Column retyped = parser.createTableParser.parseColumn(
            definition,
            written,
            enums,
            domains,
            namespace
        );

        List<Column> columns = new ArrayList<>(table.columns());

        columns.set(
            index,
            new Column(
                column.name(),
                retyped.type(),
                column.nullable(),
                retyped.unsupportedType(),
                retyped.enumType(),
                retyped.array(),
                retyped.blankPadded(),
                column.sqlName(),
                retyped.domain(),
                retyped.override()
            )
        );

        return new Table(
            table.name(),
            columns,
            table.constraints(),
            table.partitionOf(),
            table.sqlName()
        );
    }

    /** Sets the nullability of each named column in its position. */
    private Table changeNullability(
        List<String> columnNames,
        boolean nullable,
        Table table,
        int[] names,
        WrittenText written
    ) {
        List<Column> columns = new ArrayList<>(table.columns());

        for (String columnName : columnNames) {
            int index = parser.support.indexOfColumn(columns, columnName);

            if (index < 0) {
                throw columnNotFound(table, columnName, names, written);
            }

            columns.set(index, parser.support.withNullability(columns.get(index), nullable));
        }

        return new Table(
            table.name(),
            columns,
            table.constraints(),
            table.partitionOf(),
            table.sqlName()
        );
    }

    /**
     * The tokens one column action writes the name of its column in, which is
     * the one token the grammar writes after the action's verb, the optional
     * {@code COLUMN} keyword, and the optional {@code IF EXISTS}. The name is
     * read from that token alone, because a keyword the action writes before it,
     * such as {@code COLUMN} itself, is a name PostgreSQL would store too.
     */
    private int[] columnNameToken(int[] action, WrittenText written) {
        if (action[0] < 0) {
            return action;
        }

        List<String> words = written.words(action[0], action[1]);
        int index = 1;

        if (parser.support.statesWords(words, index, "COLUMN")) {
            index++;
        }

        if (parser.support.statesWords(words, index, "IF", "EXISTS")) {
            index += 2;
        }

        int name = action[0] + index;

        return new int[] { name, name };
    }

    /**
     * The tokens one constraint action writes the names of its key columns in,
     * which is the column list the constraint states, and the whole action
     * where it states none.
     */
    private int[] keyColumnNames(int[] action, WrittenText written) {
        int[] columnList = written.parenthesizedGroup(action[0], action[1]);

        return columnList == null
            ? action
            : columnList;
    }

    /**
     * The failure of an action that names a column the table does not have,
     * quoting the name as the action writes it, because the tree reports only
     * the name PostgreSQL would store for it. {@code names} is the span the
     * grammar writes that name in.
     */
    private SchemaParseException columnNotFound(
        Table table,
        String columnName,
        int[] names,
        WrittenText written
    ) {
        String declaredName = written.writtenNameOf(names[0], names[1], columnName);

        return parser.support.columnNotFound(
            table.name(),
            declaredName == null
                ? columnName
                : declaredName
        );
    }

    private boolean listsColumn(org.sqlcj.schema.Constraint constraint, String columnName) {
        return constraint.columns().stream()
            .anyMatch(column -> column.equalsIgnoreCase(columnName));
    }

    private org.sqlcj.schema.Constraint renameConstraintColumn(
        org.sqlcj.schema.Constraint constraint,
        String oldName,
        String newName
    ) {
        return new org.sqlcj.schema.Constraint(
            constraint.type(),
            constraint.columns().stream()
                .map(column -> column.equalsIgnoreCase(oldName) ? newName : column)
                .toList()
        );
    }
}
