package org.sqlcj.analysis;

import org.sqlcj.analysis.NameScope.Name;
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
import org.sqlcj.pgparser.nodes.DeleteStmt;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.GroupingSet;
import org.sqlcj.pgparser.nodes.IndexElem;
import org.sqlcj.pgparser.nodes.InferClause;
import org.sqlcj.pgparser.nodes.InsertStmt;
import org.sqlcj.pgparser.nodes.JoinExpr;
import org.sqlcj.pgparser.nodes.JoinType;
import org.sqlcj.pgparser.nodes.JsonTable;
import org.sqlcj.pgparser.nodes.LockingClause;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.OnConflictClause;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.RangeFunction;
import org.sqlcj.pgparser.nodes.RangeSubselect;
import org.sqlcj.pgparser.nodes.RangeTableFunc;
import org.sqlcj.pgparser.nodes.RangeTableSample;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.ReturningClause;
import org.sqlcj.pgparser.nodes.ReturningOption;
import org.sqlcj.pgparser.nodes.ReturningOptionKind;
import org.sqlcj.pgparser.nodes.RowExpr;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.SetOperation;
import org.sqlcj.pgparser.nodes.SortBy;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.pgparser.nodes.TypeName;
import org.sqlcj.pgparser.nodes.UpdateStmt;
import org.sqlcj.pgparser.nodes.WithClause;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;
import org.sqlcj.schema.parser.SchemaNamespace;
import org.sqlcj.sql.NodeWalk;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.SqlParseException;
import org.sqlcj.sql.SqlParser;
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
 * Checks every table, alias, and column name a statement writes, in every
 * clause and at every depth, in the scope PostgreSQL resolves it in. A name
 * matches as PostgreSQL stores it, letter case included; only a schema
 * qualifier matches regardless of it, as the configured namespace does.
 *
 * <p>The check knows names alone: it types nothing, and it rejects nothing for
 * a type or for a form sqlcj does not support, which the typed analysis after
 * it does. Where a source's columns are not known it accepts, so that no valid
 * query is rejected on a guess.
 */
final class NameChecker {

