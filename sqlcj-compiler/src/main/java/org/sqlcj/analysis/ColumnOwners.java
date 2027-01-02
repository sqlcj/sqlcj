package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.Alias;
import org.sqlcj.pgparser.nodes.JoinExpr;
import org.sqlcj.pgparser.nodes.JoinType;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.RangeFunction;
import org.sqlcj.pgparser.nodes.RangeSubselect;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.ColumnType;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The sources whose column PostgreSQL reads for a column of one {@code SELECT}
 * level, which decides what a grouped column covers.
 *
 * <p>A column that {@code USING} or {@code NATURAL} merges is the left column of
 * an inner or a left join, the right column of a right join, and a column of the
 * join itself for a full join. Where the two columns may have different types,
 * PostgreSQL may convert the column, which makes it one of the join. Every owner
 * that is possible is named then, so that no query that works is rejected.
 */
final class ColumnOwners {

    /** The types whose length or precision may differ, which sqlcj does not know. */
    private static final Set<ColumnType> MODIFIED_TYPES = Set.of(
        ColumnType.VARCHAR,
        ColumnType.DECIMAL,
        ColumnType.TIME,
        ColumnType.TIMESTAMP,
        ColumnType.TIMESTAMP_WITH_TIME_ZONE,
        ColumnType.INTERVAL
    );

    private final List<Node> from;
    private final List<Source> sources;

    ColumnOwners(SelectStmt select, Scope scope) {
        this.from = select.fromClause();
        this.sources = scope.sources();
    }

    /** The owners of one column: a {@link Source}, or the join that merges it. */
    List<Object> of(ResolvedColumn column) {
        if (!column.source().merged()) {
            return List.of(column.source());
        }

        return from.stream()
            .filter(item -> merges(item, column.column().name()))
            .findFirst()
            .map(item -> owners(item, column.column().name()))
            .filter(owners -> !owners.isEmpty())
            .orElseGet(() -> List.copyOf(sources));
    }

    /** Whether a join of one {@code FROM} item merges the named column. */
    private boolean merges(Node item, String name) {
        return item instanceof JoinExpr join
            && (isMerged(join, name) || merges(join.larg(), name) || merges(join.rarg(), name));
    }

    private boolean isMerged(JoinExpr join, String name) {
        return join.isNatural()
            ? !owners(join.larg(), name).isEmpty() && !owners(join.rarg(), name).isEmpty()
            : join.usingClause()
                .stream()
                .anyMatch(used -> used instanceof StringValue value && value.sval().equalsIgnoreCase(name));
    }

    private List<Object> owners(Node item, String name) {
        if (!(item instanceof JoinExpr join)) {
            return source(item)
                .filter(source -> column(source, name).isPresent())
                .<List<Object>>map(List::of)
                .orElse(List.of());
        }

        List<Object> left = owners(join.larg(), name);
        List<Object> right = owners(join.rarg(), name);

        if (!isMerged(join, name)) {
            return left.isEmpty() ? right : left;
        }

        if (join.jointype() == JoinType.JOIN_FULL) {
            return List.of(join);
        }

        List<Object> kept = switch (join.jointype()) {
            case JOIN_LEFT -> left;
            case JOIN_RIGHT -> right;
            default -> isSameType(join, name)
                ? left
                : Stream.concat(left.stream(), right.stream()).toList();
        };

        return isSameType(join, name)
            ? kept
            : Stream.concat(kept.stream(), Stream.of(join)).toList();
    }

    /** Whether both columns of one join certainly have one type, which needs no conversion. */
    private boolean isSameType(JoinExpr join, String name) {
        List<Column> columns = columns(join, name).toList();
        Column first = columns.get(0);

        return first.type() != null
            && !MODIFIED_TYPES.contains(first.type())
            && columns.stream()
                .allMatch(
                    column -> column.type() == first.type()
                        && column.array() == first.array()
                        && Objects.equals(column.enumType(), first.enumType())
                        && Objects.equals(column.domain(), first.domain())
                );
    }

    /** The columns of one name in the sources of one {@code FROM} item. */
    private Stream<Column> columns(Node item, String name) {
        return item instanceof JoinExpr join
            ? Stream.concat(columns(join.larg(), name), columns(join.rarg(), name))
            : source(item).flatMap(source -> column(source, name)).stream();
    }

    private Optional<Source> source(Node item) {
        String exposed = exposedName(item);

        return sources.stream()
            .filter(source -> !source.merged() && source.sqlName() != null && source.sqlName().equals(exposed))
            .findFirst();
    }

    private static String exposedName(Node item) {
        if (item instanceof RangeVar table) {
            return table.alias() == null ? table.relname() : table.alias().aliasname();
        }

        Alias alias = item instanceof RangeSubselect subquery
            ? subquery.alias()
            : item instanceof RangeFunction function ? function.alias() : null;

        return alias == null ? null : alias.aliasname();
    }

    private static Optional<Column> column(Source source, String name) {
        return source.table().columns().stream().filter(column -> column.name().equalsIgnoreCase(name)).findFirst();
    }
}
