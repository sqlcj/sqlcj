package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.CoercionForm;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.GroupingSet;
import org.sqlcj.pgparser.nodes.GroupingSetKind;
import org.sqlcj.pgparser.nodes.IntegerValue;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.RowExpr;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.sql.NodeWalk;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The values the grouping sets of one {@code SELECT} leave out of some rows.
 *
 * <p>{@code ROLLUP}, {@code CUBE}, and {@code GROUPING SETS} group the same rows
 * several times. A row of a set that does not list a grouped value reads that
 * value as {@code NULL}, whatever the schema declares. A value every set lists,
 * such as {@code a} in {@code GROUP BY a, ROLLUP (b)}, keeps its nullness.
 */
final class GroupingSets {

    private final SourceResolver sources;
    private final SelectStmt select;
    private final Scope scope;

    GroupingSets(SourceResolver sources, SelectStmt select, Scope scope) {
        this.sources = sources;
        this.select = select;
        this.scope = scope;
    }

    /**
     * The level the select list of one {@code SELECT} reads: the level itself
     * where no grouping set leaves a value out, and otherwise the same level
     * with each column left out read as nullable, and with every other
     * expression left out recorded.
     */
    static Scope projected(SourceResolver sources, SelectStmt select, Scope scope) {
        if (select.groupClause().stream().noneMatch(GroupingSet.class::isInstance)) {
            return scope;
        }

        return new GroupingSets(sources, select, scope).projected();
    }

    /** Every value {@code GROUP BY} groups by, in any of its sets. */
    List<Node> grouped() {
        return union(select.groupClause(), this::grouped);
    }

    /** The values that every grouping set lists. */
    List<Node> always() {
        return union(select.groupClause(), this::always);
    }

    /** Whether every grouping set lists one grouped node itself, and not only an equal one. */
    boolean isAlways(Node value) {
        return select.groupClause().stream().anyMatch(item -> isAlways(item, value));
    }

    private boolean isAlways(Node item, Node value) {
        List<Node> members = members(item);

        if (members == null) {
            return value(item) == value;
        }

        if (!(item instanceof GroupingSet set) || set.kind() == GroupingSetKind.GROUPING_SET_SIMPLE) {
            return members.stream().anyMatch(member -> isAlways(member, value));
        }

        return set.kind() == GroupingSetKind.GROUPING_SET_SETS
            && !members.isEmpty()
            && members.stream().allMatch(member -> isAlways(member, value));
    }

    private Scope projected() {
        List<Node> always = always();

        List<Source> projected = new ArrayList<>(scope.sources());
        List<Node> expressions = new ArrayList<>();

        for (Node grouped : grouped()) {
            if (contains(always, grouped)) {
                continue;
            }

            ColumnRef column = sources.directColumn(grouped);

            if (column == null) {
                expressions.add(grouped);

                continue;
            }

            sources.lookupColumn(column, scope)
                .ifPresent(resolved -> leaveOut(resolved, projected));
        }

        return new Scope(
            scope.scanned(),
            List.copyOf(projected),
            scope.commonTableExpressions(),
            scope.enclosing(),
            List.copyOf(expressions)
        );
    }

    /**
     * Reads one column as nullable in the source it resolved in. A column a join
     * merged is the same value in the merged source and in each source it was
     * merged from, so all of them read it so.
     */
    private void leaveOut(ResolvedColumn resolved, List<Source> projected) {
        String name = resolved.column().name();
        boolean merged = resolved.source().merged() || resolved.source().mergesAway(name);

        for (int index = 0; index < projected.size(); index++) {
            Source source = scope.sources().get(index);

            if (
                source == resolved.source()
                    || merged && (source.merged() || source.mergesAway(name))
            ) {
                projected.set(index, projected.get(index).leavingOut(name));
            }
        }
    }

    /** Every value one {@code GROUP BY} item groups by, in any of its sets. */
    private List<Node> grouped(Node item) {
        List<Node> members = members(item);

        return members == null
            ? List.of(value(item))
            : union(members, this::grouped);
    }