    /** The columns PostgreSQL gives every table. */
    static final Set<String> SYSTEM_COLUMNS = Set.of(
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

    /**
     * The source of the row an insert proposed, as a diagnostic writes it and
     * as PostgreSQL stores it.
     */
    private static final Name EXCLUDED = new Name("EXCLUDED", "excluded");

    /** The names {@code RETURNING} reads the row before and after a write by. */
    private static final String OLD_ROW = "old";

    private static final String NEW_ROW = "new";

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
    void check(Node statement) {
        if (statement instanceof SelectStmt select) {
            checkSelect(select, null, null);
        } else if (WriteResolver.isWrite(statement)) {
            checkWrite(statement, null);
        }
    }

    /**
     * Checks one write, as a statement of its own or as a {@code WITH} item, and
     * reports the columns its {@code RETURNING} names, or {@code null} without
     * one.
     */
    private Result checkWrite(Node write, NameScope outer) {
        if (write instanceof InsertStmt insert) {
            return checkInsert(insert, outer);
        }

        return write instanceof UpdateStmt update
            ? checkUpdate(update, outer)
            : checkDelete((DeleteStmt) write, outer);
    }

    /**
     * Checks one {@code INSERT}, whose rows do not see its target. The clauses
     * after them do.
     */
    private Result checkInsert(InsertStmt insert, NameScope outer) {
        NameScope scope = checkWithItems(insert.withClause(), outer);
        Relation target = target(insert.relation());

        for (Node node : insert.cols()) {
            checkAssigned((ResTarget) node, target, scope);
        }

        checkExpression(insert.selectStmt(), scope);
        checkConflict(insert.onConflictClause(), target, scope);

        return checkReturning(insert.returningClause(), target, List.of(target), scope);
    }

    /**
     * Checks one {@code ON CONFLICT}, whose target reads the inserted table
     * alone, and whose {@code DO UPDATE} reads the proposed row too.
     */
    private void checkConflict(OnConflictClause conflict, Relation target, NameScope scope) {
        if (conflict == null) {
            return;
        }

        InferClause infer = conflict.infer();

        if (infer != null) {
            NameScope inserted = scope.of(List.of(target));

            for (Node node : infer.indexElems()) {
                IndexElem element = (IndexElem) node;

                if (element.expr() == null) {
                    requireTargetColumn(element.name(), element.name(), -1, target);
                } else {
                    checkExpression(element.expr(), inserted);
                }
            }

            checkExpression(infer.whereClause(), inserted);
        }

        Relation excluded = new Relation(
            EXCLUDED,
            null,
            target.table(),
            owned(EXCLUDED, target.columns()),
            target.complete(),
            false,
            true,
            false,
            List.of()
        );
        NameScope updating = scope.of(List.of(target, excluded));

        checkAssignments(conflict.targetList(), target, updating);
        checkExpression(conflict.whereClause(), updating);
    }

    private Result checkUpdate(UpdateStmt update, NameScope outer) {
        NameScope scope = checkWithItems(update.withClause(), outer);
        Relation target = target(update.relation());
        List<Relation> sources = checkSources(update.fromClause(), List.of(target), scope, new ArrayList<>());
        NameScope level = scope.of(sources);

        checkAssignments(update.targetList(), target, level);
        checkExpression(update.whereClause(), level);

        return checkReturning(update.returningClause(), target, sources, scope);
    }

    private Result checkDelete(DeleteStmt delete, NameScope outer) {
        NameScope scope = checkWithItems(delete.withClause(), outer);
        Relation target = target(delete.relation());
        List<Relation> sources = checkSources(delete.usingClause(), List.of(target), scope, new ArrayList<>());

        checkExpression(delete.whereClause(), scope.of(sources));

        return checkReturning(delete.returningClause(), target, sources, scope);
    }

    /** Resolves the relation a statement writes, which is never a {@code WITH} item. */
    private Relation target(RangeVar table) {
        return relation(table, new NameScope(List.of(), null, List.of()));
    }

    private void checkAssignments(List<Node> assignments, Relation target, NameScope level) {
        for (Node node : assignments) {
            ResTarget assignment = (ResTarget) node;

            checkAssigned(assignment, target, level);
            checkExpression(assignment.val(), level);
        }
    }

    /**
     * Checks one column a write assigns, and the names its subscripts read. A
     * field after it is left to the database.
     */
    private void checkAssigned(ResTarget assigned, Relation target, NameScope level) {
        List<String> written = WrittenNames.parts(scanned, assigned.location());

        requireTargetColumn(
            assigned.name(),
            written.isEmpty()
                ? assigned.name()
                : written.get(0),
            written.isEmpty()
                ? -1
                : scanned.tokenIndexAt(assigned.location()),
            target
        );
        assigned.indirection().forEach(part -> checkExpression(part, level));
    }

    /**
     * Rejects a column the target does not have, whose name the query writes at
     * {@code token}, which is {@code -1} where that is not known.
     */
    private void requireTargetColumn(String name, String written, int token, Relation target) {
        if (target.complete() && target.matching(name).isEmpty()) {
            throw unknownColumn(
                SourceResolver.columnNotFoundInTable(
                    written,
                    shown(target.table()),
                    shown(target.columnNames())
                ),
                token
            );
        }
    }

    /**
     * The rejection of an unknown column with the position of its name, which is
     * the token at {@code token}, and the rejection as it is for {@code -1}.
     */
    private IllegalArgumentException unknownColumn(IllegalArgumentException rejection, int token) {
        return token < 0
            ? rejection
            : new UnknownColumnException(
                rejection.getMessage(),
                scanned.charStart(token),
                scanned.charEnd(token)
            );
    }

    /**
     * Checks one {@code RETURNING} and reports its result columns, or
     * {@code null} for a write without one. The rows before and after the write
     * are a level around the sources, so that a source of the same name hides
     * them.
     */
    private Result checkReturning(
        ReturningClause returning,
        Relation target,
        List<Relation> sources,
        NameScope scope
    ) {
        if (returning == null) {
            return null;
        }

        String before = OLD_ROW;
        String after = NEW_ROW;

        for (Node node : returning.options()) {
            ReturningOption option = (ReturningOption) node;

            if (option.option() == ReturningOptionKind.RETURNING_OPTION_OLD) {
                before = option.value();
            } else {
                after = option.value();
            }
        }

        NameScope rows = scope.of(List.of(returnedRow(before, target), returnedRow(after, target)));

        return checkTargets(returning.exprs(), new NameScope(sources, rows, scope.withItems()));
    }

    /** The row {@code RETURNING} reads by one name, which no diagnostic lists. */
    private Relation returnedRow(String name, Relation target) {
        return new Relation(
            new Name(null, name),
            null,
            target.table(),
            target.columns(),
            target.complete(),
            target.system(),
            false,
            false,
            List.of()
        );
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
    record ResultColumn(String name, NamedColumn read, boolean call) {
    }

    /** The known result columns of a {@code SELECT}, and whether they are all. */
    record Result(List<ResultColumn> columns, boolean complete) {

        List<ResultColumn> named(String name) {
            return columns.stream().filter(column -> column.name().equals(name)).toList();
        }

        List<Name> names() {
            return columns.stream().map(column -> Name.of(column.name())).toList();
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
     * and, in a recursive list, every item, except that a write may not read
     * itself.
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
                new WithItem(
                    item.ctename(),
                    listed(Name.of(item.ctename()), names(item.aliascolnames())),
                    WriteResolver.isWrite(item.ctequery())
                        && WriteResolver.returningClause(item.ctequery()) == null
                            ? QueryAnalyzer.UNRETURNED_WRITE_REJECTION
                            : null
                )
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

            if (WriteResolver.isWrite(item.ctequery())) {
                List<WithItem> readable = new ArrayList<>(items);

                if (with.recursive()) {
                    readable.set(
                        readable.indexOf(declaredItem),
                        new WithItem(
                            item.ctename(),
                            declaredItem.columns(),
                            QueryAnalyzer.RECURSIVE_WRITE_REJECTION
                        )
                    );
                }

                Result returned = checkWrite(
                    item.ctequery(),
                    new NameScope(List.of(), outer, List.copyOf(readable))
                );

                if (returned != null && definable) {
                    define(declaredItem, returned);
                }
            }

            if (!with.recursive()) {
                items.add(declaredItem);
            }
        }

        return new NameScope(List.of(), outer, items);
    }

    private void define(WithItem item, Result result) {
        Name name = Name.of(item.name());

        item.define(
            renamed(name, columns(name, result), result.complete(), storedNames(item.columns())),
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

        if (matches.size() > 1) {
            throw ambiguousResult(WrittenNames.column(scanned, (ColumnRef) item.node()));
        }

        if (matches.isEmpty() && (names.size() > 1 || result.complete())) {
            throw SetOperationResolver.unknownOrdering(
                scanned,
                item,
                result.columns().isEmpty() || ResultNames.UNNAMED.equals(result.columns().get(0).name())
                    ? "1"
                    : shown(Name.of(result.columns().get(0).name()))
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
            List.of(
                Relation.derived(
                    Name.of(VALUES_SOURCE),
                    columns(Name.of(VALUES_SOURCE), result),
                    true
                )
            )
        );

        checkOrdering(select, level, result);
        checkExpression(select.limitCount(), level);
        checkExpression(select.limitOffset(), level);

        return result;
    }

    private Result checkPlainSelect(SelectStmt select, NameScope scope) {
        List<Relation> named = new ArrayList<>();
        NameScope level = scope.of(checkSources(select.fromClause(), List.of(), scope, named));
        Result result = checkTargets(select.targetList(), level);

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

    /**
     * Checks the items of one {@code FROM} or {@code USING}, and reports the
     * sources of its level: the {@code target} of the write it belongs to, which
     * no item reads, and then theirs.
     */
    private List<Relation> checkSources(
        List<Node> items,
        List<Relation> target,
        NameScope scope,
        List<Relation> named
    ) {
        List<Relation> earlier = new ArrayList<>();
        List<Relation> sources = new ArrayList<>(target);

        for (Node item : items) {
            List<Relation> added = checkSource(item, scope.of(List.copyOf(earlier), target), scope, named);

            requireDistinctNames(sources, added);
            earlier.addAll(added);
            sources.addAll(added);
        }

        return List.copyOf(sources);
    }

    /** Checks the items of one select list or {@code RETURNING}. */
    private Result checkTargets(List<Node> targets, NameScope level) {
        List<ResultColumn> columns = new ArrayList<>();
        boolean complete = true;

        for (Node node : targets) {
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

        if (certainlyDiffer(matches)) {
            throw ambiguousResult(WrittenNames.column(scanned, reference));
        }

        return !matches.isEmpty() || !result.complete();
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

            if (named.stream().noneMatch(source -> locked.relname().equals(source.stored()))) {
                throw SourceResolver.unknownSourceQualifier(
                    WrittenNames.relation(scanned, locked),
                    shown(named.stream().map(Relation::name).toList())
                );
            }
        }
    }

    /**
     * Checks one {@code FROM} item and reports the sources it adds to its level.
     * {@code lateral} is the level a {@code LATERAL} item reads, and every
     * source with a name is added to {@code named}.
     */
    private List<Relation> checkSource(
        Node item,
        NameScope lateral,
        NameScope scope,
        List<Relation> named
    ) {
        if (item instanceof JoinExpr join) {
            return checkJoin(join, lateral, scope, named);
        }

        if (item instanceof RangeTableSample sample) {
            List<Relation> sampled = checkSource(sample.relation(), lateral, scope, named);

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
                    ? lateral
                    : scope
            );
        } else if (item instanceof RangeFunction function) {
            checkExpression(function, lateral);
            source = function(function);
        } else if (item instanceof RangeTableFunc xml) {
            checkExpression(xml, lateral);
            source = unknownColumns(xml.alias(), "xmltable");
        } else if (item instanceof JsonTable json) {
            checkExpression(json, lateral);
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
        Name name = Name.of(
            alias == null
                ? unaliased
                : alias.aliasname()
        );

        return Relation.derived(name, listed(name, columnList(alias)), false);
    }

    private Relation subquery(RangeSubselect subquery, NameScope scope) {
        Result result = checkSelect((SelectStmt) subquery.subquery(), scope, null);
        Alias alias = subquery.alias();
        Name name = alias == null
            ? null
            : Name.of(alias.aliasname());

        return Relation.derived(
            name,
            renamed(
                name == null
                    ? Name.of(UNNAMED_SUBQUERY)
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
        NameScope lateral,
        NameScope scope,
        List<Relation> named
    ) {
        List<Relation> left = checkSource(join.larg(), lateral, scope, named);
        boolean readable = join.jointype() == JoinType.JOIN_INNER || join.jointype() == JoinType.JOIN_LEFT;
        NameScope beside = readable
            ? lateral.of(concat(lateral.sources(), left), lateral.unreadable())
            : lateral.of(lateral.sources(), concat(lateral.unreadable(), left));
        List<Relation> right = checkSource(join.rarg(), beside, scope, named);

        requireDistinctNames(left, right);

        List<Relation> sides = concat(left, right);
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
            Name name = Name.of(join.joinUsingAlias().aliasname());
            Relation using = Relation.derived(name, merged, true).hidden();

            requireDistinctNames(sides, List.of(using));
            named.add(using);

            if (join.alias() == null) {
                joined.add(using);
            }
        }

        if (join.alias() != null) {
            Name name = Name.of(join.alias().aliasname());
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

    private static List<Relation> concat(List<Relation> first, List<Relation> second) {
        return Stream.concat(first.stream(), second.stream()).toList();
    }

    /** The one source of a join's side whose columns the join joins. */
    private Relation joinedColumns(List<Relation> side) {
        return side.stream()
            .filter(Relation::unqualified)
            .findFirst()
            .orElseThrow();
    }

    /** The sources a join joins, without the joined columns of a join inside it. */
    private List<Name> memberNames(List<Relation> sides) {
        return sides.stream()
            .filter(side -> side.members().isEmpty())
            .map(
                side -> side.name() == null
                    ? Name.of(UNNAMED_SUBQUERY)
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

            merged.add(new NamedColumn(Name.of(name), null, false));
        }

        return merged;
    }

    private void requireJoinColumn(String name, Relation side, String sideName, String missing) {
        List<NamedColumn> matches = side.matching(name);

        if (matches.isEmpty() && side.complete()) {
            throw new UnsupportedOperationException(missing.formatted(name));
        }

        if (matches.size() > 1) {
            throw new UnsupportedOperationException(
                SourceResolver.REPEATED_JOIN_COLUMN_REJECTION.formatted(name, sideName)
            );
        }
    }

    private boolean sameColumn(NamedColumn merged, NamedColumn column) {
        return merged.stored().equals(column.stored());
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
                    throw SourceResolver.duplicateSource(shown(source.name()));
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

                if (item.name().equals(table.relname())) {
                    if (item.unreadable() != null) {
                        throw new UnsupportedOperationException(
                            item.unreadable().formatted(item.name())
                        );
                    }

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
                            new Name(column.name(), column.sqlName()),
                            new Name(modeled.name(), modeled.sqlName()),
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
            if (view.sqlName().equals(table.relname())) {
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
            shown(
                Stream.of(
                    schema.tables().stream().map(modelTable -> new Name(modelTable.name(), modelTable.sqlName())),
                    schema.views().stream().map(view -> new Name(view.name(), view.sqlName())),
                    scope.withItems().stream().map(item -> Name.of(item.name()))
                ).flatMap(names -> names).toList()
            )
        );
    }

    private Table modeledTable(String name) {
        return schema.tables().stream()
            .filter(table -> table.sqlName().equals(name))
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
            || reading.unmodeledRelations().contains(name)
            || schema.tables().stream()
                .anyMatch(
                    table -> table.columns().stream()
                        .anyMatch(
                            column -> name.equals(
                                table.sqlName() + "_" + column.sqlName() + "_seq"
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
        Name name = new Name(
            WrittenNames.exposed(scanned, table),
            alias == null
                ? table.relname()
                : alias.aliasname()
        );
        Table modeled = system && complete
            ? modeledTable(table.relname())
            : null;

        return new Relation(
            name,
            alias == null
                ? sourceSchema
                : null,
            modeled == null
                ? name
                : new Name(modeled.name(), modeled.sqlName()),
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
        Map<Schema, Result> results = analyzer.viewResults.computeIfAbsent(view, key -> new IdentityHashMap<>());
        Result known = results.get(reading);

        if (known == null) {
            known = resolvedViewResult(view);
            results.put(reading, known);
        }

        return known;
    }

    private Result resolvedViewResult(View view) {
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
        Name name = new Name(view.name(), view.sqlName());
        List<NamedColumn> columns = new ArrayList<>(
            renamed(
                name,
                columns(name, result),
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
                    new Name(SqlTokens.unquote(view.columnNames().get(index)), column.stored()),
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

        Name exposed = Name.of(name);

        return new Relation(
            exposed,
            null,
            exposed,
            renamed(exposed, listed(exposed, names), true, columnList(source.alias())),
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
        return reading.functions().contains(name);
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
    private NamedColumn checkColumn(ColumnRef reference, NameScope scope, List<Name> others) {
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

            if (matches.size() > 1) {
                throw SourceResolver.ambiguousColumn(
                    WrittenNames.column(scanned, reference),
                    List.of(shown(source.name()))
                );
            }

            if (!matches.isEmpty()) {
                return matches.get(0);
            }

            if (!source.complete() || isSystemColumn(source, name) || isRowFunction(source, name)) {
                return null;
            }
        }

        throw unknownColumn(
            SourceResolver.columnNotFoundInTable(
                WrittenNames.column(scanned, reference),
                shown(sources.get(0).table()),
                shown(sources.get(0).columnNames())
            ),
            WrittenNames.columnToken(scanned, reference)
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

    private NamedColumn unqualifiedColumn(ColumnRef reference, NameScope scope, List<Name> others) {
        String name = names(reference.fields()).get(0);

        for (NameScope level = scope; level != null; level = level.outer()) {
            List<NamedColumn> matches = levelMatches(reference, level);

            if (!matches.isEmpty()) {
                return matches.get(0);
            }

            if (level.unreadable().stream().anyMatch(source -> readsColumn(source, name))) {
                throw columnNotFound(reference, scope, others);
            }

            if (isOpen(level)) {
                return null;
            }
        }

        if (!scope.named(null, name).isEmpty()) {
            return null;
        }

        throw columnNotFound(reference, scope, others);
    }

    private IllegalArgumentException columnNotFound(
        ColumnRef reference,
        NameScope scope,
        List<Name> others
    ) {
        return unknownColumn(
            SourceResolver.columnNotFound(
                WrittenNames.column(scanned, reference),
                shown(scope.sourceNames()),
                shown(Stream.concat(scope.columnNames().stream(), others.stream()).toList())
            ),
            WrittenNames.columnToken(scanned, reference)
        );
    }

    /** Whether a level has a source that may hold a column of any name. */
    private boolean isOpen(NameScope level) {
        return level.sources().stream()
            .anyMatch(source -> source.unqualified() && !source.complete());
    }

    /** Whether an unqualified name is a known column of a source. */
    private boolean readsColumn(Relation source, String name) {
        return source.unqualified()
            && (!source.matching(name).isEmpty() || isSystemColumn(source, name));
    }

    /**
     * The columns of one level an unqualified name reads, and a rejection where
     * PostgreSQL finds more than one, one of a source out of reach included.
     */
    private List<NamedColumn> levelMatches(ColumnRef reference, NameScope level) {
        String name = names(reference.fields()).get(0);
        List<NamedColumn> matches = new ArrayList<>();
        List<List<Name>> sources = new ArrayList<>();

        List<Relation> searched = level.sources().stream().anyMatch(source -> readsColumn(source, name))
            ? concat(level.sources(), level.unreadable())
            : level.sources();

        for (Relation source : searched) {
            if (!source.unqualified()) {
                continue;
            }

            for (NamedColumn column : source.matching(name)) {
                matches.add(column);
                sources.add(source.sourcesOf(column));
            }

            if (isSystemColumn(source, name)) {
                matches.add(new NamedColumn(Name.of(name), source.name(), false));
                sources.add(List.of(source.name()));
            }
        }

        if (matches.size() > 1) {
            throw SourceResolver.ambiguousColumn(
                WrittenNames.column(scanned, reference),
                sources.stream().distinct().map(joined -> String.join(" JOIN ", shown(joined))).toList()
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

        if (last == 0 && sources.size() > 1) {
            throw SourceResolver.duplicateSource(shown(sources.get(1).name()));
        }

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
            shown(scope.sourceNames())
        );
    }

    /** The result columns of a query as the columns of the source it is. */
    private List<NamedColumn> columns(Name source, Result result) {
        return result.columns().stream()
            .map(
                column -> new NamedColumn(
                    Name.of(column.name()),
                    source,
                    column.read() != null && column.read().mapped()
                )
            )
            .toList();
    }

    /** The same columns as columns of one source under its exposed name. */
    private List<NamedColumn> owned(Name source, List<NamedColumn> columns) {
        return columns.stream()
            .map(column -> new NamedColumn(column.name(), source, column.mapped()))
            .toList();
    }

    private List<NamedColumn> listed(Name source, List<String> names) {
        return names.stream()
            .map(name -> new NamedColumn(Name.of(name), source, false))
            .toList();
    }

    /**
     * The columns under the names a column list gives them by position. Where
     * they are not all known, neither are the positions, so only the listed
     * names remain known.
     */
    private List<NamedColumn> renamed(
        Name source,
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
                new NamedColumn(Name.of(names.get(index)), source, columns.get(index).mapped())
            );
        }

        return renamed;
    }

    private List<String> shown(List<Name> names) {
        return names.stream().map(this::shown).toList();
    }

    /**
     * One name as a diagnostic lists it, which is as its declaration writes it,
     * and in SQL identifier delimiters where it names something else without.
     */
    private String shown(Name name) {
        return shown(name, analyzer.sqlParser);
    }

    /** One name as {@link #shown(Name)} writes it. */
    static String shown(Name name, SqlParser parser) {
        return readsAs(name, parser)
            ? name.written()
            : "\"" + name.stored().replace("\"", "\"\"") + "\"";
    }

    /** Whether PostgreSQL's grammar reads the written name as the stored one. */
    private static boolean readsAs(Name name, SqlParser parser) {
        try {
            return parser.parse("SELECT " + name.written()).statement() instanceof SelectStmt select
                && select.targetList().size() == 1
                && select.targetList().get(0) instanceof ResTarget item
                && item.val() instanceof ColumnRef reference
                && reference.fields().size() == 1
                && names(reference.fields()).equals(List.of(name.stored()));
        } catch (SqlParseException rejected) {
            return false;
        }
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
