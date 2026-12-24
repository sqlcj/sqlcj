package org.sqlcj.analysis;

import org.sqlcj.analysis.NameScope.NamedColumn;
import org.sqlcj.analysis.NameScope.Relation;
import org.sqlcj.analysis.NameScope.WithItem;
import org.sqlcj.pgparser.nodes.A_ArrayExpr;
import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.A_Indirection;
import org.sqlcj.pgparser.nodes.A_Star;
import org.sqlcj.pgparser.nodes.Alias;
import org.sqlcj.pgparser.nodes.CoercionForm;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.CommonTableExpr;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.GroupingSet;
import org.sqlcj.pgparser.nodes.JoinExpr;
import org.sqlcj.pgparser.nodes.JoinType;
import org.sqlcj.pgparser.nodes.JsonTable;
import org.sqlcj.pgparser.nodes.LockingClause;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.RangeFunction;
import org.sqlcj.pgparser.nodes.RangeSubselect;
import org.sqlcj.pgparser.nodes.RangeTableFunc;
import org.sqlcj.pgparser.nodes.RangeTableSample;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.RowExpr;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.SetOperation;
import org.sqlcj.pgparser.nodes.SortBy;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.pgparser.nodes.TypeName;
import org.sqlcj.pgparser.nodes.WithClause;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;
import org.sqlcj.schema.parser.SchemaNamespace;
import org.sqlcj.sql.NodeWalk;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.SqlTokens;
import org.sqlcj.sql.StoredName;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Checks every table, alias, and column name a {@code SELECT} writes, in every
 * clause and at every depth, in the scope PostgreSQL resolves it in.
 *
 * <p>The check knows names alone: it types nothing, and it rejects nothing for
 * a type or for a form sqlcj does not support, which the typed analysis after
 * it does. Where a source's columns are not known it accepts, so that no valid
 * query is rejected on a guess.
 */
final class NameChecker {

    /** The columns PostgreSQL gives every table. */
    private static final Set<String> SYSTEM_COLUMNS = Set.of(
        "ctid",
        "xmin",
        "cmin",
        "xmax",
        "cmax",
        "tableoid"
    );

    /**
     * The functions of PostgreSQL 16 that take one row of any type, each of
     * which a query may write as a column of a source, such as
     * {@code u.to_jsonb}.
     */
    private static final Set<String> ROW_FUNCTIONS = Set.of(
        "any_value",
        "array_agg",
        "concat",
        "count",
        "hash_record",
        "json_agg",
        "json_agg_strict",
        "json_build_array",
        "json_build_object",
        "jsonb_agg",
        "jsonb_agg_strict",
        "jsonb_build_array",
        "jsonb_build_object",
        "num_nonnulls",
        "num_nulls",
        "pg_collation_for",
        "pg_column_compression",
        "pg_column_size",
        "pg_typeof",
        "quote_literal",
        "quote_nullable",
        "record_out",
        "record_send",
        "row_to_json",
        "to_json",
        "to_jsonb",
        "any_out",
        "anyelement_out"
    );

    /** The prefix PostgreSQL reserves for its own relations. */
    private static final String CATALOG_PREFIX = "pg_";

    /** The name PostgreSQL gives the rows of a {@code VALUES} statement. */
    private static final String VALUES_SOURCE = "*VALUES*";

    /** The name PostgreSQL's own diagnostics give a subquery without an alias. */
    private static final String UNNAMED_SUBQUERY = "unnamed_subquery";

    private final QueryAnalyzer analyzer;

    private final ScannedQuery scanned;

    private final Schema schema;

    /**
     * The schema the checked query reads, which differs from {@link #schema}
     * inside a view. A view keeps the schema it was created in, but only the
     * reading schema records the relations whose columns are not known.
     */
    private final Schema reading;

    /** The checked references that read a column of a mapped type, by their nodes. */
    private final Set<ColumnRef> mappedReferences = Collections.newSetFromMap(new IdentityHashMap<>());

    /** The result of each checked {@code SELECT}, by its node. */
    private final Map<SelectStmt, Result> results = new IdentityHashMap<>();

    private final ResultNames resultNames = new ResultNames(this::firstResultName);

    NameChecker(QueryAnalyzer analyzer, ScannedQuery scanned, Schema schema) {
        this(analyzer, scanned, schema, schema);
    }

    private NameChecker(
        QueryAnalyzer analyzer,
        ScannedQuery scanned,
        Schema schema,
        Schema reading
    ) {
        this.analyzer = analyzer;
        this.scanned = scanned;
        this.schema = schema;
        this.reading = reading;
    }

    /** Rejects the first unknown or ambiguous name of one statement. */
    void check(SelectStmt statement) {
        checkSelect(statement, null, null);
    }

    /**
     * One result column.
     *
     * @param read the source column the item reads directly, and {@code null}
     *             for any other item and for a merged column, which may be the
     *             column of either side
     * @param call whether the item is a function call, whose value is never
     *             that of a column read directly
     */
    private record ResultColumn(String name, NamedColumn read, boolean call) {
    }

    /** The known result columns of a {@code SELECT}, and whether they are all. */
    private record Result(List<ResultColumn> columns, boolean complete) {