    /** The values that every set of one {@code GROUP BY} item lists. */
    private List<Node> always(Node item) {
        List<Node> members = members(item);

        if (members == null) {
            return List.of(value(item));
        }

        if (!(item instanceof GroupingSet set)) {
            return union(members, this::always);
        }

        return switch (set.kind()) {
            case GROUPING_SET_SIMPLE -> union(members, this::always);
            case GROUPING_SET_SETS -> intersection(members);
            default -> List.of();
        };
    }

    /**
     * The items one grouping set or one parenthesized list holds, and
     * {@code null} for an item that is a value of its own.
     */
    private List<Node> members(Node item) {
        if (item instanceof GroupingSet set) {
            return set.content();
        }

        if (item instanceof NodeList list) {
            return list.items();
        }

        return item instanceof RowExpr row && row.rowFormat() == CoercionForm.COERCE_IMPLICIT_CAST
            ? row.args()
            : null;
    }

    /**
     * The expression one item groups by. A whole number is a position of the
     * select list, and a bare name no source of the level exposes is the name of
     * a selected item, as PostgreSQL reads both.
     */
    private Node value(Node item) {
        if (item instanceof A_Const constant && constant.val() instanceof IntegerValue position) {
            return selected(position.ival()).orElse(item);
        }

        ColumnRef column = sources.directColumn(item);

        if (
            column == null
                || column.fields().size() > 1
                || scope.sources().stream()
                    .anyMatch(source -> sources.exposes(source, sources.columnName(column, scope)))
        ) {
            return item;
        }

        return selected(sources.columnName(column, scope)).orElse(item);
    }

    /** The expression at one position, which a wildcard before it leaves unknown. */
    private Optional<Node> selected(int position) {
        List<Node> items = select.targetList();

        if (position < 1 || position > items.size()) {
            return Optional.empty();
        }

        List<Node> expressions = items.subList(0, position)
            .stream()
            .map(item -> ((ResTarget) item).val())
            .toList();

        return expressions.stream().allMatch(this::isOneColumn)
            ? Optional.of(expressions.get(position - 1))
            : Optional.empty();
    }

    private Optional<Node> selected(String alias) {
        return select.targetList()
            .stream()
            .map(ResTarget.class::cast)
            .filter(item -> item.name() != null && !item.name().isEmpty())
            .filter(item -> ItemAlias.of(scope.scanned(), item).written().equalsIgnoreCase(alias))
            .map(ResTarget::val)
            .findFirst();
    }

    /** Whether one selected expression is no wildcard. */
    private boolean isOneColumn(Node expression) {
        return !(expression instanceof ColumnRef) || sources.directColumn(expression) != null;
    }

    private List<Node> intersection(List<Node> members) {
        if (members.isEmpty()) {
            return List.of();
        }

        List<Node> common = new ArrayList<>(always(members.get(0)));

        for (Node member : members) {
            List<Node> listed = always(member);

            common.removeIf(value -> !contains(listed, value));
        }

        return common;
    }

    private static List<Node> union(
        List<Node> members,
        Function<Node, List<Node>> values
    ) {
        return members.stream()
            .flatMap(member -> values.apply(member).stream())
            .toList();
    }

    private boolean contains(List<Node> values, Node value) {
        return values.stream().anyMatch(candidate -> isSame(sources, scope, candidate, value));
    }

    /**
     * Whether two expressions are the same value at one level: the same
     * expression wherever it is written, with each column compared by what it
     * reads, so that {@code u.name} and {@code name} are the same.
     */
    static boolean isSame(SourceResolver sources, Scope scope, Node left, Node right) {
        return NodeWalk.isSame(
            left,
            right,
            (first, second) -> isSameColumn(sources, scope, first, second)
        );
    }

    /** Whether two nodes are references that read the same column at one level. */
    static boolean isSameColumn(SourceResolver sources, Scope scope, Node first, Node second) {
        ColumnRef one = sources.directColumn(first);
        ColumnRef other = sources.directColumn(second);

        if (one == null || other == null) {
            return false;
        }

        Optional<ResolvedColumn> read = sources.lookupColumn(one, scope);

        return read.isPresent() && read.equals(sources.lookupColumn(other, scope));
    }
}
