package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.CreateTableAsStmt;
import org.sqlcj.pgparser.nodes.DropStmt;
import org.sqlcj.pgparser.nodes.IntoClause;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.ViewStmt;
import org.sqlcj.pgparser.nodes.WithClause;
import org.sqlcj.schema.DomainType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Records the views and materialized views one schema source states, with the
 * defining query, the declared column list, and the schema each view's columns
 * are fixed against, and keeps the recorded views in step with a dropped
 * {@code NOT NULL} and a renamed enum type.
 *
 * <p>A view's kind, name, column count, and recursiveness come from its own
 * parse tree. Its defining query is the text the statement writes, because
 * PostgreSQL rewrites a recursive view's query and states no text of its own,
 * and so are the written spellings of its column names, which the tree folds.
 */
final class ViewParser {

    /**
     * The clauses PostgreSQL writes after the defining query of a view or a
     * materialized view, which state nothing about the query's columns and are
     * no part of the recorded query text.
     */
    private static final List<String[]> TRAILING_VIEW_CLAUSES = List.of(
        new String[] { "WITH", "CHECK", "OPTION" },
        new String[] { "WITH", "CASCADED", "CHECK", "OPTION" },
        new String[] { "WITH", "LOCAL", "CHECK", "OPTION" },
        new String[] { "WITH", "DATA" },
        new String[] { "WITH", "NO", "DATA" }
    );

    /** PostgreSQL's mark for a relation that lives in a session alone. */
    private static final String TEMPORARY = "t";

    /** The parser these views are recorded for. */
    private final DdlSchemaParser parser;

    ViewParser(DdlSchemaParser parser) {
        this.parser = parser;
    }

    /**
     * Records the view one {@code CREATE [OR REPLACE] [RECURSIVE] VIEW} states.
     *
     * <p>The recorded definition is the view's kind, the text of its defining
     * query, the column list written after its name, and the schema as it stood
     * just before this statement, which is the schema PostgreSQL fixes the
     * view's columns against.
     *
     * <p>A temporary view and a view of a schema sqlcj does not model are
     * recorded nowhere, because PostgreSQL holds neither in the modeled
     * namespace.
     */
    void applyCreateView(
        ViewStmt view,
        SourceStatement statement,
        WrittenText written,
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        SchemaNamespace namespace
    ) {
        recordView(
            view.view(),
            false,
            isRecursive(view),
            false,
            view.aliases().size(),
            statement,
            written,
            tables,
            enums,
            domains,
            views,
            namespace
        );
    }

    /**
     * Records the materialized view one
     * {@code CREATE MATERIALIZED VIEW [IF NOT EXISTS]} states, which PostgreSQL
     * reads as a query written into a relation.
     */
    void applyCreateMaterializedView(
        CreateTableAsStmt createAs,
        SourceStatement statement,
        WrittenText written,
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        SchemaNamespace namespace
    ) {
        IntoClause into = createAs.into();

        if (into == null) {
            return;
        }

        recordView(
            into.rel(),
            true,
            false,
            createAs.ifNotExists(),
            into.colNames().size(),
            statement,
            written,
            tables,
            enums,
            domains,
            views,
            namespace
        );
    }

    private void recordView(
        RangeVar relation,
        boolean materialized,
        boolean recursive,
        boolean ifNotExists,
        int columnCount,
        SourceStatement statement,
        WrittenText written,
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        SchemaNamespace namespace
    ) {
        if (relation == null || TEMPORARY.equals(relation.relpersistence())) {
            return;
        }

        if (!parser.support.isModeled(relation, namespace)) {
            return;
        }

        int nameToken = written.tokenAt(relation.location());
        String viewName = parser.support.writtenName(written, relation, namespace);

        addView(
            new View(
                viewName,
                materialized,
                definingQuery(statement, written),
                columnListNames(written, written.afterName(nameToken), columnCount),
                new Schema(tables, enums, domains, views, namespace.name()),
                recursive,
                false,
                List.of(),
                relation.relname()
            ),
            views,
            ifNotExists
        );
    }

    /**
     * Removes every recorded view one {@code DROP [MATERIALIZED] VIEW} names, of
     * either kind. A name the schema records no view of is no failure, so a
     * history that drops a view it never created keeps loading.
     */
    void applyDropView(DropStmt drop, List<View> views, SchemaNamespace namespace) {
        for (Node dropped : drop.objects()) {
            String viewName = parser.support.modeledName(dropped, namespace);

            if (viewName != null) {
                removeView(views, viewName);
            }
        }
    }

    /**
     * Reports whether one {@code CREATE VIEW} was written
     * {@code CREATE RECURSIVE VIEW}, which sqlcj does not analyze. PostgreSQL
     * rewrites such a statement into a view over a recursive query of the
     * view's own name, whose parts it synthesizes without a position of their
     * own, so the recursive clause it reports at no position is that rewrite.
     */
    private boolean isRecursive(ViewStmt view) {
        if (!(view.query() instanceof SelectStmt select)) {
            return false;
        }

        WithClause with = select.withClause();

        return with != null && with.recursive() && with.location() < 0;
    }