        List<ResultColumn> named(String name) {
            List<ResultColumn> exact = columns.stream()
                .filter(column -> column.name().equals(name))
                .toList();

            return exact.isEmpty()
                ? columns.stream().filter(column -> column.name().equalsIgnoreCase(name)).toList()
                : exact;
        }

        List<String> names() {
            return columns.stream().map(ResultColumn::name).toList();
        }
    }

    /**
     * Checks one {@code SELECT} of any form. {@code self} is the recursive
     * {@code WITH} item it is the body of, whose columns are its first branch's,
     * and {@code null} for every other.
     */
    private Result checkSelect(SelectStmt select, NameScope outer, WithItem self) {
        NameScope scope = checkWithItems(select.withClause(), outer);
        Result result;

        if (select.op() != SetOperation.SETOP_NONE) {
            result = checkSetOperation(select, scope, self);
        } else if (!select.valuesLists().isEmpty()) {
            result = checkValues(select, scope);
        } else {
            result = checkPlainSelect(select, scope);
        }

        results.put(select, result);

        return result;
    }

    private String firstResultName(SelectStmt select) {
        Result result = results.get(select);

        return result == null || !result.complete() || result.columns().isEmpty()
            ? null
            : result.columns().get(0).name();
    }

    /**
     * Checks the items of one {@code WITH} list and reports the level its query
     * starts from, which reads no source yet. An item reads the items before it
     * and, in a recursive list, every item.
     */
    private NameScope checkWithItems(WithClause with, NameScope outer) {
        List<WithItem> items = new ArrayList<>(
            outer == null
                ? List.of()
                : outer.withItems()
        );

        if (with == null) {
            return new NameScope(List.of(), outer, items);
        }

        List<WithItem> declared = new ArrayList<>();

        for (Node node : with.ctes()) {
            CommonTableExpr item = (CommonTableExpr) node;

            declared.add(
                new WithItem(item.ctename(), listed(item.ctename(), names(item.aliascolnames())))
            );
        }

        if (with.recursive()) {
            items.addAll(declared);
        }

        for (int index = 0; index < declared.size(); index++) {
            CommonTableExpr item = (CommonTableExpr) with.ctes().get(index);
            WithItem declaredItem = declared.get(index);

            // A SEARCH or CYCLE clause adds columns, so such an item stays incomplete.
            boolean definable = item.searchClause() == null && item.cycleClause() == null;

            if (item.ctequery() instanceof SelectStmt body) {
                Result result = checkSelect(
                    body,
                    new NameScope(List.of(), outer, List.copyOf(items)),
                    with.recursive() && definable
                        ? declaredItem
                        : null
                );

                if (definable) {
                    define(declaredItem, result);
                }
            }

            if (!with.recursive()) {
                items.add(declaredItem);
            }
        }

        return new NameScope(List.of(), outer, items);
    }

    private void define(WithItem item, Result result) {
        item.define(
            renamed(item.name(), columns(item.name(), result), result.complete(), storedNames(item.columns())),
            result.complete()
        );
    }

    /**
     * Checks one set operation, whose {@code ORDER BY} reads its result columns
     * and nothing else.
     */
    private Result checkSetOperation(SelectStmt select, NameScope scope, WithItem self) {
        Result first = checkSelect(select.larg(), scope, null);

        if (self != null) {
            define(self, first);
        }

        checkSelect(select.rarg(), scope, null);

        Result result = new Result(
            first.columns().stream()
                .map(column -> new ResultColumn(column.name(), null, false))
                .toList(),
            first.complete()
        );

        NameScope ordering = new NameScope(
            List.of(Relation.derived(null, columns(null, result), result.complete())),
            null,
            scope.withItems()
        );

        for (Node node : select.sortClause()) {
            SortBy item = (SortBy) node;

            if (item.node() instanceof ColumnRef column && !isStar(column.fields())) {
                checkSetOperationOrdering(item, names(column.fields()), result);
            } else {
                checkExpression(item.node(), ordering);
            }
        }

        checkExpression(select.limitCount(), scope);
        checkExpression(select.limitOffset(), scope);

        return result;
    }

    private void checkSetOperationOrdering(SortBy item, List<String> names, Result result) {
        List<ResultColumn> matches = names.size() == 1
            ? result.named(names.get(0))
            : List.of();

        if (matches.size() > 1 && sameName(matches)) {
            throw ambiguousResult(WrittenNames.column(scanned, (ColumnRef) item.node()));
        }

        if (matches.isEmpty() && (names.size() > 1 || result.complete())) {
            throw SetOperationResolver.unknownOrdering(
                scanned,
                item,
                result.columns().isEmpty() || ResultNames.UNNAMED.equals(result.columns().get(0).name())
                    ? "1"
                    : result.columns().get(0).name()
            );
        }
    }

