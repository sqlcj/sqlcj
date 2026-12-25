package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.AlterObjectSchemaStmt;
import org.sqlcj.pgparser.nodes.AlterTableStmt;
import org.sqlcj.pgparser.nodes.ConstrType;
import org.sqlcj.pgparser.nodes.Constraint;
import org.sqlcj.pgparser.nodes.CreateFunctionStmt;
import org.sqlcj.pgparser.nodes.CreateSeqStmt;
import org.sqlcj.pgparser.nodes.CreateStmt;
import org.sqlcj.pgparser.nodes.DefElem;
import org.sqlcj.pgparser.nodes.DefineStmt;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ObjectType;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.RenameStmt;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;
import org.sqlcj.sql.NodeWalk;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Records the names a schema source gives to relations and functions sqlcj does
 * not model, so that a query that reads one is not rejected for naming nothing.
 *
 * <p>A recorded name is never removed, because a name too many only leaves an
 * unknown name to the database, while a name too few would reject valid SQL.
 */
final class UnmodeledNames {

    private final Set<String> relations;

    private final Set<String> functions;

    private final SchemaParserSupport support;

    UnmodeledNames(Schema schema, SchemaParserSupport support) {
        this.support = support;
        this.relations = new HashSet<>(schema.unmodeledRelations());
        this.functions = new HashSet<>(schema.functions());
    }

    Set<String> relations() {
        return relations;
    }

    Set<String> functions() {
        return functions;
    }

    /**
     * Records the names one statement states, read before the statement is
     * applied to {@code tables} and {@code views}.
     */
    void record(Node statement, List<Table> tables, List<View> views, SchemaNamespace namespace) {
        if (statement instanceof CreateSeqStmt create) {
            addRelation(create.sequence(), namespace);
        } else if (statement instanceof CreateStmt create) {
            addIdentitySequences(create, create.relation(), namespace);
        } else if (statement instanceof AlterTableStmt alter) {
            addIdentitySequences(alter, alter.relation(), namespace);
        } else if (statement instanceof SelectStmt select) {
            addSelectInto(select, namespace);
        } else if (statement instanceof CreateFunctionStmt create) {
            addFunction(create.funcname());
        } else if (
            statement instanceof DefineStmt define
                && define.kind() == ObjectType.OBJECT_AGGREGATE
        ) {
            addFunction(define.defnames());
        } else if (statement instanceof AlterObjectSchemaStmt move) {
            addMoved(move, namespace);
        } else if (statement instanceof RenameStmt rename) {
            addRenamed(rename, tables, views, namespace);
        }
    }

    private void addRelation(RangeVar relation, SchemaNamespace namespace) {
        if (relation != null && isModeled(relation, namespace)) {
            relations.add(relation.relname());
        }
    }

    /**
     * The sequences the identity columns of a modeled table name themselves,
     * with {@code GENERATED ... AS IDENTITY (SEQUENCE NAME x)}.
     */
    private void addIdentitySequences(
        Node statement,
        RangeVar table,
        SchemaNamespace namespace
    ) {
        if (table == null || !isModeled(table, namespace)) {
            return;
        }

        NodeWalk.walk(statement, node -> {
            if (
                !(node instanceof Constraint constraint)
                    || constraint.contype() != ConstrType.CONSTR_IDENTITY
            ) {
                return;
            }

            for (Node option : constraint.options()) {
                if (option instanceof DefElem named && "sequence_name".equals(named.defname())) {
                    String sequence = support.modeledName(named.arg(), namespace);

                    if (sequence != null) {
                        relations.add(sequence);
                    }
                }
            }
        });
    }

    /** The first branch of a set operation is the one that states {@code INTO}. */
    private void addSelectInto(SelectStmt select, SchemaNamespace namespace) {
        SelectStmt first = select;

        while (first.larg() != null) {
            first = first.larg();
        }

        if (first.intoClause() != null) {
            addRelation(first.intoClause().rel(), namespace);
        }
    }

    private void addFunction(List<Node> name) {
        if (!name.isEmpty() && name.get(name.size() - 1) instanceof StringValue function) {
            functions.add(function.sval());
        }
    }

    /** A sequence or a view that moves into the modeled namespace. */
    private void addMoved(AlterObjectSchemaStmt move, SchemaNamespace namespace) {
        boolean recorded = switch (move.objectType()) {
            case OBJECT_SEQUENCE, OBJECT_VIEW, OBJECT_MATVIEW -> true;
            default -> false;
        };

        if (recorded && move.relation() != null && namespace.isModeled(move.newschema())) {
            relations.add(move.relation().relname());
        }
    }

    /**
     * Records the new name of a function and of a relation that is no modeled
     * table, and the name of a view whose column is renamed. PostgreSQL accepts
     * {@code ALTER TABLE} for a view and a sequence as well, so a statement on a
     * table counts where the name is one of theirs.
     *
     * <p>A sequence a column owns keeps its name when its table or its column is
     * renamed, so the names of a renamed table's sequences are recorded too.
     */
    private void addRenamed(
        RenameStmt rename,
        List<Table> tables,
        List<View> views,
        SchemaNamespace namespace
    ) {
        RangeVar relation = rename.relation();

        switch (rename.renameType()) {
            case OBJECT_FUNCTION, OBJECT_PROCEDURE, OBJECT_ROUTINE, OBJECT_AGGREGATE ->
                functions.add(rename.newname());
            case OBJECT_TABLE, OBJECT_VIEW, OBJECT_MATVIEW, OBJECT_SEQUENCE, OBJECT_COLUMN -> {
                if (relation == null || !isModeled(relation, namespace)) {
                    return;
                }

                boolean column = rename.renameType() == ObjectType.OBJECT_COLUMN;

                for (Table table : tables) {
                    if (table.name().equalsIgnoreCase(relation.relname())) {
                        addOwnedSequences(table);

                        return;
                    }
                }

                ObjectType altered = column
                    ? rename.relationType()
                    : rename.renameType();

                if (altered != ObjectType.OBJECT_TABLE || isKnown(relation.relname(), views)) {
                    relations.add(
                        column
                            ? relation.relname()
                            : rename.newname()
                    );
                }
            }
            default -> {
            }
        }
    }

    private void addOwnedSequences(Table table) {
        for (Column column : table.columns()) {
            relations.add(table.sqlName() + "_" + column.sqlName() + "_seq");
        }
    }

    /**
     * Reports whether {@code name}, as PostgreSQL stores it, is a recorded
     * relation or one of {@code views}, whose names are matched
     * case-insensitively, as a query names them.
     */
    boolean isKnown(String name, List<View> views) {
        return relations.contains(name)
            || views.stream().anyMatch(view -> view.name().equalsIgnoreCase(name));
    }

    private boolean isModeled(RangeVar relation, SchemaNamespace namespace) {
        return relation.schemaname() == null
            || relation.schemaname().isEmpty()
            || namespace.isModeled(relation.schemaname());
    }
}
