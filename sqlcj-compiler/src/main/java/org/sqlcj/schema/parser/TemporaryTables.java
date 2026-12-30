package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.AlterObjectSchemaStmt;
import org.sqlcj.pgparser.nodes.AlterTableStmt;
import org.sqlcj.pgparser.nodes.CommonTableExpr;
import org.sqlcj.pgparser.nodes.CreateStmt;
import org.sqlcj.pgparser.nodes.CreateTableAsStmt;
import org.sqlcj.pgparser.nodes.DiscardMode;
import org.sqlcj.pgparser.nodes.DiscardStmt;
import org.sqlcj.pgparser.nodes.IntoClause;
import org.sqlcj.pgparser.nodes.LockingClause;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ObjectType;
import org.sqlcj.pgparser.nodes.OnCommitAction;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.RenameStmt;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.TableLikeClause;
import org.sqlcj.pgparser.nodes.TransactionStmt;
import org.sqlcj.pgparser.nodes.TransactionStmtKind;
import org.sqlcj.pgparser.nodes.ViewStmt;
import org.sqlcj.pgparser.nodes.WithClause;
import org.sqlcj.sql.NodeWalk;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The temporary tables one schema source has filled from a query, with
 * {@code CREATE TEMPORARY TABLE ... AS} or {@code SELECT ... INTO TEMPORARY}.
 *
 * <p>PostgreSQL drops such a table with its session, so it is no part of the
 * schema and its columns need not be known. While it exists, its unqualified name
 * reads it rather than a table of the schema, so a statement that alters or
 * drops that name leaves the table of the schema alone.
 *
 * <p>A source is read as a session of its own, because whether two migration
 * files share one is not written in either.
 */
final class TemporaryTables {

    /** How PostgreSQL's parse tree marks a table that is declared temporary. */
    private static final String TEMPORARY = "t";

    /** The schema name that names a session's own temporary tables. */
    private static final String TEMPORARY_SCHEMA = "pg_temp";

    /** Whether each table is dropped at the end of its transaction, by stored name. */
    private final Map<String, Boolean> droppedOnCommit = new HashMap<>();

    /**
     * Applies one statement that concerns temporary tables alone, and reports
     * whether it does, so that nothing else reads it.
     */
    boolean apply(Node statement) {
        if (statement instanceof CreateTableAsStmt create) {
            return create.objtype() == ObjectType.OBJECT_TABLE && create(create.into());
        }

        if (statement instanceof SelectStmt select) {
            return create(intoClause(select));
        }

        if (statement instanceof AlterTableStmt alter) {
            return isTemporary(alter.relation());
        }

        if (statement instanceof AlterObjectSchemaStmt move) {
            return isTemporary(move.relation());
        }

        if (statement instanceof RenameStmt rename) {
            return rename(rename);
        }

        if (statement instanceof ViewStmt view) {
            return reads(view.query(), Set.of());
        }

        if (statement instanceof DiscardStmt discard && endsTables(discard)) {
            droppedOnCommit.clear();
        }

        if (statement instanceof TransactionStmt transaction && ends(transaction)) {
            droppedOnCommit.values().removeIf(dropped -> dropped);
        }

        return false;
    }

    /**
     * Drops the temporary table one name of a {@code DROP TABLE} states, and
     * reports whether there is one.
     */
    boolean drop(List<String> nameParts) {
        boolean named = nameParts.size() == 1
            || (nameParts.size() == 2 && TEMPORARY_SCHEMA.equals(nameParts.get(0)));

        return named && droppedOnCommit.remove(nameParts.get(nameParts.size() - 1)) != null;
    }

    /**
     * Rejects a table that copies the columns of a temporary one with
     * {@code LIKE}, because they stand nowhere in the schema source.
     */
    void requireKnownColumns(CreateStmt create) {
        for (Node element : create.tableElts()) {
            if (element instanceof TableLikeClause like && isTemporary(like.relation())) {
                throw new SchemaParseException(
                    "Unsupported CREATE TABLE clause: LIKE %s, which is a temporary table filled from a query"
                        .formatted(like.relation().relname())
                );
            }
        }
    }

    private boolean create(IntoClause into) {
        if (
            into == null
                || into.rel() == null
                || !(TEMPORARY.equals(into.rel().relpersistence())
                    || TEMPORARY_SCHEMA.equals(into.rel().schemaname()))
        ) {
            return false;
        }

        droppedOnCommit.put(
            into.rel().relname(),
            into.onCommit() == OnCommitAction.ONCOMMIT_DROP
        );

        return true;
    }

    private boolean rename(RenameStmt rename) {
        if (!isTemporary(rename.relation())) {
            return false;
        }

        if (rename.renameType() == ObjectType.OBJECT_TABLE) {
            droppedOnCommit.put(
                rename.newname(),
                droppedOnCommit.remove(rename.relation().relname())
            );
        }

        return true;
    }

    /** Whether a name reads one of the tables. */
    private boolean isTemporary(RangeVar relation) {
        return relation != null
            && (isUnqualified(relation) || TEMPORARY_SCHEMA.equals(relation.schemaname()))
            && droppedOnCommit.containsKey(relation.relname());
    }

    private boolean isUnqualified(RangeVar relation) {
        return relation.schemaname() == null || relation.schemaname().isEmpty();
    }

    /**
     * Whether a view's query reads one of the tables, which makes the view a
     * temporary one too. {@code withItems} are the {@code WITH} items in reach,
     * whose names hide a table's. A locking clause names the query's own
     * sources, which are read where they stand.
     */
    private boolean reads(Node node, Set<String> withItems) {
        if (node instanceof RangeVar relation) {
            return isTemporary(relation)
                && !(isUnqualified(relation) && withItems.contains(relation.relname()));
        }

        Set<String> visible = withItems;

        if (node instanceof SelectStmt select && select.withClause() != null) {
            WithClause with = select.withClause();

            visible = new HashSet<>(withItems);

            if (with.recursive()) {
                for (Node item : with.ctes()) {
                    visible.add(((CommonTableExpr) item).ctename());
                }
            }

            for (Node item : with.ctes()) {
                if (reads(((CommonTableExpr) item).ctequery(), visible)) {
                    return true;
                }

                visible.add(((CommonTableExpr) item).ctename());
            }
        }

        for (Node child : NodeWalk.children(node)) {
            if (
                !(child instanceof WithClause)
                    && !(child instanceof LockingClause)
                    && reads(child, visible)
            ) {
                return true;
            }
        }

        return false;
    }

    /** The {@code INTO} of one query, which the first branch of a set operation states. */
    private IntoClause intoClause(SelectStmt select) {
        SelectStmt first = select;

        while (first.larg() != null) {
            first = first.larg();
        }

        return first.intoClause();
    }

    private boolean endsTables(DiscardStmt discard) {
        return discard.target() == DiscardMode.DISCARD_TEMP || discard.target() == DiscardMode.DISCARD_ALL;
    }

    private boolean ends(TransactionStmt transaction) {
        return transaction.kind() == TransactionStmtKind.TRANS_STMT_COMMIT
            || transaction.kind() == TransactionStmtKind.TRANS_STMT_ROLLBACK;
    }
}