    /** Checks one {@code VALUES} statement, whose columns PostgreSQL numbers. */
    private Result checkValues(SelectStmt select, NameScope scope) {
        List<ResultColumn> columns = new ArrayList<>();

        for (Node row : select.valuesLists()) {
            checkExpression(row, scope);
        }

        for (int column = 1; column <= ((NodeList) select.valuesLists().get(0)).items().size(); column++) {
            columns.add(new ResultColumn("column" + column, null, false));
        }

        Result result = new Result(columns, true);
        NameScope level = scope.of(
            List.of(Relation.derived(VALUES_SOURCE, columns(VALUES_SOURCE, result), true))
        );

        checkOrdering(select, level, result);
        checkExpression(select.limitCount(), level);
        checkExpression(select.limitOffset(), level);

        return result;
    }

    private Result checkPlainSelect(SelectStmt select, NameScope scope) {
        List<Relation> sources = new ArrayList<>();
        List<Relation> named = new ArrayList<>();

        for (Node item : select.fromClause()) {
            List<Relation> added = checkSource(item, List.copyOf(sources), scope, named);

            requireDistinctNames(sources, added);
            sources.addAll(added);
        }

        NameScope level = scope.of(List.copyOf(sources));
        Result result = checkTargets(select, level);

        checkExpression(select.whereClause(), level);

        for (Node item : select.groupClause()) {
            checkGrouping(item, level, result);
        }

        checkExpression(select.havingClause(), level);
        checkOrdering(select, level, result);

        for (Node item : select.distinctClause()) {
            checkResultItem(item, level, result);
        }

        checkExpression(select.limitCount(), level);
        checkExpression(select.limitOffset(), level);

        for (Node window : select.windowClause()) {
            checkExpression(window, level);
        }

        for (Node clause : select.lockingClause()) {
            checkLocking((LockingClause) clause, named);
        }

        return result;
    }

    private Result checkTargets(SelectStmt select, NameScope level) {
        List<ResultColumn> columns = new ArrayList<>();
        boolean complete = true;

        for (Node node : select.targetList()) {
            ResTarget item = (ResTarget) node;
            Node value = item.val();

            if (value instanceof ColumnRef reference && isStar(reference.fields())) {
                List<Relation> expanded = reference.fields().size() == 1
                    ? level.sources().stream().filter(Relation::unqualified).toList()
                    : List.of(requireSource(reference, names(reference.fields()), level).get(0));

                for (Relation source : expanded) {
                    source.columns().forEach(column -> columns.add(read(column.stored(), column)));
                    complete = complete && source.complete();
                }

                continue;
            }

            NamedColumn read = null;

            if (value instanceof ColumnRef reference) {
                read = checkColumn(reference, level, List.of());
            } else {
                checkExpression(value, level);
            }

            // A row expanded as (value).* has columns this check does not know.
            String name = value instanceof A_Indirection field && isStar(field.indirection())
                ? null
                : item.name() == null || item.name().isEmpty()
                    ? resultNames.of(value)
                    : item.name();

            if (name == null) {
                complete = false;
            } else if (read != null) {
                columns.add(read(name, read));
            } else {
                columns.add(new ResultColumn(name, null, isOwnValue(value)));
            }
        }

        return new Result(columns, complete);
    }

    private ResultColumn read(String name, NamedColumn column) {
        return new ResultColumn(
            name,
            column.merged()
                ? null
                : column,
            false
        );
    }

    /**
     * Whether an item is a call whose value PostgreSQL tells from any column. A
     * call that names a type, such as {@code date(d)}, is a cast, and one to the
     * column's own type is the column itself.
     */
    private boolean isOwnValue(Node value) {
        return value instanceof FuncCall call
            && !(call.args().size() == 1 && isMappedType(functionName(call), 0));
    }

    /** Checks an {@code ORDER BY}, whose bare names are result columns first. */
    private void checkOrdering(SelectStmt select, NameScope level, Result result) {
        for (Node item : select.sortClause()) {
            checkResultItem(((SortBy) item).node(), level, result);
        }
    }

    private void checkResultItem(Node item, NameScope level, Result result) {
        if (!(item instanceof ColumnRef reference) || !isBare(reference)) {
            checkExpression(item, level);

            return;
        }

        if (!namesResult(reference, result)) {
            checkColumn(reference, level, result.names());
        }
    }

    /**
     * Checks one {@code GROUP BY} item, whose bare name is a source column of
     * this level first, then a result column, and then any other name in scope.
     * The items of a grouping set and of a parenthesized list are items of
     * their own.
     */
    private void checkGrouping(Node item, NameScope level, Result result) {
        if (item instanceof GroupingSet set) {
            set.content().forEach(member -> checkGrouping(member, level, result));
        } else if (item instanceof NodeList list) {
            list.items().forEach(member -> checkGrouping(member, level, result));
        } else if (
            item instanceof RowExpr row
                && row.rowFormat() == CoercionForm.COERCE_IMPLICIT_CAST
        ) {
            row.args().forEach(member -> checkGrouping(member, level, result));
        } else if (!(item instanceof ColumnRef reference) || !isBare(reference)) {
            checkExpression(item, level);
        } else if (!readsLevel(reference, level) && !namesResult(reference, result)) {
            checkColumn(reference, level, result.names());
        }
    }

    /** Whether a bare name reads a source of the level itself, or may do so. */
    private boolean readsLevel(ColumnRef reference, NameScope level) {
        return !levelMatches(reference, level).isEmpty() || isOpen(level);
    }

