package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.GroupingFunc;
import org.sqlcj.pgparser.nodes.IntegerValue;
import org.sqlcj.pgparser.nodes.JsonAggConstructor;
import org.sqlcj.pgparser.nodes.JsonArrayAgg;
import org.sqlcj.pgparser.nodes.JsonObjectAgg;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.SortBy;
import org.sqlcj.pgparser.nodes.SubLink;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.pgparser.nodes.WindowDef;
import org.sqlcj.schema.ConstraintType;
import org.sqlcj.sql.NodeWalk;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The expressions with a placeholder that one statement writes twice where
 * PostgreSQL has to see one value, as in
 * {@code SELECT lower(name || :suffix) ... GROUP BY lower(name || :suffix)}.
 *
 * <p>JDBC binds each use of a placeholder as a parameter of its own, so
 * PostgreSQL reads two different expressions. It then rejects the statement, or
 * returns the value in a row whose grouping set leaves it out. The first such
 * expression is kept until the rest of the statement is analyzed, so that a
 * statement with another error still reports that one.
 */
final class RepeatedPlaceholders {

    private static final String REJECTION = """
        %s is in %s and in %s, but PostgreSQL reads each use of a placeholder as a parameter of \
        its own, so the two are not the same value to it; %s""";

    private static final String POSITION_REMEDY = """
        write the position of the SELECT item instead, such as %s""";

    private static final String SUBQUERY_REMEDY = """
        compute it once in a subquery, such as FROM (SELECT %s AS value ...) AS t, and write \
        its column at each use""";

    private UnsupportedOperationException rejection;

    /** Looks for the first such expression of one {@code SELECT} level. */
    void find(QueryAnalyzer analyzer, SelectStmt select, Scope scope) {
        if (rejection == null) {
            rejection = new Level(analyzer, select, scope).rejection();
        }
    }

    /** Rejects the statement if a level of it writes such an expression. */
    void requireNone() {
        if (rejection != null) {
            throw rejection;
        }
    }

    /** One further use of a grouped expression. */
    private record Use(Clause clause, Place place) {
    }

    /** Where one expression stands in its clause. */
    private enum Place {

        /** It is a whole item of the clause. */
        ITEM,

        /** It is a whole {@code PARTITION BY} or {@code ORDER BY} key of a window. */
        WINDOW_KEY,

        /** It is a part of a larger expression. */
        PART
    }

    private enum Clause {
        SELECT("SELECT"),
        HAVING("HAVING"),
        ORDER_BY("ORDER BY"),
        WINDOW("WINDOW");

        private final String keyword;

        Clause(String keyword) {
            this.keyword = keyword;
        }
    }

    /** One {@code SELECT} level, without the subqueries it writes. */
    private static final class Level {

        private final QueryAnalyzer analyzer;
        private final SelectStmt select;
        private final Scope scope;
        private final ColumnOwners owners;
        private final List<Node> items;
        private final List<Node> orderings;

        private Level(QueryAnalyzer analyzer, SelectStmt select, Scope scope) {
            this.analyzer = analyzer;
            this.select = select;
            this.scope = scope;
            this.owners = new ColumnOwners(select, scope);
            this.items = select.targetList().stream().map(item -> ((ResTarget) item).val()).toList();
            this.orderings = orderings(select.sortClause());
        }

        private UnsupportedOperationException rejection() {
            return Stream.<Supplier<UnsupportedOperationException>>of(
                this::groupedRejection,
                this::distinctRejection,
                this::distinctAggregateRejection
            )
                .map(Supplier::get)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        }

        private UnsupportedOperationException groupedRejection() {
            GroupingSets sets = new GroupingSets(analyzer.sources, select, scope);
            List<Node> grouped = sets.grouped();
            List<Node> always = sets.always();

            for (Node value : grouped) {
                if (!binds(value) || writesSubquery(value)) {
                    continue;
                }

                GroupedValue group = group(value, sets, grouped, always);
                List<Use> uses = uses(group, grouped);

                if (!uses.isEmpty()) {
                    return rejected(
                        value,
                        "GROUP BY",
                        uses.get(0).clause().keyword,
                        groupedPositions(group, uses)
                    );
                }
            }

            return null;
        }