    /**
     * The text of the defining query one {@code CREATE} of a view states: the
     * text after the {@code AS} that follows the view's name, its optional
     * column list, and the optional clauses PostgreSQL places between them —
     * a view's {@code WITH (...)} and a materialized view's {@code USING},
     * {@code WITH (...)}, and {@code TABLESPACE} — without the trailing
     * {@code WITH [CASCADED | LOCAL] CHECK OPTION} or {@code WITH [NO] DATA}
     * clause, which states nothing about the query's columns.
     *
     * <p>The {@code AS} is the first one written outside parentheses, because
     * every clause before it writes its own values inside them. The text is the
     * source as the statement writes it, comments and line breaks included,
     * because it is read again as a query.
     */
    private String definingQuery(SourceStatement statement, WrittenText written) {
        List<String> tokens = statement.tokens();
        int depth = 0;
        int as = -1;

        for (int index = 0; index < tokens.size(); index++) {
            String token = tokens.get(index);

            if ("(".equals(token)) {
                depth++;
            } else if (")".equals(token)) {
                depth--;
            } else if (depth == 0 && "AS".equalsIgnoreCase(token)) {
                as = index;

                break;
            }
        }

        if (as < 0 || as + 1 >= tokens.size()) {
            return "";
        }

        return statement.rawText(as + 1, queryEnd(tokens, as));
    }

    /**
     * The last token of the defining query of a view: the token before its
     * trailing {@code WITH CHECK OPTION} or {@code WITH [NO] DATA} clause, and
     * the statement's own last token otherwise.
     */
    private int queryEnd(List<String> tokens, int as) {
        int end = tokens.size() - 1;

        for (String[] clause : TRAILING_VIEW_CLAUSES) {
            int from = end - clause.length + 1;

            if (from > as + 1 && parser.support.statesWords(tokens, from, clause)) {
                return from - 1;
            }
        }

        return end;
    }

    /**
     * The declared names of the column list one {@code CREATE} of a view
     * writes after the view's name, as the statement writes them, and no name
     * at all where it writes no list. The tree states how many names the list
     * holds, and each of them is read from its own token, because the tree
     * folds a written name.
     */
    private List<String> columnListNames(WrittenText written, int nameEnd, int columnCount) {
        if (columnCount == 0 || nameEnd < 0) {
            return List.of();
        }

        List<String> names = new ArrayList<>();
        int index = nameEnd + 1;

        for (int i = 0; i < columnCount; i++) {
            String name = written.name(index);

            if (name == null) {
                return List.of();
            }

            names.add(name);
            index = written.afterName(index) + 1;
        }

        return List.copyOf(names);
    }

    /**
     * Appends one view, and replaces a recorded view of the same name in its
     * position, because PostgreSQL holds one relation of a name at a time. A
     * {@code CREATE MATERIALIZED VIEW IF NOT EXISTS} of a recorded name keeps
     * the recorded view, as PostgreSQL keeps the relation it has.
     */
    private void addView(View view, List<View> views, boolean ifNotExists) {
        int index = indexOfView(views, view.name());

        if (index < 0) {
            views.add(view);

            return;
        }

        if (ifNotExists) {
            return;
        }

        views.set(index, view);
    }

    /**
     * Removes the recorded view of {@code viewName}, of either kind, if the
     * schema has one.
     */
    private void removeView(List<View> views, String viewName) {
        int index = indexOfView(views, viewName);

        if (index >= 0) {
            views.remove(index);
        }
    }

    /** View names are matched case-insensitively, as a query names them. */
    private int indexOfView(List<View> views, String viewName) {
        for (int i = 0; i < views.size(); i++) {
            if (views.get(i).name().equalsIgnoreCase(viewName)) {
                return i;
            }
        }

        return -1;
    }

    /**
     * Marks the columns of every recorded view nullable, keeping each view's
     * recorded schema as it stood, because a column PostgreSQL made nullable
     * may be read by any of their columns and sqlcj does not track which table
     * column a view column reads.
     */
    void markViewColumnsNullable(List<View> views) {
        views.replaceAll(
            view -> new View(
                view.name(),
                view.materialized(),
                view.query(),
                view.columnNames(),
                view.schema(),
                view.recursive(),
                true,
                view.enumRenames(),
                view.sqlName()
            )
        );
    }

    /**
     * Records one enum type rename with every recorded view, after the renames
     * recorded before it, keeping each view's recorded schema as it stood,
     * because a defining query may name the type by the name it had there.
     */
    void recordViewEnumRename(List<View> views, String typeName, String newName) {
        views.replaceAll(view -> {
            List<View.EnumRename> renames = new ArrayList<>(view.enumRenames());

            renames.add(new View.EnumRename(typeName, newName));

            return new View(
                view.name(),
                view.materialized(),
                view.query(),
                view.columnNames(),
                view.schema(),
                view.recursive(),
                view.columnsNullable(),
                renames,
                view.sqlName()
            );
        });
    }
}