    /** Whether a bare name reads a result column, or may do so. */
    private boolean namesResult(ColumnRef reference, Result result) {
        List<ResultColumn> matches = result.named(names(reference.fields()).get(0));

        if (sameName(matches) && certainlyDiffer(matches)) {
            throw ambiguousResult(WrittenNames.column(scanned, reference));
        }

        return !matches.isEmpty() || !result.complete();
    }

    private boolean sameName(List<ResultColumn> matches) {
        return matches.stream().map(ResultColumn::name).distinct().count() == 1;
    }

    /**
     * Whether two of the columns are certainly different values: two source
     * columns, or a source column and a call.
     */
    private boolean certainlyDiffer(List<ResultColumn> matches) {
        NamedColumn read = null;

        for (ResultColumn match : matches) {
            if (match.read() != null && read != null && match.read() != read) {
                return true;
            }

            read = match.read() == null
                ? read
                : match.read();
        }

        return read != null && matches.stream().anyMatch(ResultColumn::call);
    }

    private IllegalArgumentException ambiguousResult(String name) {
        return new IllegalArgumentException(
            "Ambiguous column reference '%s' in the result columns".formatted(name)
        );
    }

    /** A {@code FOR UPDATE OF} names a source of its level, one inside a join alias too. */
    private void checkLocking(LockingClause clause, List<Relation> named) {
        for (Node node : clause.lockedRels()) {
            RangeVar locked = (RangeVar) node;

            if (named.stream().noneMatch(source -> locked.relname().equalsIgnoreCase(source.stored()))) {
                throw SourceResolver.unknownSourceQualifier(
                    WrittenNames.relation(scanned, locked),
                    named.stream().map(Relation::name).toList()
                );
            }
        }
    }

    /**
     * Checks one {@code FROM} item and reports the sources it adds to its level.
     * {@code earlier} are the sources a {@code LATERAL} item reads, and every
     * source with a name is added to {@code named}.
     */
    private List<Relation> checkSource(
        Node item,
        List<Relation> earlier,
        NameScope scope,
        List<Relation> named
    ) {
        if (item instanceof JoinExpr join) {
            return checkJoin(join, earlier, scope, named);
        }

        if (item instanceof RangeTableSample sample) {
            List<Relation> sampled = checkSource(sample.relation(), earlier, scope, named);

            sample.args().forEach(argument -> checkExpression(argument, scope));
            checkExpression(sample.repeatable(), scope);

            return sampled;
        }

        Relation source;

        if (item instanceof RangeVar table) {
            source = relation(table, scope);
        } else if (item instanceof RangeSubselect subquery) {
            source = subquery(
                subquery,
                subquery.lateral()
                    ? scope.of(earlier)
                    : scope
            );
        } else if (item instanceof RangeFunction function) {
            checkExpression(function, scope.of(earlier));
            source = function(function);
        } else if (item instanceof RangeTableFunc xml) {
            checkExpression(xml, scope.of(earlier));
            source = unknownColumns(xml.alias(), "xmltable");
        } else if (item instanceof JsonTable json) {
            checkExpression(json, scope.of(earlier));
            source = unknownColumns(json.alias(), "json_table");
        } else {
            source = Relation.derived(null, List.of(), false);
        }

        if (source.name() != null) {
            named.add(source);
        }

        return List.of(source);
    }

    private Relation unknownColumns(Alias alias, String unaliased) {
        String name = alias == null
            ? unaliased
            : alias.aliasname();

        return Relation.derived(name, listed(name, columnList(alias)), false);
    }

    private Relation subquery(RangeSubselect subquery, NameScope scope) {
        Result result = checkSelect((SelectStmt) subquery.subquery(), scope, null);
        Alias alias = subquery.alias();
        String name = alias == null
            ? null
            : alias.aliasname();

        return Relation.derived(
            name,
            renamed(
                name == null
                    ? UNNAMED_SUBQUERY
                    : name,
                columns(name, result),
                result.complete(),
                columnList(alias)
            ),
            result.complete()
        );
    }