        /**
         * What one {@code GROUP BY} makes of one value.
         *
         * @param split   whether {@code GROUP BY} writes the value several times and
         *                no one of them in every set, so that each is {@code NULL} in
         *                some rows
         * @param listed  whether every set lists the value, however it is written
         * @param columns the columns of this level that the value reads
         * @param covered whether PostgreSQL may compute the value anew in every set
         */
        private record GroupedValue(
            Node value,
            boolean split,
            boolean listed,
            List<ColumnRef> columns,
            boolean covered
        ) {
        }

        private GroupedValue group(Node value, GroupingSets sets, List<Node> grouped, List<Node> always) {
            List<Node> written = new ArrayList<>();

            for (Node candidate : grouped) {
                if (isSame(candidate, value) && !containsNode(written, candidate)) {
                    written.add(candidate);
                }
            }

            boolean listed = always.stream().anyMatch(candidate -> isSame(candidate, value));
            List<ColumnRef> columns = columns(value);

            return new GroupedValue(
                value,
                written.size() > 1 && written.stream().noneMatch(sets::isAlways),
                listed,
                columns,
                listed && columns.stream().allMatch(column -> isCovered(column, always))
            );
        }

        /**
         * The uses of one grouped value outside {@code GROUP BY} that PostgreSQL
         * reads as another value, in the order the clauses are written in.
         */
        private List<Use> uses(GroupedValue group, List<Node> grouped) {
            List<Use> uses = new ArrayList<>();

            for (Node item : items) {
                collect(item, Clause.SELECT, Place.ITEM, group, grouped, uses);
            }

            if (select.havingClause() != null) {
                collect(select.havingClause(), Clause.HAVING, Place.ITEM, group, grouped, uses);
            }

            for (Node ordering : orderings) {
                collect(ordering, Clause.ORDER_BY, Place.ITEM, group, grouped, uses);
            }

            for (Node window : select.windowClause()) {
                collect(window, Clause.WINDOW, Place.PART, group, grouped, uses);
            }

            return uses;
        }

        /**
         * Collects the uses of one value in one expression. An expression that is
         * grouped itself, by its position or its alias, is no further use, unless
         * the value is split. What an aggregate or an unknown function reads is not
         * grouped at all.
         */
        private void collect(
            Node node,
            Clause clause,
            Place place,
            GroupedValue group,
            List<Node> grouped,
            List<Use> uses
        ) {
            if (node instanceof SubLink) {
                return;
            }

            if (containsNode(grouped, node)) {
                if (group.split() && isSame(node, group.value())) {
                    uses.add(new Use(clause, place));
                }

                return;
            }

            if (node instanceof GroupingFunc grouping) {
                // PostgreSQL requires the grouped expression itself here.
                if (grouping.args().stream().anyMatch(argument -> isSame(argument, group.value()))) {
                    uses.add(new Use(clause, Place.PART));
                }

                return;
            }

            if (isSame(node, group.value()) && readsAnother(group, clause, place)) {
                uses.add(new Use(clause, place));

                return;
            }

            if (readsRows(node)) {
                return;
            }

            List<Node> keys = node instanceof WindowDef window
                ? Stream.concat(window.partitionClause().stream(), orderings(window.orderClause()).stream()).toList()
                : List.of();

            keys.forEach(key -> collect(key, clause, Place.WINDOW_KEY, group, grouped, uses));

            NodeWalk.children(node)
                .stream()
                .filter(child -> !containsNode(keys, child) && !(node instanceof WindowDef && child instanceof SortBy))
                .forEach(child -> collect(child, clause, Place.PART, group, grouped, uses));
        }