    /**
     * Checks one join. The condition reads the two sides alone. After it, an
     * unqualified name reads the joined columns — the merged ones, then the
     * left side's, then the right side's — and an alias of the whole join hides
     * the names of its sides.
     */
    private List<Relation> checkJoin(
        JoinExpr join,
        List<Relation> earlier,
        NameScope scope,
        List<Relation> named
    ) {
        List<Relation> left = checkSource(join.larg(), earlier, scope, named);
        List<Relation> lateral = new ArrayList<>(earlier);

        if (join.jointype() == JoinType.JOIN_INNER || join.jointype() == JoinType.JOIN_LEFT) {
            lateral.addAll(left);
        }

        List<Relation> right = checkSource(join.rarg(), lateral, scope, named);

        requireDistinctNames(left, right);

        List<Relation> sides = Stream.concat(left.stream(), right.stream()).toList();
        Relation leftColumns = joinedColumns(left);
        Relation rightColumns = joinedColumns(right);
        List<NamedColumn> merged = mergedColumns(join, leftColumns, rightColumns);

        checkExpression(join.quals(), scope.of(sides));

        List<NamedColumn> columns = new ArrayList<>(merged);

        Stream.concat(leftColumns.columns().stream(), rightColumns.columns().stream())
            .filter(column -> merged.stream().noneMatch(name -> sameColumn(name, column)))
            .forEach(columns::add);

        boolean complete = leftColumns.complete() && rightColumns.complete();
        List<Relation> joined = new ArrayList<>();

        if (join.alias() == null) {
            sides.forEach(side -> joined.add(side.hidden()));
        }

        if (join.joinUsingAlias() != null) {
            String name = join.joinUsingAlias().aliasname();
            Relation using = Relation.derived(name, merged, true).hidden();

            requireDistinctNames(sides, List.of(using));
            named.add(using);

            if (join.alias() == null) {
                joined.add(using);
            }
        }

        if (join.alias() != null) {
            String name = join.alias().aliasname();
            Relation aliased = Relation.derived(
                name,
                renamed(name, columns, complete, columnList(join.alias())),
                complete
            );

            named.add(aliased);
            joined.add(aliased);
        } else {
            joined.add(
                new Relation(
                    null,
                    null,
                    null,
                    null,
                    columns,
                    complete,
                    false,
                    true,
                    false,
                    memberNames(sides)
                )
            );
        }

        return List.copyOf(joined);
    }

    /** The one source of a join's side whose columns the join joins. */
    private Relation joinedColumns(List<Relation> side) {
        return side.stream()
            .filter(Relation::unqualified)
            .findFirst()
            .orElseThrow();
    }

    /** The sources a join joins, without the joined columns of a join inside it. */
    private List<String> memberNames(List<Relation> sides) {
        return sides.stream()
            .filter(side -> side.members().isEmpty())
            .map(
                side -> side.name() == null
                    ? UNNAMED_SUBQUERY
                    : side.name()
            )
            .toList();
    }

    /**
     * The columns one join merges, which {@code USING} names and
     * {@code NATURAL} takes from the names both sides share. Each must stand
     * once on each side.
     */
    private List<NamedColumn> mergedColumns(JoinExpr join, Relation left, Relation right) {
        List<String> names = join.isNatural()
            ? storedNames(left.columns()).stream()
                .distinct()
                .filter(name -> !right.matching(name).isEmpty())
                .toList()
            : names(join.usingClause());

        List<NamedColumn> merged = new ArrayList<>();

        for (String name : names) {
            requireJoinColumn(name, left, "left", SourceResolver.USING_LEFT_COLUMN_REJECTION);
            requireJoinColumn(name, right, "right", SourceResolver.USING_RIGHT_COLUMN_REJECTION);

            merged.add(new NamedColumn(name, name, null, false));
        }

        return merged;
    }

    private void requireJoinColumn(String name, Relation side, String sideName, String missing) {
        List<NamedColumn> matches = side.matching(name);

        if (matches.isEmpty() && side.complete()) {
            throw new UnsupportedOperationException(missing.formatted(name));
        }

        if (areSameName(matches)) {
            throw new UnsupportedOperationException(
                SourceResolver.REPEATED_JOIN_COLUMN_REJECTION.formatted(name, sideName)
            );
        }
    }

    /** Whether several columns have the one name PostgreSQL stores. */
    private boolean areSameName(List<NamedColumn> matches) {
        return matches.size() > 1
            && matches.stream().map(NamedColumn::stored).distinct().count() == 1;
    }

    private boolean sameColumn(NamedColumn merged, NamedColumn column) {
        return merged.stored().equalsIgnoreCase(column.stored());
    }

    /**
     * Rejects a name two sources of one level expose, as PostgreSQL does,
     * except for two unaliased tables of different schemas.
     */
    private void requireDistinctNames(List<Relation> present, List<Relation> added) {
        for (Relation source : added) {
            for (Relation other : present) {
                boolean differentTables = source.schema() != null
                    && other.schema() != null
                    && !source.schema().equalsIgnoreCase(other.schema());

                if (source.name() != null && source.stored().equals(other.stored()) && !differentTables) {
                    throw SourceResolver.duplicateSource(source.name());
                }
            }
        }
    }

    /**
     * Resolves one named source: a {@code WITH} item, a table, a view, or a
     * relation whose columns are not known.
     */
    private Relation relation(RangeVar table, NameScope scope) {
        String declaredSchema = table.schemaname() == null || table.schemaname().isEmpty()
            ? null
            : table.schemaname();
        Table modeled = new SchemaNamespace(schema.namespace()).isModeled(declaredSchema)
            ? modeledTable(table.relname())
            : null;

        if (declaredSchema == null) {
            for (int index = scope.withItems().size() - 1; index >= 0; index--) {
                WithItem item = scope.withItems().get(index);

                // A name that differs in letter case leaves the table of that name visible.
                if (
                    item.name().equals(table.relname())
                        || (modeled == null && item.name().equalsIgnoreCase(table.relname()))
                ) {
                    return source(table, null, item.columns(), item.complete(), false);
                }
            }
        }

        if (modeled != null) {
            return source(
                table,
                schema.namespace(),
                modeled.columns().stream()
                    .map(
                        column -> new NamedColumn(
                            column.name(),
                            column.sqlName(),
                            modeled.name(),
                            column.type() != null
                        )
                    )
                    .toList(),
                true,
                true
            );
        }

        if (!new SchemaNamespace(schema.namespace()).isModeled(declaredSchema)) {
            return source(table, declaredSchema, List.of(), false, true);
        }

        if (isUnmodeled(table.relname())) {
            return source(table, "", List.of(), false, true);
        }

        for (View view : schema.views()) {
            if (view.name().equalsIgnoreCase(table.relname())) {
                Result result = viewResult(view);

                return source(
                    table,
                    schema.namespace(),
                    renamedView(view, result),
                    result.complete(),
                    view.materialized()
                );
            }
        }

        throw SourceResolver.tableNotFound(
            WrittenNames.relation(scanned, table),
            Stream.concat(
                schema.tables().stream().map(Table::name),
                scope.withItems().stream().map(WithItem::name)
            ).toList()
        );
    }

    private Table modeledTable(String name) {
        return schema.tables().stream()
            .filter(table -> table.name().equalsIgnoreCase(name))
            .findFirst()
            .orElse(null);
    }

    /**
     * Whether a name is a relation PostgreSQL has and the schema models no
     * columns of. PostgreSQL names the sequence of a serial or an identity
     * column after its table and column.
     */
    private boolean isUnmodeled(String name) {
        return name.startsWith(CATALOG_PREFIX)
            || reading.unmodeledRelations().stream().anyMatch(name::equalsIgnoreCase)
            || schema.tables().stream()
                .anyMatch(
                    table -> table.columns().stream()
                        .anyMatch(
                            column -> name.equalsIgnoreCase(
                                table.name() + "_" + column.name() + "_seq"
                            )
                        )
                );
    }

    /** One named source under its alias, which hides its own name and its schema. */
    private Relation source(
        RangeVar table,
        String sourceSchema,
        List<NamedColumn> columns,
        boolean complete,
        boolean system
    ) {
        Alias alias = table.alias();
        String name = WrittenNames.exposed(scanned, table);
        Table modeled = system && complete
            ? modeledTable(table.relname())
            : null;

        return new Relation(
            name,
            alias == null
                ? table.relname()
                : alias.aliasname(),
            alias == null
                ? sourceSchema
                : null,
            modeled == null
                ? name
                : modeled.name(),
            renamed(name, owned(name, columns), complete, columnList(alias)),
            complete,
            system,
            true,
            false,
            List.of()
        );
    }

    /**
     * The result of a view's own query, against the schema it was created in.
     * A name that query gets wrong is the view's failure and not this query's,
     * so it only leaves the columns unknown.
     */
    private Result viewResult(View view) {
        if (view.recursive()) {
            return new Result(
                view.columnNames().stream()
                    .map(name -> new ResultColumn(StoredName.of(name), null, false))
                    .toList(),
                !view.columnNames().isEmpty()
            );
        }

        try {
            ParsedSql parsed = analyzer.sqlParser.parse(view.query());

            if (parsed.statement() instanceof SelectStmt select) {
                return new NameChecker(analyzer, parsed.scanned(), view.schema(), reading)
                    .checkSelect(select, null, null);
            }
        } catch (RuntimeException failure) {
            // The typed analysis states the failure where the query needs the view.
        }

        return new Result(List.of(), false);
    }

    private List<NamedColumn> renamedView(View view, Result result) {
        List<NamedColumn> columns = new ArrayList<>(
            renamed(
                view.name(),
                columns(view.name(), result),
                result.complete(),
                view.columnNames().stream().map(StoredName::of).toList()
            )
        );

        // A diagnostic writes a listed name as the view declares it.
        for (int index = 0; index < Math.min(columns.size(), view.columnNames().size()); index++) {
            NamedColumn column = columns.get(index);

            columns.set(
                index,
                new NamedColumn(
                    SqlTokens.unquote(view.columnNames().get(index)),
                    column.stored(),
                    column.source(),
                    column.mapped()
                )
            );
        }

        return columns;
    }

    /**
     * Resolves one function source. PostgreSQL names it, and the column of a
     * function that returns one value, after its alias or else the function.
     */
    private Relation function(RangeFunction source) {
        List<Node> calls = source.functions().stream()
            .map(
                called -> called instanceof NodeList items && !items.items().isEmpty()
                    ? items.items().get(0)
                    : called
            )
            .toList();
        String called = calls.isEmpty()
            ? null
            : resultNames.of(calls.get(0));
        String name = source.alias() == null
            ? called
            : source.alias().aliasname();

        List<String> returned = calls.size() == 1 && calls.get(0) instanceof FuncCall call
            ? returnedColumns(call, name)
            : List.of();

        if (returned.isEmpty() || !source.coldeflist().isEmpty()) {
            return unknownColumns(source.alias(), called);
        }

        List<String> names = new ArrayList<>(returned);

        if (source.ordinality()) {
            names.add("ordinality");
        }

        return new Relation(
            name,
            name,
            null,
            name,
            renamed(name, listed(name, names), true, columnList(source.alias())),
            true,
            false,
            true,
            names.size() == 1,
            List.of()
        );
    }