        /**
         * Whether PostgreSQL rejects one further use of a value or reads another
         * value there. It filters the rows by {@code HAVING} with the computed value
         * even where the value is split. A value without a column is the parameter
         * itself, so PostgreSQL never rejects it, but it is another value than the
         * {@code NULL} of a set that leaves it out. That changes the result of a whole
         * {@code SELECT} item, and the order or the partitions of a whole key.
         */
        private boolean readsAnother(GroupedValue group, Clause clause, Place place) {
            if (group.columns().isEmpty()) {
                return !group.listed()
                    && (place == Place.WINDOW_KEY || place == Place.ITEM && clause != Clause.HAVING);
            }

            return !group.covered() || group.split() && clause != Clause.HAVING;
        }

        /**
         * Whether one call reads the rows of a group, or may do so because sqlcj
         * does not know the function. A window call reads the grouped rows.
         */
        private boolean readsRows(Node node) {
            if (node instanceof JsonObjectAgg aggregate) {
                return readsRows(aggregate.constructor());
            }

            if (node instanceof JsonArrayAgg aggregate) {
                return readsRows(aggregate.constructor());
            }

            if (!(node instanceof FuncCall function) || function.over() != null) {
                return false;
            }

            CatalogueCall call = analyzer.projectionResolver.catalogueCall(function, scope.scanned());

            return call == null
                || call.name().equals("jsonb_agg")
                || !analyzer.functionCatalogue.holds(
                    call.name(),
                    call.form(),
                    FunctionCatalogue.Reading.ALL
                );
        }

        private boolean readsRows(JsonAggConstructor constructor) {
            return constructor.over() == null;
        }

        /**
         * The columns of this level that one expression reads. A column of an
         * enclosing level is the same value in every row here.
         */
        private List<ColumnRef> columns(Node value) {
            List<ColumnRef> columns = new ArrayList<>();

            NodeWalk.walk(value, node -> {
                if (node instanceof ColumnRef column && !isOuter(column)) {
                    columns.add(column);
                }
            });

            return columns;
        }

        private boolean isOuter(ColumnRef column) {
            return resolved(column)
                .filter(read -> scope.sources().stream().noneMatch(source -> source == read.source()))
                .isPresent();
        }

        private Optional<ResolvedColumn> resolved(Node column) {
            ColumnRef reference = analyzer.sources.directColumn(column);

            return reference == null
                ? Optional.empty()
                : analyzer.sources.lookupColumn(reference, scope);
        }

        /**
         * Whether PostgreSQL may read one column outside an aggregate because
         * every set groups by the column or by the primary key of its table. A
         * column sqlcj cannot resolve is left to the database, and so is every
         * column where a set lists an item that may be any column.
         */
        private boolean isCovered(ColumnRef column, List<Node> always) {
            ResolvedColumn read = resolved(column).orElse(null);

            if (read == null || always.stream().anyMatch(this::isUnresolved)) {
                return true;
            }

            List<ResolvedColumn> bare = always.stream()
                .map(this::resolved)
                .flatMap(Optional::stream)
                .toList();
            List<Object> owned = owners.of(read);

            return bare.stream().anyMatch(candidate -> isOwned(candidate, read.column().name(), owned))
                || scope.sources()
                    .stream()
                    .filter(source -> owned.stream().anyMatch(owner -> owner == source))
                    .anyMatch(source -> isKeyed(source, bare));
        }

        /**
         * Whether one grouped item is a column reference or a position that sqlcj
         * cannot resolve, such as a position behind a wildcard.
         */
        private boolean isUnresolved(Node grouped) {
            return grouped instanceof A_Const constant && constant.val() instanceof IntegerValue
                || grouped instanceof ColumnRef && resolved(grouped).isEmpty();
        }