    /**
     * The columns of a call of one of the functions sqlcj reads as a source, and
     * none where they are not known. An array of rows expands to the columns of
     * its row, so {@code unnest} is known only over arrays that hold none.
     */
    private List<String> returnedColumns(FuncCall call, String sourceName) {
        String function = functionName(call);

        if (isCreatedFunction(function)) {
            return List.of();
        }

        return switch (function) {
            case SourceResolver.SERIES_FUNCTION -> List.of(sourceName);
            case SourceResolver.JSONB_ELEMENTS_FUNCTION, SourceResolver.JSONB_TEXT_ELEMENTS_FUNCTION ->
                List.of(SourceResolver.JSONB_ELEMENT_COLUMN);
            case SourceResolver.UNNEST_FUNCTION -> {
                if (!call.args().stream().allMatch(this::holdsNoRows)) {
                    yield List.of();
                }

                yield call.args().size() == 1
                    ? List.of(sourceName)
                    : call.args().stream().map(argument -> function).toList();
            }
            default -> List.of();
        };
    }

    /** Whether an array argument is written in a form that states its elements are no rows. */
    private boolean holdsNoRows(Node argument) {
        if (argument instanceof TypeCast cast && cast.typeName() != null) {
            return isMappedType(
                SqlTokens.typeSpelling(scanned, cast.typeName()),
                cast.typeName().arrayBounds().size()
            );
        }

        if (argument instanceof A_ArrayExpr array) {
            return array.elements().stream()
                .allMatch(
                    element -> element instanceof A_Const
                        || element instanceof ParamRef
                        || holdsNoRows(element)
                );
        }

        return argument instanceof ColumnRef reference
            && mappedReferences.contains(reference);
    }

    private boolean isMappedType(String type, int dimensions) {
        return !type.isEmpty()
            && analyzer.columnTypeMapping.map(
                type,
                dimensions,
                schema.enums(),
                schema.domains(),
                new SchemaNamespace(schema.namespace())
            ).mapped();
    }

    /**
     * The function one call names, as PostgreSQL stores it, and the empty text
     * for one qualified with a schema other than PostgreSQL's own.
     */
    private String functionName(FuncCall call) {
        List<String> names = names(call.funcname());

        return names.size() == 1 || (names.size() == 2 && "pg_catalog".equals(names.get(0)))
            ? names.get(names.size() - 1)
            : "";
    }

    private boolean isCreatedFunction(String name) {
        return reading.functions().stream().anyMatch(name::equalsIgnoreCase);
    }

    /**
     * Checks every name below one expression. A nested query is a level of its
     * own. A type is not walked, because the tree holds a type's argument, such
     * as the {@code Point} of {@code geometry(Point, 4326)}, as a column.
     */
    private void checkExpression(Node node, NameScope scope) {
        if (node == null || node instanceof TypeName) {
            return;
        }

        if (node instanceof ColumnRef reference) {
            if (!isStar(reference.fields())) {
                checkColumn(reference, scope, List.of());
            } else if (reference.fields().size() > 1) {
                requireSource(reference, names(reference.fields()), scope);
            }

            return;
        }

        if (node instanceof SelectStmt select) {
            checkSelect(select, scope, null);

            return;
        }

        NodeWalk.children(node).forEach(child -> checkExpression(child, scope));
    }

    /**
     * Resolves one column reference, and reports {@code null} for one that reads
     * no known column: a whole row, a system column, a function written as a
     * column, and a name a source with unknown columns may answer.
     * {@code others} are the names other than source columns a suggestion may
     * name.
     */
    private NamedColumn checkColumn(ColumnRef reference, NameScope scope, List<String> others) {
        NamedColumn column = isBare(reference)
            ? unqualifiedColumn(reference, scope, others)
            : qualifiedColumn(reference, scope);

        if (column != null && column.mapped()) {
            mappedReferences.add(reference);
        }

        return column;
    }

    private NamedColumn qualifiedColumn(ColumnRef reference, NameScope scope) {
        List<String> names = names(reference.fields());
        String name = names.get(names.size() - 1);
        List<Relation> sources = requireSource(reference, names.subList(0, names.size() - 1), scope);

        for (Relation source : sources) {
            List<NamedColumn> matches = source.matching(name);

            if (areSameName(matches)) {
                throw SourceResolver.ambiguousColumn(
                    WrittenNames.column(scanned, reference),
                    List.of(source.name())
                );
            }

            if (!matches.isEmpty()) {
                return matches.get(0);
            }

            if (!source.complete() || isSystemColumn(source, name) || isRowFunction(source, name)) {
                return null;
            }
        }

        throw SourceResolver.columnNotFoundInTable(
            WrittenNames.column(scanned, reference),
            sources.get(0).table(),
            sources.get(0).columnNames()
        );
    }

    /**
     * Whether a name PostgreSQL finds no column for is, or may be, a function it
     * calls with the source's row. The row of a one-value function source is that
     * value, so any function or cast of its type may be one there, such as
     * {@code n.sqrt}, and sqlcj does not know them all.
     */
    private boolean isRowFunction(Relation source, String name) {
        return source.scalar()
            || ROW_FUNCTIONS.contains(name)
            || isCreatedFunction(name);
    }

    private boolean isSystemColumn(Relation source, String name) {
        return source.system() && SYSTEM_COLUMNS.contains(name);
    }

    private NamedColumn unqualifiedColumn(ColumnRef reference, NameScope scope, List<String> others) {
        for (NameScope level = scope; level != null; level = level.outer()) {
            List<NamedColumn> matches = levelMatches(reference, level);

            if (!matches.isEmpty()) {
                return matches.size() == 1
                    ? matches.get(0)
                    : null;
            }

            if (isOpen(level)) {
                return null;
            }
        }

        String name = names(reference.fields()).get(0);

        if (!scope.named(null, name).isEmpty()) {
            return null;
        }

        throw SourceResolver.columnNotFound(
            WrittenNames.column(scanned, reference),
            scope.sourceNames(),
            Stream.concat(scope.columnNames().stream(), others.stream()).toList()
        );
    }

    /** Whether a level has a source that may hold a column of any name. */
    private boolean isOpen(NameScope level) {
        return level.sources().stream()
            .anyMatch(source -> source.unqualified() && !source.complete());
    }

    /**
     * The columns of one level an unqualified name reads, and a rejection where
     * PostgreSQL finds more than one.
     */
    private List<NamedColumn> levelMatches(ColumnRef reference, NameScope level) {
        String name = names(reference.fields()).get(0);
        List<NamedColumn> matches = new ArrayList<>();
        List<String> sources = new ArrayList<>();

        for (Relation source : level.sources()) {
            if (!source.unqualified()) {
                continue;
            }

            for (NamedColumn column : source.matching(name)) {
                matches.add(column);
                sources.add(source.sourceOf(column));
            }

            if (isSystemColumn(source, name)) {
                matches.add(new NamedColumn(name, name, source.name(), false));
                sources.add(source.name());
            }
        }

        if (matches.stream().filter(match -> match.stored().equals(name)).count() > 1) {
            throw SourceResolver.ambiguousColumn(
                WrittenNames.column(scanned, reference),
                sources.stream().distinct().toList()
            );
        }

        return matches;
    }

    /**
     * The sources of the innermost level one qualifier names, which are several
     * only where unaliased tables of two schemas share the name.
     */
    private List<Relation> requireSource(
        ColumnRef reference,
        List<String> qualifier,
        NameScope scope
    ) {
        int last = qualifier.size() - 1;
        List<Relation> sources = scope.named(
            last == 0
                ? null
                : qualifier.get(last - 1),
            qualifier.get(last)
        );

        if (!sources.isEmpty()) {
            return sources;
        }

        List<String> written = WrittenNames.parts(scanned, reference.location());

        throw SourceResolver.unknownSourceQualifier(
            String.join(
                ".",
                written.size() == names(reference.fields()).size()
                    ? written.subList(0, qualifier.size())
                    : qualifier
            ),
            scope.sourceNames()
        );
    }

    /** The result columns of a query as the columns of the source it is. */
    private List<NamedColumn> columns(String source, Result result) {
        return result.columns().stream()
            .map(
                column -> new NamedColumn(
                    column.name(),
                    column.name(),
                    source,
                    column.read() != null && column.read().mapped()
                )
            )
            .toList();
    }

    /** The same columns as columns of one source under its exposed name. */
    private List<NamedColumn> owned(String source, List<NamedColumn> columns) {
        return columns.stream()
            .map(column -> new NamedColumn(column.name(), column.stored(), source, column.mapped()))
            .toList();
    }

    private List<NamedColumn> listed(String source, List<String> names) {
        return names.stream()
            .map(name -> new NamedColumn(name, name, source, false))
            .toList();
    }

    /**
     * The columns under the names a column list gives them by position. Where
     * they are not all known, neither are the positions, so only the listed
     * names remain known.
     */
    private List<NamedColumn> renamed(
        String source,
        List<NamedColumn> columns,
        boolean complete,
        List<String> names
    ) {
        if (names.isEmpty()) {
            return owned(source, columns);
        }

        if (!complete) {
            return listed(source, names);
        }

        List<NamedColumn> renamed = new ArrayList<>(owned(source, columns));

        for (int index = 0; index < Math.min(names.size(), columns.size()); index++) {
            renamed.set(
                index,
                new NamedColumn(names.get(index), names.get(index), source, columns.get(index).mapped())
            );
        }

        return renamed;
    }

    private List<String> columnList(Alias alias) {
        return alias == null
            ? List.of()
            : names(alias.colnames());
    }

    private List<String> storedNames(List<NamedColumn> columns) {
        return columns.stream().map(NamedColumn::stored).toList();
    }

    /** The names one list of a tree states, a star and a subscript left out. */
    private static List<String> names(List<Node> parts) {
        return parts.stream()
            .filter(StringValue.class::isInstance)
            .map(part -> ((StringValue) part).sval())
            .toList();
    }

    private static boolean isStar(List<Node> parts) {
        return !parts.isEmpty() && parts.get(parts.size() - 1) instanceof A_Star;
    }

    private static boolean isBare(ColumnRef reference) {
        return reference.fields().size() == 1 && !isStar(reference.fields());
    }
}