        private boolean isKeyed(Source source, List<ResolvedColumn> bare) {
            return source.table() != null
                && source.table()
                    .constraints()
                    .stream()
                    .filter(constraint -> constraint.type() == ConstraintType.PRIMARY_KEY)
                    .anyMatch(
                        key -> key.columns()
                            .stream()
                            .allMatch(
                                name -> bare.stream()
                                    .anyMatch(candidate -> isOwned(candidate, name, List.of(source)))
                            )
                    );
        }

        /** Whether one grouped column is the named column of one of the given owners. */
        private boolean isOwned(ResolvedColumn grouped, String name, List<Object> owned) {
            return grouped.column().name().equalsIgnoreCase(name)
                && owners.of(grouped)
                    .stream()
                    .anyMatch(owner -> owned.stream().anyMatch(candidate -> candidate == owner));
        }

        /**
         * The clauses that name a grouped value by its position, and {@code null}
         * where a position does not reach every use of it. {@code ORDER BY} takes no
         * position of a value without a column, because PostgreSQL before version 18
         * does not sort the {@code NULL} of a set that leaves such a value out.
         */
        private String groupedPositions(GroupedValue group, List<Use> uses) {
            List<Integer> positions = positions(group.value());

            boolean reached = positions.size() == 1
                && uses.stream()
                    .allMatch(
                        use -> use.place() == Place.ITEM
                            && (use.clause() == Clause.SELECT || use.clause() == Clause.ORDER_BY)
                    );

            boolean ordered = uses.stream().anyMatch(use -> use.clause() == Clause.ORDER_BY);

            if (!reached || ordered && group.columns().isEmpty()) {
                return null;
            }

            int position = positions.get(0);
            List<String> clauses = new ArrayList<>();

            if (group.split() || items.get(position - 1) != group.value()) {
                clauses.add("GROUP BY " + position);
            }

            if (ordered) {
                clauses.add("ORDER BY " + position);
            }

            return String.join(" and ", clauses);
        }

        /** The known positions of the whole items that write one value. */
        private List<Integer> positions(Node value) {
            List<Integer> positions = new ArrayList<>();

            for (int index = 0; index < items.size(); index++) {
                if (isWildcard(items.get(index))) {
                    break;
                }

                if (isSame(items.get(index), value)) {
                    positions.add(index + 1);
                }
            }

            return positions;
        }

        private boolean isWildcard(Node item) {
            return item instanceof ColumnRef && analyzer.sources.directColumn(item) == null;
        }

        /**
         * PostgreSQL requires each {@code ORDER BY} item of {@code SELECT DISTINCT}
         * in the select list, and those of {@code DISTINCT ON} in its list until
         * each value of that list is sorted.
         */
        private UnsupportedOperationException distinctRejection() {
            if (select.distinctClause().isEmpty()) {
                return null;
            }

            boolean on = select.distinctClause().get(0) != null;
            List<Node> distinct = on
                ? select.distinctClause().stream().map(this::output).toList()
                : items;

            List<Node> sorted = new ArrayList<>();

            for (Node ordering : orderings) {
                Node ordered = output(ordering);

                if (on && distinct.stream().allMatch(value -> isSorted(value, sorted))) {
                    break;
                }

                sorted.add(ordered);

                boolean repeated = binds(ordered)
                    && distinct.stream().noneMatch(value -> value == ordered)
                    && distinct.stream().anyMatch(value -> isSame(value, ordered));

                if (!repeated) {
                    continue;
                }

                List<Integer> positions = positions(ordered);

                return rejected(
                    ordered,
                    on ? "DISTINCT ON" : "SELECT DISTINCT",
                    "ORDER BY",
                    positions.isEmpty()
                        ? null
                        : (on ? "DISTINCT ON (%1$d) and ORDER BY %1$d" : "ORDER BY %d")
                            .formatted(positions.get(0))
                );
            }

            return null;
        }

        /** Whether PostgreSQL finds one value of {@code DISTINCT ON} among the sorted ones. */
        private boolean isSorted(Node value, List<Node> sorted) {
            return sorted.stream()
                .anyMatch(candidate -> candidate == value || !binds(value) && isSame(candidate, value));
        }

        /**
         * The expression one {@code ORDER BY} or {@code DISTINCT ON} item reads,
         * which a position or a result alias names as well.
         */
        private Node output(Node item) {
            if (item instanceof A_Const constant && constant.val() instanceof IntegerValue position) {
                int index = position.ival() - 1;

                return index >= 0
                    && index < items.size()
                    && items.subList(0, index + 1).stream().noneMatch(this::isWildcard)
                        ? items.get(index)
                        : item;
            }

            return item instanceof ColumnRef column
                && column.fields().size() == 1
                && analyzer.sources.directColumn(column) != null
                    ? named(column).orElse(item)
                    : item;
        }

        private Optional<Node> named(ColumnRef column) {
            String name = analyzer.sources.columnName(column, scope);

            return select.targetList()
                .stream()
                .map(ResTarget.class::cast)
                .filter(item -> item.name() != null && !item.name().isEmpty())
                .filter(item -> ItemAlias.of(scope.scanned(), item).written().equalsIgnoreCase(name))
                .map(ResTarget::val)
                .findFirst();
        }

        /** PostgreSQL requires each {@code ORDER BY} item of a {@code DISTINCT} aggregate among its arguments. */
        private UnsupportedOperationException distinctAggregateRejection() {
            List<Node> expressions = new ArrayList<>(items);

            if (select.havingClause() != null) {
                expressions.add(select.havingClause());
            }

            expressions.addAll(orderings);

            return expressions.stream()
                .map(this::distinctAggregateRejection)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        }

        private UnsupportedOperationException distinctAggregateRejection(Node node) {
            if (node instanceof SubLink) {
                return null;
            }

            if (node instanceof FuncCall function && function.aggDistinct()) {
                for (Node ordering : orderings(function.aggOrder())) {
                    if (binds(ordering) && function.args().stream().anyMatch(value -> isSame(value, ordering))) {
                        return rejected(ordering, "DISTINCT", "ORDER BY", null);
                    }
                }
            }

            return NodeWalk.children(node)
                .stream()
                .map(this::distinctAggregateRejection)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        }

        private UnsupportedOperationException rejected(
            Node value,
            String first,
            String second,
            String positions
        ) {
            String written = scope.scanned().writtenGroup(value);

            return new UnsupportedOperationException(
                REJECTION.formatted(
                    written,
                    first,
                    second,
                    positions == null
                        ? SUBQUERY_REMEDY.formatted(written)
                        : POSITION_REMEDY.formatted(positions)
                )
            );
        }

        /**
         * Whether two expressions are one value with one parameter for each
         * placeholder. A placeholder without a cast is the same as one with a
         * cast, because sqlcj writes the cast of one use at every other.
         */
        private boolean isSame(Node left, Node right) {
            return NodeWalk.isSame(
                left,
                right,
                (first, second) -> isSamePlaceholder(first, second)
                    || isSamePlaceholder(second, first)
                    || GroupingSets.isSameColumn(analyzer.sources, scope, first, second)
            );
        }
    }

    private static boolean isSamePlaceholder(Node bare, Node cast) {
        return bare instanceof ParamRef one
            && cast instanceof TypeCast written
            && written.arg() instanceof ParamRef other
            && one.number() == other.number();
    }

    private static boolean containsNode(List<Node> nodes, Node node) {
        return nodes.stream().anyMatch(candidate -> candidate == node);
    }

    private static List<Node> orderings(List<Node> sorted) {
        return sorted.stream().map(item -> ((SortBy) item).node()).toList();
    }

    private static boolean binds(Node value) {
        return contains(value, ParamRef.class);
    }

    private static boolean writesSubquery(Node value) {
        return contains(value, SubLink.class);
    }

    private static boolean contains(Node value, Class<? extends Node> type) {
        return type.isInstance(value)
            || NodeWalk.children(value).stream().anyMatch(child -> contains(child, type));
    }
}
