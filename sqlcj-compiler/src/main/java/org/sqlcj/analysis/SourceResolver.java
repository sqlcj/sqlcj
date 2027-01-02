package org.sqlcj.analysis;

import org.sqlcj.diagnostic.Suggestions;
import org.sqlcj.pgparser.nodes.A_Star;
import org.sqlcj.pgparser.nodes.Alias;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.JoinExpr;
import org.sqlcj.pgparser.nodes.JoinType;
import org.sqlcj.pgparser.nodes.NamedArgExpr;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.RangeFunction;
import org.sqlcj.pgparser.nodes.RangeSubselect;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.SubLink;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.OverrideTarget;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.View;
import org.sqlcj.schema.parser.SchemaNamespace;
import org.sqlcj.sql.NodeWalk;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.StoredName;
import org.sqlcj.type.TypeOverride;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Resolves the sources one query reads and the columns a reference, a
 * wildcard, and a join read through them, and states the rejection of a
 * source and of a join outside the supported subset. It reads the analyzer
 * it belongs to for the facts the rest of one query's analysis resolves.
 */
final class SourceResolver {

    /**
     * The rejection of a bare {@code *} in a {@code SELECT} without
     * {@code FROM}, which has no source for the wildcard to expand, so it names
     * the items such a {@code SELECT} states its result with.
     */
    private static final String SOURCELESS_WILDCARD_REJECTION = """
        SELECT * without FROM selects no columns; list each value with a cast and an alias, \
        such as SELECT now()::timestamptz AS now.""";

    /**
     * The rejection of a column the schema recorded without a mapped type that
     * a wildcard expands to, which names the column and the recorded type as a
     * direct column's rejection does. The query never wrote the column, so the
     * rejection also states that the wildcard selected it and names the fix
     * that leaves it out.
     */
    private static final String WILDCARD_COLUMN_TYPE_REJECTION = """
        Column '%s' has unsupported type %s; a wildcard selects it, so list the columns the \
        query needs instead.""";

    /**
     * The rejection of a {@code CROSS JOIN} that carries a {@code USING} list,
     * which PostgreSQL does not have although the parser reads it, naming the
     * join that merges join columns.
     */
    private static final String CROSS_JOIN_USING_REJECTION = """
        CROSS JOIN takes no USING list; write JOIN ... USING.""";

    /**
     * The rejection of a {@code NATURAL} join that carries an {@code ON}
     * condition or a {@code USING} list, which PostgreSQL does not have
     * although the parser reads it, because {@code NATURAL} states the join
     * columns itself.
     */
    private static final String NATURAL_JOIN_CONDITION_REJECTION = """
        NATURAL JOIN takes no ON condition or USING list.""";

    /**
     * The rejection of a {@code USING} column the left side of its join does
     * not expose, which is the group's output before that join.
     */
    static final String USING_LEFT_COLUMN_REJECTION = """
        USING column %s does not exist in the left side of the join.""";

    /**
     * The rejection of a {@code USING} column the joined source does not
     * expose.
     */
    static final String USING_RIGHT_COLUMN_REJECTION = """
        USING column %s does not exist in the right side of the join.""";

    /**
     * The rejection of a join column one side of its join exposes more
     * than once, which names no single column to merge, as PostgreSQL also
     * rejects it.
     */
    static final String REPEATED_JOIN_COLUMN_REJECTION = """
        Join column %s appears more than once in the %s side of the join.""";

    /**
     * The rejection of one join column whose sides state types this subset
     * resolves to no single type, which names the column and both types as
     * PostgreSQL spells them. A merged column takes no cast, so the named fix
     * is the condition written with {@code ON}.
     */
    private static final String JOIN_COLUMN_TYPE_REJECTION = """
        Join column %s has types %s and %s; write the join condition with ON and a cast.""";

    /**
     * The rejection of a source qualified with a schema other than the one its
     * query group models, which names the source as the query writes it,
     * without its SQL identifier delimiters, the schema it names, the schema
     * the group models, and the setting that would model the named schema
     * instead.
     */
    private static final String OTHER_SCHEMA_SOURCE_REJECTION = """
        %s belongs to schema %s, which this query group does not model; \
        it models schema %s. Set sql[].namespace to %s to model that schema \
        instead.""";

    /**
     * The rejection of a source that names a view or a materialized view whose
     * defining query sqlcj cannot analyze, which names the view as the query
     * writes it, without its SQL identifier delimiters and without the modeled
     * schema qualifier, its kind as PostgreSQL spells it, and the reason the
     * query cannot be analyzed, which is the failure's own text.
     */
    private static final String UNANALYZABLE_VIEW_REJECTION = """
        %s is a %s whose query sqlcj cannot analyze: %s""";

    /**
     * The reason a recursive view's query is one sqlcj cannot analyze, which is
     * the whole of its defining query rather than a failure of one clause.
     */
    private static final String RECURSIVE_VIEW_REASON = """
        sqlcj does not analyze a recursive view.""";

    /**
     * The reason the query of a view that writes a placeholder is one sqlcj
     * cannot analyze, which PostgreSQL does not accept in a view at all.
     */
    private static final String VIEW_PLACEHOLDER_REASON = """
        sqlcj does not analyze a view whose query writes a placeholder.""";

    /**
     * The rejection of a write whose target names a view or a materialized view
     * the schema records, which names the view as the query writes it, without
     * its SQL identifier delimiters and without the modeled schema qualifier,
     * and its kind as PostgreSQL spells it. sqlcj reads a view as a source, so
     * the named fix is the table the view reads.
     */
    private static final String VIEW_WRITE_REJECTION = """
        %s is a %s, which sqlcj reads but does not write through; write to the table it reads \
        instead.""";

    /**
     * The rejection of a source that calls a function sqlcj does not read, or
     * one it reads in a form it does not, which names the function as the query
     * writes it and states what a source may be instead.
     */
    private static final String UNMODELED_FUNCTION_SOURCE_REJECTION = """
        %s(...) is a function source, which sqlcj does not model; a source must be a table, a \
        view, a WITH query, a subquery, or a call of unnest, generate_series, \
        jsonb_array_elements, or jsonb_array_elements_text.""";

    /**
     * The rejection of a source written as {@code ROWS FROM (...)}, whatever
     * functions it calls, which reads several functions side by side and pads
     * the shorter ones with {@code NULL} rows. Each function is a source of its
     * own instead, and the arrays {@code unnest} reads side by side are its own
     * arguments, which is the {@code ROWS FROM} of {@code unnest} calls PostgreSQL
     * reads identically.
     */
    private static final String ROWS_FROM_SOURCE_REJECTION = """
        ROWS FROM (...) is not supported; write each function as a source of its own, or read \
        arrays side by side with unnest(a, b, ...).""";

    /**
     * The rejection of a modeled function source written {@code WITH
     * ORDINALITY}, which adds a row-number column the call itself does not
     * return, naming the function as the query writes it.
     */
    private static final String FUNCTION_SOURCE_ORDINALITY_REJECTION = """
        %s(...) WITH ORDINALITY is not supported.""";

    /**
     * The rejection of a column definition list on a modeled function source,
     * which PostgreSQL accepts only for a function returning {@code record} and
     * which states the columns' types rather than naming them. The named fix is
     * the column list that names them, which this source reads.
     */
    private static final String FUNCTION_SOURCE_COLUMN_DEFINITION_REJECTION = """
        A column definition list on %s(...) is not supported; name its columns without types, \
        such as AS t(a, b).""";

    /**
     * The rejection of a modeled function source without an alias, which is the
     * only name its columns can be read through, naming the function as the
     * query writes it.
     */
    private static final String UNALIASED_FUNCTION_SOURCE_REJECTION = """
        A function source requires an alias, such as %s(...) AS t(value).""";

    /**
     * The rejection of an argument of a modeled function source that states no
     * type the function takes, an uncast placeholder included: the argument as
     * the query writes it, the call it stands in, and the cast of that argument
     * that would state its type.
     */
    private static final String FUNCTION_SOURCE_ARGUMENT_REJECTION = """
        Cannot infer the type of %s in %s; state it with a cast, such as %s::%s""";

    /**
     * The rejection of a {@code generate_series} call whose arguments make none
     * of the series sqlcj reads, which quotes the call as the query writes it.
     */
    private static final String SERIES_ARGUMENTS_REJECTION = """
        %s is not a series sqlcj reads; a series has integer, bigint, or numeric bounds and an \
        optional step, or timestamp or timestamptz bounds and an interval step; state such a \
        type with a cast, such as 1::bigint or '2026-01-01'::timestamptz.""";

    /**
     * The function that expands arrays, as PostgreSQL stores its name, which is
     * also the name PostgreSQL gives every column of an {@code unnest} of
     * several arrays.
     */
    static final String UNNEST_FUNCTION = "unnest";

    /** The function that generates a series, as PostgreSQL stores its name. */
    static final String SERIES_FUNCTION = "generate_series";

    /** The function that expands a JSON array into {@code jsonb} elements. */
    static final String JSONB_ELEMENTS_FUNCTION = "jsonb_array_elements";

    /** The function that expands a JSON array into {@code text} elements. */
    static final String JSONB_TEXT_ELEMENTS_FUNCTION = "jsonb_array_elements_text";

    /**
     * The name PostgreSQL gives the one column of either JSON array function,
     * which declares it, so the source's alias does not name it.
     */
    static final String JSONB_ELEMENT_COLUMN = "value";

    /** The rejection of a system column in a join condition, where no cast helps. */
    private static final String SYSTEM_JOIN_COLUMN_REJECTION = """
        '%s' is a system column of PostgreSQL, which sqlcj does not read in a join condition; \
        join a subquery that selects it with a cast and an alias instead""";

    /** The rejection of a source of a write's {@code FROM} or {@code USING}. */
    private static final String WRITE_SOURCE_REJECTION = "Only table sources are supported.";

    /**
     * The rejection of a subquery source without an alias, which exposes no
     * name its columns could be read through.
     */
    private static final String UNALIASED_FROM_SUBQUERY_REJECTION = """
        A subquery in FROM requires an alias, such as (SELECT ...) AS recent.""";

    /**
     * The rejection of a column list on a subquery alias, which renames the
     * columns of the subquery's {@code SELECT} by position.
     */
    private static final String DERIVED_SOURCE_COLUMN_LIST_REJECTION = """
        A column list on %s is not supported; alias the columns in its SELECT instead.""";

    /**
     * The rejection of a {@code VALUES} list as a subquery source, which has no
     * {@code SELECT} whose columns could take an alias.
     */
    private static final String VALUES_SOURCE_REJECTION = """
        VALUES in FROM is not supported; write its rows as SELECT statements, such as \
        (SELECT 1 AS id UNION ALL SELECT 2) AS %s""";

    /**
     * The rejection of a derived source two of whose columns expose one name,
     * which makes a reference to that name ambiguous.
     */
    private static final String DERIVED_SOURCE_COLUMN_NAME_REJECTION = """
        Derived source %s has more than one column named %s; give each a distinct alias.""";

    /** The analysis whose query these sources are resolved for. */
    private final QueryAnalyzer analyzer;

    SourceResolver(QueryAnalyzer analyzer) {
        this.analyzer = analyzer;
    }

    /**
     * Resolves one query source: a subquery in the clause, a source that names
     * a common table expression in scope, which reads that expression rather
     * than the schema table of the same name as PostgreSQL resolves it, a
     * table of the schema, or a view the schema records, which is resolved
     * after the table of its name.
     *
     * <p>{@code lateral} is the level a {@code LATERAL} subquery's body reads
     * as the one enclosing it, which the clause resolving this source states;
     * every other subquery source sees no source of the query around it, so it
     * is analyzed with no enclosing level at all.
     *
     * <p>Every source position reaches this method, so a source that calls a
     * function is read here: a call of one of the functions sqlcj reads is the
     * derived source its result states, and every other function source is
     * rejected naming the function. Every other source outside the subset keeps
     * the rejection its clause states.
     */
    private Source resolveSource(
        Node fromItem,
        String unsupportedSourceRejection,
        Analysis analysis,
        List<Source> commonTableExpressions,
        boolean nullable,
        Scope lateral
    ) {
        if (fromItem instanceof RangeSubselect subquery) {
            return toSubquerySource(
                subquery,
                analysis,
                commonTableExpressions,
                nullable,
                subquery.lateral()
                    ? lateral
                    : null
            );
        }

        if (fromItem instanceof RangeFunction tableFunction) {
            return toFunctionSource(tableFunction, analysis, nullable, lateral);
        }

        if (!(fromItem instanceof RangeVar table)) {
            throw new UnsupportedOperationException(unsupportedSourceRejection);
        }

        ScannedQuery scanned = analysis.parsedSql().scanned();
        Source commonTableExpression = findCommonTableExpression(
            scanned,
            table,
            commonTableExpressions
        );

        if (commonTableExpression != null) {
            requireReadableCommonTableExpression(commonTableExpression);

            return toDerivedSource(
                table.alias() == null
                    ? commonTableExpression.name()
                    : WrittenNames.alias(scanned, table.alias(), table.location()),
                sourceSqlName(table),
                commonTableExpression.table().columns(),
                nullable
            );
        }

        View view = recordedView(scanned, table, analysis.schema());

        if (view != null) {
            return toViewSource(scanned, table, view, analysis.schema(), nullable);
        }

        return toSource(scanned, table, analysis.schema(), nullable);
    }

    /**
     * Resolves one source that calls a function, which is the derived source a
     * call of {@code unnest}, {@code generate_series},
     * {@code jsonb_array_elements}, or {@code jsonb_array_elements_text} exposes
     * and a rejection for every other function source.
     *
     * <p>Every fact is read from the tree rather than from the written text: a
     * {@code ROWS FROM} list, which reads several functions side by side, is
     * rejected whatever it calls, and every other source states the one call it
     * makes. A call this subset does not read as a source — another function, a
     * qualified name, and a modeled function written with no argument, a named
     * argument, {@code DISTINCT}, {@code ORDER BY}, {@code FILTER},
     * {@code WITHIN GROUP}, {@code OVER}, {@code *}, or {@code VARIADIC} —
     * states what a source may be instead. {@code WITH ORDINALITY}
     * and a column definition list, which state columns the call does not
     * return, and a missing alias, which is the only name the columns can be
     * read through, are each rejected on their own.
     */
    private Source toFunctionSource(
        RangeFunction tableFunction,
        Analysis analysis,
        boolean nullable,
        Scope lateral
    ) {
        if (tableFunction.isRowsfrom()) {
            throw new UnsupportedOperationException(ROWS_FROM_SOURCE_REJECTION);
        }

        FuncCall function = firstFunction(tableFunction);
        String written = writtenFunctionName(analysis, function);

        if (!readsFunction(tableFunction, function)) {
            throw new UnsupportedOperationException(
                UNMODELED_FUNCTION_SOURCE_REJECTION.formatted(written)
            );
        }

        if (tableFunction.ordinality()) {
            throw new UnsupportedOperationException(
                FUNCTION_SOURCE_ORDINALITY_REJECTION.formatted(written)
            );
        }

        if (!tableFunction.coldeflist().isEmpty()) {
            throw new UnsupportedOperationException(
                FUNCTION_SOURCE_COLUMN_DEFINITION_REJECTION.formatted(written)
            );
        }

        Alias alias = tableFunction.alias();

        if (alias == null) {
            throw new UnsupportedOperationException(
                UNALIASED_FUNCTION_SOURCE_REJECTION.formatted(written)
            );
        }

        return toCalledSource(alias, function, written, analysis, nullable, lateral);
    }

    /**
     * Reports whether one function source calls a function sqlcj reads:
     * PostgreSQL's own one-part name, which the tree reports as the name it
     * stores the function under, written as the single call of its source with
     * at least one positional argument, and exactly one for a JSON array
     * function, and with none of the forms that change what the call expands.
     */
    private boolean readsFunction(RangeFunction tableFunction, FuncCall function) {
        List<Node> called = tableFunction.functions();

        if (
            called.size() != 1
                || !(called.get(0) instanceof NodeList items)
                || items.items().isEmpty()
                || items.items().get(0) != function
        ) {
            return false;
        }

        int arguments = function.args().size();

        boolean modeled = switch (analyzer.builtinFunction(function)) {
            case UNNEST_FUNCTION, SERIES_FUNCTION -> arguments > 0;
            case JSONB_ELEMENTS_FUNCTION, JSONB_TEXT_ELEMENTS_FUNCTION -> arguments == 1;
            default -> false;
        };

        return modeled
            && function.args().stream().noneMatch(NamedArgExpr.class::isInstance)
            && !function.aggDistinct()
            && function.aggOrder().isEmpty()
            && function.aggFilter() == null
            && !function.aggWithinGroup()
            && function.over() == null
            && !function.aggStar()
            && !function.funcVariadic();
    }

    /**
     * Resolves one modeled function source into the derived source its call
     * exposes, under the alias it is written with, which is also the name a
     * qualified reference and a wildcard read it through, as a subquery source's
     * alias is.
     *
     * <p>Its columns are named as PostgreSQL names them: the alias itself for a
     * {@code generate_series} and an {@code unnest} of one array, the function's
     * own name for each array of an {@code unnest} of several, and {@code value}
     * for a JSON array function. A column list on the alias then renames them by
     * position as it renames a {@code WITH} item's columns. A list
     * longer than the columns names a column the call does not return, and two
     * columns of one name, which an {@code unnest} of several arrays writes
     * without a column list, make every reference to that name ambiguous, so
     * each is rejected where any derived source's is.
     *
     * <p>PostgreSQL reports each name of the list as the name it stores, so
     * each is handed on delimited, with its own quotes doubled, and keeps that
     * spelling as the column's name and the name the statement reads it under.
     */
    private Source toCalledSource(
        Alias alias,
        FuncCall function,
        String written,
        Analysis analysis,
        boolean nullable,
        Scope lateral
    ) {
        String name = alias.aliasname();

        return toDerivedSource(
            name,
            name,
            analyzer.renamedDerivedColumns(
                name,
                analyzer.declaredColumnListNames(alias.colnames())
                    .stream()
                    .map(storedName -> '"' + storedName.replace("\"", "\"\"") + '"')
                    .toList(),
                calledColumns(function, name, analysis, lateral),
                written + "(...)"
            ),
            nullable
        );
    }

    /**
     * The columns one modeled function source exposes, each named as PostgreSQL
     * names it before a column list renames it.
     */
    private List<org.sqlcj.schema.Column> calledColumns(
        FuncCall function,
        String name,
        Analysis analysis,
        Scope lateral
    ) {
        return switch (analyzer.builtinFunction(function)) {
            case SERIES_FUNCTION -> List.of(seriesColumn(function, name, analysis, lateral));
            case JSONB_ELEMENTS_FUNCTION -> List.of(
                jsonbElementColumn(function, ColumnType.JSONB, false, analysis, lateral)
            );
            case JSONB_TEXT_ELEMENTS_FUNCTION -> List.of(
                jsonbElementColumn(function, ColumnType.TEXT, true, analysis, lateral)
            );
            default -> unnestColumns(function, name, analysis, lateral);
        };
    }

    /**
     * The one column a {@code generate_series} source exposes, which has the
     * type PostgreSQL resolves the call's arguments to and is never {@code NULL},
     * because a {@code NULL} argument generates no row at all.
     *
     * <p>An argument that states no type, an uncast placeholder included, is
     * rejected naming the cast that would state it, the first such argument
     * first, and arguments whose types make no series sqlcj reads are rejected
     * naming the series it does.
     */
    private org.sqlcj.schema.Column seriesColumn(
        FuncCall function,
        String name,
        Analysis analysis,
        Scope lateral
    ) {
        List<FunctionCatalogue.Argument> arguments = new ArrayList<>();

        for (Node argument : function.args()) {
            FunctionCatalogue.Argument fact = calledArgument(argument, analysis, lateral);

            if (
                fact.kind() == FunctionCatalogue.Kind.UNTYPED
                    || fact.kind() == FunctionCatalogue.Kind.PLACEHOLDER
            ) {
                throw untypedArgument(argument, function, "<type>", analysis);
            }

            arguments.add(fact);
        }

        ColumnType type = analyzer.functionCatalogue.seriesType(arguments);

        if (type == null) {
            throw new UnsupportedOperationException(
                SERIES_ARGUMENTS_REJECTION.formatted(
                    analysis.parsedSql().scanned().writtenGroup(function)
                )
            );
        }

        return new org.sqlcj.schema.Column(name, type, false);
    }

    /**
     * The one column a JSON array function exposes, whose type and nullness the
     * function itself states: a JSON {@code null} element is a {@code jsonb}
     * value of its own, but {@code NULL} once it is read as {@code text}.
     *
     * <p>The result never depends on the argument, so an untyped literal and an
     * argument of no known type, such as {@code doc -> 'items'}, reach the
     * database as written. An uncast placeholder, which no function source
     * types, and an argument of a type other than {@code jsonb} are rejected
     * naming the cast.
     */
    private org.sqlcj.schema.Column jsonbElementColumn(
        FuncCall function,
        ColumnType type,
        boolean nullable,
        Analysis analysis,
        Scope lateral
    ) {
        Node argument = function.args().get(0);
        FunctionCatalogue.Argument document = calledArgument(argument, analysis, lateral);

        boolean accepted = switch (document.kind()) {
            case TYPED -> document.type().type() == ColumnType.JSONB && !document.type().array();
            case PLACEHOLDER -> false;
            case LITERAL, UNTYPED -> true;
        };

        if (!accepted) {
            throw untypedArgument(argument, function, "jsonb", analysis);
        }

        return new org.sqlcj.schema.Column(JSONB_ELEMENT_COLUMN, type, nullable);
    }

    /**
     * The facts one argument of a modeled function source states, which are the
     * facts a catalogue call's argument states, resolved against the level a
     * {@code LATERAL} source reads, which is the level PostgreSQL reads a
     * function source's argument in whether or not the query writes
     * {@code LATERAL}. A direct column the schema recorded without a mapped type
     * is rejected as a selected column of it is.
     */
    private FunctionCatalogue.Argument calledArgument(
        Node argument,
        Analysis analysis,
        Scope lateral
    ) {
        ColumnRef column = directColumn(argument);

        if (column != null) {
            requireSupportedType(resolveColumn(column, lateral).column());
        }

        return analyzer.projectionResolver.argumentFact(argument, analysis, lateral);
    }

    /**
     * The rejection of one argument that states no type its function source
     * takes, naming the cast to {@code type} that would state one.
     */
    private UnsupportedOperationException untypedArgument(
        Node argument,
        FuncCall function,
        String type,
        Analysis analysis
    ) {
        ScannedQuery scanned = analysis.parsedSql().scanned();

        return new UnsupportedOperationException(
            FUNCTION_SOURCE_ARGUMENT_REJECTION.formatted(
                scanned.writtenGroup(argument),
                scanned.writtenGroup(function),
                analyzer.projectionResolver.castOperand(argument, scanned),
                type
            )
        );
    }

    /**
     * The element columns one {@code unnest} source exposes, one per argument
     * and in the order the call writes them, each named as PostgreSQL names it
     * before a column list renames it.
     */
    private List<org.sqlcj.schema.Column> unnestColumns(
        FuncCall function,
        String name,
        Analysis analysis,
        Scope lateral
    ) {
        List<Node> arguments = function.args();
        List<org.sqlcj.schema.Column> columns = new ArrayList<>();

        for (Node argument : arguments) {
            columns.add(
                unnestColumn(
                    argument,
                    arguments.size() == 1
                        ? name
                        : UNNEST_FUNCTION,
                    function,
                    analysis,
                    lateral
                )
            );
        }

        return List.copyOf(columns);
    }

    /**
     * The element column one argument of an {@code unnest} source expands,
     * which carries that array's element type, its enum type and its
     * blank-padded spelling included, and is always nullable, because an element
     * of the array may be {@code NULL}.
     *
     * <p>A column of a source written before it, a cast, and a typed nested call
     * each state their own type. An argument that states no array at all, an
     * uncast placeholder included, is rejected naming the cast that would state
     * its element type.
     */
    private org.sqlcj.schema.Column unnestColumn(
        Node argument,
        String name,
        FuncCall function,
        Analysis analysis,
        Scope lateral
    ) {
        FunctionCatalogue.Argument element = calledArgument(argument, analysis, lateral);

        if (element.kind() != FunctionCatalogue.Kind.TYPED || !element.type().array()) {
            throw untypedArgument(argument, function, "<type>[]", analysis);
        }

        return new org.sqlcj.schema.Column(
            name,
            element.type().type(),
            true,
            null,
            element.type().enumType(),
            false,
            element.type().blankPadded()
        );
    }

    /**
     * The first function one function source calls, which is the one its
     * rejection names, the first of a {@code ROWS FROM} list included.
     */
    private FuncCall firstFunction(RangeFunction tableFunction) {
        for (Node called : tableFunction.functions()) {
            List<Node> items = called instanceof NodeList list
                ? list.items()
                : List.of(called);

            for (Node item : items) {
                if (item instanceof FuncCall function) {
                    return function;
                }
            }
        }

        throw new UnsupportedOperationException(UNMODELED_FUNCTION_SOURCE_REJECTION.formatted(""));
    }

    /**
     * The name one called function is written under, its qualifier included and
     * its SQL identifier delimiters left out, because the tree reports a name
     * only as the name PostgreSQL stores.
     */
    private String writtenFunctionName(Analysis analysis, FuncCall function) {
        List<String> parts = WrittenNames.parts(
            analysis.parsedSql().scanned(),
            function.location()
        );

        return parts.isEmpty()
            ? analyzer.builtinFunction(function)
            : String.join(".", parts);
    }

    /**
     * The view the schema records under the name one source writes, and
     * {@code null} where it records none, where the schema models a table of
     * that name, which a source resolves first, and where the name is qualified
     * with a schema the group does not model, which keeps the rejection its
     * qualifier states.
     */
    private View recordedView(ScannedQuery scanned, RangeVar table, Schema schema) {
        if (!new SchemaNamespace(schema.namespace()).isModeled(WrittenNames.schema(scanned, table))) {
            return null;
        }

        String name = WrittenNames.relation(scanned, table);

        if (findTable(schema, name).isPresent()) {
            return null;
        }

        return schema.views().stream()
            .filter(view -> view.name().equalsIgnoreCase(name))
            .findFirst()
            .orElse(null);
    }

    /**
     * Resolves a source that names a recorded view into the derived source its
     * own defining query exposes, under the name the query exposes it as: its
     * alias where it writes one and the view's written name otherwise, as a
     * table source is exposed.
     */
    private Source toViewSource(
        ScannedQuery scanned,
        RangeVar table,
        View view,
        Schema schema,
        boolean nullable
    ) {
        return toDerivedSource(
            WrittenNames.exposed(scanned, table),
            sourceSqlName(table),
            analyzedViewColumns(WrittenNames.relation(scanned, table), view, schema),
            nullable
        );
    }

    /**
     * The columns one recorded view exposes, which are the result columns of
     * its own defining query, renamed by its column list and reached by the
     * later statements recorded with the view: every column is nullable where
     * a later {@code DROP NOT NULL} stands, and a column's enum type is named
     * as the later renames leave it.
     *
     * <p>The query is parsed by the one SQL parser and analyzed in an analysis
     * of its own, against the schema recorded with the view, so none of its
     * wildcards and none of its placeholders belongs to the query that names
     * the view and a view over a view resolves the inner view from that inner
     * view's own recorded schema. That schema records no override, so it takes
     * the ones of {@code reading}, the schema the view is read in.
     *
     * <p>Every failure of that analysis — a query the parser cannot read, a
     * query that writes a placeholder, which PostgreSQL does not accept in a
     * view, a column list longer than the query's columns, a recursive view,
     * and every failure of a clause — makes this a view sqlcj cannot analyze,
     * reported with the failure's own text as its reason. A failure that states
     * no text at all is a defect of this analyzer and stays as it is.
     */
    private List<org.sqlcj.schema.Column> analyzedViewColumns(
        String writtenName,
        View view,
        Schema reading
    ) {
        try {
            Map<Map<OverrideTarget, TypeOverride>, List<org.sqlcj.schema.Column>> known = analyzer.viewColumns
                .computeIfAbsent(view, key -> new HashMap<>());
            List<org.sqlcj.schema.Column> columns = known.get(reading.overrides());

            if (columns == null) {
                columns = viewColumns(view, reading);
                known.put(reading.overrides(), columns);
            }

            return columns;
        } catch (RuntimeException e) {
            if (e.getMessage() == null || e.getMessage().isBlank()) {
                throw e;
            }

            throw new UnsupportedOperationException(
                UNANALYZABLE_VIEW_REJECTION.formatted(writtenName, viewKind(view), e.getMessage())
            );
        }
    }

    private List<org.sqlcj.schema.Column> viewColumns(View view, Schema reading) {
        if (view.recursive()) {
            throw new UnsupportedOperationException(RECURSIVE_VIEW_REASON);
        }

        ParsedSql parsedSql = analyzer.sqlParser.parse(view.query());

        if (!parsedSql.placeholders().isEmpty()) {
            throw new UnsupportedOperationException(VIEW_PLACEHOLDER_REASON);
        }

        if (!(parsedSql.statement() instanceof SelectStmt select)) {
            throw new UnsupportedOperationException(QueryAnalyzer.UNSUPPORTED_STATEMENT_REJECTION);
        }

        analyzer.requireNoTableCommand(parsedSql);
        analyzer.requireNoWriteInWith(select, null);

        Schema schema = view.schema().withOverrides(reading.overrides());
        Analysis analysis = new Analysis(
            parsedSql, schema, analyzer.placeholderResolver.toPlaceholders(parsedSql, schema)
        );

        List<org.sqlcj.schema.Column> columns = analyzer.renamedDerivedColumns(
            view.name(),
            view.columnNames(),
            analyzer.analyzeNestedSelect(select, analysis, List.of(), view.columnNames().size(), null)
                .columns()
        );

        return columns.stream()
            .map(
                column -> new org.sqlcj.schema.Column(
                    column.name(),
                    column.type(),
                    column.nullable() || view.columnsNullable(),
                    column.unsupportedType(),
                    renamedEnumType(column.enumType(), view.enumRenames()),
                    column.array(),
                    column.blankPadded(),
                    column.sqlName(),
                    column.domain(),
                    column.override(),
                    column.elementDomain()
                )
            )
            .toList();
    }

    /**
     * The declared name one column's enum type is known by after the renames
     * stated after its view was created, applied in their order, and
     * {@code null} for a column of no enum type. A view's own analysis resolves
     * the type by the name the defining query names it under, which is the name
     * it had there, while every later name is the name the final schema
     * declares the type under.
     */
    private String renamedEnumType(String enumType, List<View.EnumRename> renames) {
        String name = enumType;

        if (name == null) {
            return null;
        }

        for (View.EnumRename rename : renames) {
            if (name.equalsIgnoreCase(rename.oldName())) {
                name = rename.newName();
            }
        }

        return name;
    }

    /** The kind of one recorded view, as PostgreSQL spells it. */
    private String viewKind(View view) {
        return view.materialized()
            ? "materialized view"
            : "view";
    }

    /**
     * Rejects a source that names a name of a recursive {@code WITH} list no
     * source may read there: the clause's own name outside its recursive term,
     * and the name of a clause declared after it. The name shadows the schema
     * table of that name, as a readable clause does, so it is reported with its
     * own diagnostic rather than read as a table.
     */
    private void requireReadableCommonTableExpression(Source commonTableExpression) {
        if (commonTableExpression.unreadable() != null) {
            throw new UnsupportedOperationException(
                commonTableExpression.unreadable().formatted(commonTableExpression.name())
            );
        }
    }

    /**
     * Resolves a subquery source into the derived source its own
     * {@code SELECT} exposes. The body sees the common table expressions in
     * scope and, for a {@code LATERAL} source, the {@code enclosing} level its
     * clause states; a subquery source that is not {@code LATERAL} receives
     * none, so it sees no source of the query around it, as PostgreSQL scopes
     * it.
     *
     * <p>The alias is the only name the subquery's columns can be read through,
     * so it is required, and a column list on it would rename those columns by
     * position, which this subset does not model. A {@code LATERAL} source
     * keeps both rejections, because its body exposes its columns the same way.
     */
    private Source toSubquerySource(
        RangeSubselect subquery,
        Analysis analysis,
        List<Source> commonTableExpressions,
        boolean nullable,
        Scope enclosing
    ) {
        Alias alias = subquery.alias();

        if (alias == null) {
            throw new UnsupportedOperationException(UNALIASED_FROM_SUBQUERY_REJECTION);
        }

        String name = alias.aliasname();

        if (
            subquery.subquery() instanceof SelectStmt body
                && !body.valuesLists().isEmpty()
        ) {
            throw new UnsupportedOperationException(VALUES_SOURCE_REJECTION.formatted(name));
        }

        if (!alias.colnames().isEmpty()) {
            throw new UnsupportedOperationException(
                DERIVED_SOURCE_COLUMN_LIST_REJECTION.formatted(name)
            );
        }

        return toDerivedSource(
            name,
            alias.aliasname(),
            analyzer.analyzeNestedSelect(
                (SelectStmt) subquery.subquery(),
                analysis,
                commonTableExpressions,
                0,
                enclosing
            )
                .columns(),
            nullable
        );
    }

    /**
     * The common table expression in scope one source names, and {@code null}
     * when the source names none. Only an unqualified name can name one, and
     * the innermost declaration of that name, compared ignoring case, is the
     * one the source reads.
     */
    private Source findCommonTableExpression(
        ScannedQuery scanned,
        RangeVar table,
        List<Source> commonTableExpressions
    ) {
        if (table.schemaname() != null && !table.schemaname().isEmpty()) {
            return null;
        }

        String name = WrittenNames.relation(scanned, table);

        for (int index = commonTableExpressions.size() - 1; index >= 0; index--) {
            Source commonTableExpression = commonTableExpressions.get(index);

            if (commonTableExpression.name().equalsIgnoreCase(name)) {
                return commonTableExpression;
            }
        }

        return null;
    }

    /**
     * One derived source — a common table expression or a subquery source —
     * under the name the query exposes it as, whose columns are the result
     * columns of its own {@code SELECT}. A join that null-extends the source
     * makes every one of them nullable, as it does for a table source.
     *
     * <p>{@code sqlName} is the name PostgreSQL stores for the name the source
     * is exposed under, which a wildcard of it writes as its qualifier.
     */
    Source toDerivedSource(
        String name,
        String sqlName,
        List<org.sqlcj.schema.Column> columns,
        boolean nullable
    ) {
        requireDistinctDerivedColumnNames(name, columns);

        return new Source(
            name,
            sqlName,
            new org.sqlcj.schema.Table(name, columns, List.of()),
            true,
            nullable
        );
    }

    /**
     * Requires the columns of a derived source to expose distinct names,
     * compared ignoring case as a column reference resolves them, because a
     * repeated name makes every reference to it ambiguous.
     */
    private void requireDistinctDerivedColumnNames(
        String name,
        List<org.sqlcj.schema.Column> columns
    ) {
        for (int index = 0; index < columns.size(); index++) {
            String columnName = columns.get(index).name();

            boolean repeated = columns.subList(0, index).stream()
                .anyMatch(column -> column.name().equalsIgnoreCase(columnName));

            if (repeated) {
                throw new UnsupportedOperationException(
                    DERIVED_SOURCE_COLUMN_NAME_REJECTION.formatted(name, columnName)
                );
            }
        }
    }

    /**
     * Resolves the sources of one plain {@code SELECT}, which are the sources
     * its {@code FROM} clause states and no source at all where it writes no
     * {@code FROM} item, as PostgreSQL reads one row of the written values
     * there.
     *
     * <p>Such a {@code SELECT} has no source for a bare {@code *} to expand, so
     * a bare {@code *} there is rejected, while {@code qualifier.*} keeps the
     * rejection its unknown qualifier states.
     */
    List<Source> resolvePlainSelectSources(
        SelectStmt plainSelect,
        Analysis analysis,
        List<Source> commonTableExpressions,
        Scope enclosing
    ) {
        if (!plainSelect.fromClause().isEmpty()) {
            return resolveSources(plainSelect, analysis, commonTableExpressions, enclosing);
        }

        for (Node selectItem : plainSelect.targetList()) {
            if (isBareWildcard(selectItem)) {
                throw new UnsupportedOperationException(SOURCELESS_WILDCARD_REJECTION);
            }
        }

        return List.of();
    }

    /**
     * Reports whether one select item writes a bare {@code *}, which names no
     * qualifier at all, as against a {@code qualifier.*}, which keeps the
     * rejection its unknown qualifier states.
     */
    private boolean isBareWildcard(Node selectItem) {
        return selectItem instanceof ResTarget item
            && item.val() instanceof ColumnRef reference
            && reference.fields().size() == 1
            && reference.fields().get(0) instanceof A_Star;
    }

    /**
     * Resolves the ordered query sources of one read: its first {@code FROM}
     * item followed by every comma-separated and every joined source, in the
     * order the query writes them, rejecting an exposed name that repeats in
     * this level.
     *
     * <p>Every caller resolves a {@code SELECT} that writes no {@code FROM}
     * item of its own before this, so the first item here is one the query
     * writes.
     */
    List<Source> resolveSources(
        SelectStmt plainSelect,
        Analysis analysis,
        List<Source> commonTableExpressions,
        Scope enclosing
    ) {
        List<Source> sources = new ArrayList<>();

        resolveJoinGroups(
            sources,
            plainSelect.fromClause(),
            "Only table sources are supported.",
            "Only table join sources are supported.",
            analysis,
            commonTableExpressions,
            enclosing
        );

        return List.copyOf(sources);
    }

    /**
     * Resolves the ordered sources of one write: its target, which its rows
     * belong to, followed by every source its {@code FROM} or {@code USING}
     * clause adds, in the order the query writes them. An exposed name that
     * repeats among them is rejected as it is in a read, the target included.
     *
     * <p>The target is in no join group, so no join condition sees it and no
     * join null-extends it, as PostgreSQL scopes a condition inside
     * {@code FROM} and reads the rows the write updates or deletes.
     */
    List<Source> resolveWriteSources(
        Source target,
        List<Node> addedItems,
        Analysis analysis,
        List<Source> commonTableExpressions
    ) {
        List<Source> sources = new ArrayList<>();

        addSource(sources, target);

        resolveJoinGroups(
            sources,
            addedItems,
            WRITE_SOURCE_REJECTION,
            WRITE_SOURCE_REJECTION,
            analysis,
            commonTableExpressions,
            null
        );

        return List.copyOf(sources);
    }

    /**
     * Resolves the join groups of one {@code FROM} or {@code USING} clause into
     * the ordered sources of its level, which a write has already added its
     * target to.
     *
     * <p>Each item written beside the others — the first {@code FROM} item, a
     * comma-separated item after it, and each {@code USING} source — starts a
     * join group, and each joined source joins the group it is written onto,
     * because PostgreSQL binds a {@code JOIN} more tightly than a comma. A
     * join condition therefore resolves its columns and types its placeholders
     * over its own group up to and including its joined source, and then over
     * the levels enclosing this one, which are none for a query no analyzed
     * query encloses. A {@code CROSS JOIN} and a comma carry no condition at
     * all.
     *
     * <p>A {@code RIGHT} or {@code FULL} join reads the earlier sources of its
     * own group as rows that may be absent, so each of them is replaced by a
     * null-extended source, in the group its later conditions resolve against
     * and in the level's sources alike. The joined source's own nullability is
     * decided where it is resolved.
     *
     * <p>A {@code USING} list and a {@code NATURAL} join merge their join
     * columns into the group's own merged source and carry no condition of
     * their own. Their columns are resolved from the nullability both sides
     * expose before this join null-extends either of them, and the merged
     * source is installed after that null extension, because no join
     * null-extends the columns it merges itself.
     *
     * <p>A {@code LATERAL} source's body reads, as the one level enclosing it,
     * the sources of this clause resolved before it — the earlier join groups
     * and, unless a {@code RIGHT} or {@code FULL} join joins it, the earlier
     * sources of its own group — and then the levels enclosing this one. A
     * write's target is resolved before this clause, so it is in none of them,
     * as PostgreSQL scopes a source of {@code FROM} or {@code USING}.
     *
     * <p>A parenthesized join group that opens this clause is read as the same
     * joins unparenthesized; see
     * {@link #unparenthesizedJoins(List, List)}.
     */
    private void resolveJoinGroups(
        List<Source> sources,
        List<Node> clauseItems,
        String groupItemRejection,
        String joinedItemRejection,
        Analysis analysis,
        List<Source> commonTableExpressions,
        Scope enclosing
    ) {
        int firstGroupIndex = sources.size();

        for (Node clauseItem : clauseItems) {
            List<JoinExpr> joins = new ArrayList<>();
            Node groupItem = leftSpine(clauseItem, joins);
            List<Source> group = new ArrayList<>();

            addGroupSource(
                sources,
                group,
                resolveSource(
                    groupItem,
                    groupItemRejection,
                    analysis,
                    commonTableExpressions,
                    false,
                    lateralScope(
                        analysis.parsedSql().scanned(),
                        sources,
                        firstGroupIndex,
                        sources.size(),
                        commonTableExpressions,
                        enclosing
                    )
                )
            );

            for (JoinExpr join : joins) {
                Source joined = requireSupportedJoin(
                    join,
                    joinedItemRejection,
                    analysis,
                    commonTableExpressions,
                    lateralScope(
                        analysis.parsedSql().scanned(),
                        sources,
                        firstGroupIndex,
                        isRight(join) || isFull(join)
                            ? sources.indexOf(group.get(0))
                            : sources.size(),
                        commonTableExpressions,
                        enclosing
                    )
                );

                addSource(sources, joined);
                group.add(joined);

                List<JoinColumn> joinColumns = resolveJoinColumns(
                    join,
                    group,
                    joined,
                    analysis.schema()
                );

                nullExtendEarlierGroupSources(join, sources, group);

                mergeJoinColumns(joinColumns, sources, group, joined);

                if (isCross(join) || mergesJoinColumns(join)) {
                    continue;
                }

                Node condition = requireJoinCondition(join);
                Scope scope = new Scope(
                    analysis.parsedSql().scanned(),
                    List.copyOf(group),
                    commonTableExpressions,
                    enclosing
                );

                resolveJoinConditionColumns(condition, scope);
                analyzer.placeholderResolver.resolveParameters(condition, scope, analysis);
            }
        }
    }

    /**
     * The source one {@code FROM} item opens its join group with, collecting the
     * joins written onto that group into {@code joins} in the order the query
     * writes them.
     *
     * <p>A join is left-associative, so PostgreSQL states {@code a JOIN b JOIN c}
     * and {@code (a JOIN b) JOIN c} as the same left-leaning tree, and following
     * that tree's left side reports the same sources in the same order.
     *
     * <p>A join written as the right side of another join — the nested
     * {@code a JOIN (b JOIN c ON ...) ON ...} form, which PostgreSQL also reads
     * the doubled {@code JOIN ... JOIN ... ON ... ON ...} spelling as — is no
     * source of this group, so it is left to the rejection a source outside the
     * subset states.
     *
     * <p>A join group that writes an alias exposes its own name for its columns,
     * which this subset does not model, so it is left to that same rejection
     * rather than flattened.
     */
    private Node leftSpine(Node clauseItem, List<JoinExpr> joins) {
        Node groupItem = clauseItem;

        while (groupItem instanceof JoinExpr join && join.alias() == null) {
            joins.add(0, join);
            groupItem = join.larg();
        }

        return groupItem;
    }

    /**
     * The level a {@code LATERAL} source written at one position reads as the
     * one enclosing it: the sources of this clause from {@code firstGroupIndex},
     * which is where this clause's own first group starts, up to {@code end},
     * which is where the source itself is written, and then the levels
     * enclosing this one. The sources are copied, because the level is a
     * snapshot of what the body can see rather than the list this clause goes
     * on resolving.
     */
    private Scope lateralScope(
        ScannedQuery scanned,
        List<Source> sources,
        int firstGroupIndex,
        int end,
        List<Source> commonTableExpressions,
        Scope enclosing
    ) {
        return new Scope(
            scanned,
            List.copyOf(sources.subList(firstGroupIndex, end)),
            commonTableExpressions,
            enclosing
        );
    }

    /**
     * Adds one source written beside the others, which starts a join group of
     * its own.
     */
    private void addGroupSource(List<Source> sources, List<Source> group, Source source) {
        addSource(sources, source);

        group.clear();
        group.add(source);
    }

    /**
     * Replaces the sources a {@code RIGHT} or {@code FULL} join null-extends —
     * the sources of its own group written before it — by null-extended
     * sources, so that every column read from them is nullable. Every other
     * join leaves its group as it is.
     */
    private void nullExtendEarlierGroupSources(
        JoinExpr join,
        List<Source> sources,
        List<Source> group
    ) {
        if (!isRight(join) && !isFull(join)) {
            return;
        }

        for (int index = 0; index < group.size() - 1; index++) {
            Source nullExtended = group.get(index).nullExtended();

            sources.set(sources.indexOf(group.get(index)), nullExtended);
            group.set(index, nullExtended);
        }
    }

    /**
     * Reports whether one join merges its join columns, which a {@code USING}
     * list and a {@code NATURAL} join do and every other join does not, so
     * neither of them carries an {@code ON} condition. A {@code NATURAL} join of
     * no common column merges none and joins its sources as a cross join does.
     *
     * <p>PostgreSQL states {@code NATURAL JOIN} and {@code NATURAL INNER JOIN}
     * identically, so both merge their join columns.
     */
    private boolean mergesJoinColumns(JoinExpr join) {
        return join.isNatural() || !join.usingClause().isEmpty();
    }

    /** Reports whether one join reads its left side as rows that may be absent. */
    private boolean isLeft(JoinExpr join) {
        return join.jointype() == JoinType.JOIN_LEFT;
    }

    /** Reports whether one join reads its right side as rows that may be absent. */
    private boolean isRight(JoinExpr join) {
        return join.jointype() == JoinType.JOIN_RIGHT;
    }

    /** Reports whether one join reads both sides as rows that may be absent. */
    private boolean isFull(JoinExpr join) {
        return join.jointype() == JoinType.JOIN_FULL;
    }

    /**
     * Reports whether one join is a {@code CROSS JOIN}, which PostgreSQL states
     * as an inner join that writes no condition, no {@code USING} list, and no
     * {@code NATURAL} keyword.
     */
    private boolean isCross(JoinExpr join) {
        return join.jointype() == JoinType.JOIN_INNER
            && join.quals() == null
            && join.usingClause().isEmpty()
            && !join.isNatural();
    }

    /**
     * Resolves the columns one join merges, in the order PostgreSQL exposes
     * them: a {@code USING} list names them in its own order, and a
     * {@code NATURAL} join takes the names its two sides share, in the left
     * side's order. Every join that merges none reports an empty list.
     *
     * <p>The left side of the join is the group's output before it: the merged
     * columns of its latest merge first, then the columns no earlier join
     * merged away from each member, in group order. A name that side exposes
     * more than once names no single column to merge and is rejected, as
     * PostgreSQL rejects it, and a {@code USING} name either side does not
     * expose is rejected naming the side that lacks it.
     */
    private List<JoinColumn> resolveJoinColumns(
        JoinExpr join,
        List<Source> group,
        Source joined,
        Schema schema
    ) {
        if (!mergesJoinColumns(join)) {
            return List.of();
        }

        List<ResolvedColumn> leftSide = leftJoinSide(group);
        List<JoinColumn> joinColumns = new ArrayList<>();

        for (String name : joinColumnNames(join, leftSide, joined)) {
            joinColumns.add(resolveJoinColumn(join, name, leftSide, joined, schema));
        }

        return List.copyOf(joinColumns);
    }

    /**
     * The columns the left side of the group's latest join exposes, each with
     * the source it is read through, which decides its effective nullability:
     * the group's merged columns first, then the columns each member still
     * exposes, in group order. The joined source itself, which the group
     * already holds as its last source, is the right side and none of them.
     */
    private List<ResolvedColumn> leftJoinSide(List<Source> group) {
        List<Source> leftSources = group.subList(0, group.size() - 1);

        List<ResolvedColumn> leftSide = new ArrayList<>();

        mergedGroupSource(leftSources)
            .ifPresent(
                merged -> merged.table().columns()
                    .forEach(column -> leftSide.add(new ResolvedColumn(merged, column)))
            );

        for (Source source : leftSources) {
            if (source.merged()) {
                continue;
            }

            exposedColumns(source)
                .forEach(column -> leftSide.add(new ResolvedColumn(source, column)));
        }

        return List.copyOf(leftSide);
    }

    /** The merged source of one join group, which merges no column without. */
    private Optional<Source> mergedGroupSource(List<Source> group) {
        return group.stream()
            .filter(Source::merged)
            .findFirst();
    }

    /**
     * The columns one source exposes under its own name, which are the columns
     * of its table that no join of its group merged away.
     */
    List<org.sqlcj.schema.Column> exposedColumns(Source source) {
        return source.table().columns().stream()
            .filter(column -> !source.mergesAway(column.name()))
            .toList();
    }

    /**
     * The names one join merges, which a {@code USING} list writes itself and
     * a {@code NATURAL} join takes from the names its left side and its joined
     * source share, in the left side's order and once each.
     */
    private List<String> joinColumnNames(
        JoinExpr join,
        List<ResolvedColumn> leftSide,
        Source joined
    ) {
        if (!join.usingClause().isEmpty()) {
            return join.usingClause().stream()
                .filter(StringValue.class::isInstance)
                .map(name -> ((StringValue) name).sval())
                .toList();
        }

        List<String> names = new ArrayList<>();

        for (ResolvedColumn left : leftSide) {
            String name = left.column().name();

            boolean common = lookupColumn(joined.table(), name).isPresent()
                && names.stream().noneMatch(listed -> listed.equalsIgnoreCase(name));

            if (common) {
                names.add(name);
            }
        }

        return List.copyOf(names);
    }

    /**
     * Resolves one join column into the merged column it exposes and the
     * member it is merged away from, which is none for a column the group's
     * merged source already holds.
     */
    private JoinColumn resolveJoinColumn(
        JoinExpr join,
        String name,
        List<ResolvedColumn> leftSide,
        Source joined,
        Schema schema
    ) {
        List<ResolvedColumn> matches = leftSide.stream()
            .filter(left -> left.column().name().equalsIgnoreCase(name))
            .toList();

        if (matches.size() > 1) {
            throw new UnsupportedOperationException(
                REPEATED_JOIN_COLUMN_REJECTION.formatted(name, "left")
            );
        }

        if (matches.isEmpty()) {
            throw new UnsupportedOperationException(
                USING_LEFT_COLUMN_REJECTION.formatted(name)
            );
        }

        ResolvedColumn left = matches.get(0);

        org.sqlcj.schema.Column right = lookupColumn(joined.table(), name)
            .orElseThrow(
                () -> new UnsupportedOperationException(
                    USING_RIGHT_COLUMN_REJECTION.formatted(name)
                )
            );

        return new JoinColumn(
            mergedColumn(join, left, right, schema),
            left.source().merged()
                ? null
                : left.source().name()
        );
    }

    /**
     * The merged column of one join column, which is named as the left side
     * declares it, typed as the set operation rules resolve both sides, and
     * nullable by the join kind. It has an override of its own only where both
     * sides have the same one.
     *
     * <p>A pair those rules resolve to no single type is rejected, because a
     * merged column takes no cast, so the condition belongs in an {@code ON}
     * clause instead. A column whose type the schema left unmapped is reported
     * as that unsupported type, which the diagnostic would otherwise have to
     * spell.
     */
    private org.sqlcj.schema.Column mergedColumn(
        JoinExpr join,
        ResolvedColumn left,
        org.sqlcj.schema.Column right,
        Schema schema
    ) {
        org.sqlcj.schema.Column leftColumn = left.column();
        org.sqlcj.schema.Column resolved = analyzer.setOperationResolver.resolveCommonColumnType(leftColumn, right);

        if (resolved == null) {
            requireSupportedType(leftColumn);
            requireSupportedType(right);

            throw new UnsupportedOperationException(
                JOIN_COLUMN_TYPE_REJECTION.formatted(
                    leftColumn.name(),
                    analyzer.setOperationResolver.sqlType(leftColumn),
                    analyzer.setOperationResolver.sqlType(right)
                )
            );
        }

        return new org.sqlcj.schema.Column(
            leftColumn.name(),
            resolved.type(),
            mergedNullability(
                join,
                leftColumn.nullable() || left.source().nullable(),
                right.nullable()
            ),
            null,
            resolved.enumType(),
            resolved.array(),
            resolved.blankPadded(),
            leftColumn.sqlName(),
            null,
            schema.commonOverride(leftColumn, right),
            leftColumn.elementDomain()
        );
    }

    /**
     * The nullability of one merged column, from the nullability both sides
     * expose before this join null-extends either of them: an inner join reads
     * the pair's equal values, so its merged column is nullable only when both
     * sides are, while a left join reads the left column and a right join the
     * right column, which is the value PostgreSQL exposes. A full join reads the
     * column of the one side for a row without a match, so its merged column is
     * nullable when either side is.
     */
    private boolean mergedNullability(JoinExpr join, boolean leftNullable, boolean rightNullable) {
        if (isLeft(join)) {
            return leftNullable;
        }

        if (isRight(join)) {
            return rightNullable;
        }

        return join.jointype() == JoinType.JOIN_FULL
            ? leftNullable || rightNullable
            : leftNullable && rightNullable;
    }

    /**
     * Merges the columns one join merges into its group: the group's merged
     * source becomes the columns this join merges followed by the columns its
     * latest merge exposed and this join does not merge again, and every
     * source a name is merged away from records that name.
     *
     * <p>An unqualified reference and a bare {@code *} therefore read the
     * merged column alone, while a qualified reference, a {@code source.*},
     * and a later condition still read each source's own column. The merged
     * source stands right after its group's first source, where a bare
     * {@code *} expands the group's columns, and is replaced in place by every
     * later merge, so it is never the first source of its level.
     *
     * <p>A join that merges no column joins one more member into its group
     * all the same, so the group's merged source records that member too,
     * which keeps a bare {@code *} listing the group's columns flat.
     */
    private void mergeJoinColumns(
        List<JoinColumn> joinColumns,
        List<Source> sources,
        List<Source> group,
        Source joined
    ) {
        if (joinColumns.isEmpty()) {
            recordGroupMember(sources, group, joined);

            return;
        }

        List<org.sqlcj.schema.Column> columns = new ArrayList<>(
            joinColumns.stream()
                .map(JoinColumn::column)
                .toList()
        );

        Optional<Source> previous = mergedGroupSource(group);

        previous.ifPresent(merged -> columns.addAll(carriedMergedColumns(merged, joinColumns)));

        Source merged = Source.merged(List.copyOf(columns), groupSourceNames(group));

        if (previous.isPresent()) {
            replaceGroupSource(sources, group, previous.get(), merged);
        } else {
            sources.add(sources.indexOf(group.get(0)) + 1, merged);
            group.add(1, merged);
        }

        mergeAwayJoinColumns(joinColumns, sources, group, joined);
    }

    /**
     * Records one more member in the merged source of the group a join that
     * merges no column — an {@code ON} join, a cross join, and a
     * {@code NATURAL} join of no common column — adds a source to, so that a
     * bare {@code *} lists that member's columns flat after the group's
     * merged columns instead of embedding its row. A group that merges no
     * column at all holds no merged source and keeps its members as they are
     * written.
     */
    private void recordGroupMember(List<Source> sources, List<Source> group, Source joined) {
        mergedGroupSource(group)
            .ifPresent(
                merged -> replaceGroupSource(
                    sources,
                    group,
                    merged,
                    merged.grouping(joined.name())
                )
            );
    }

    /**
     * The merged columns of one group's latest merge that one more join does
     * not merge again, which stay in its merged source after the columns the
     * later join merges. A {@code RIGHT} or {@code FULL} join null-extends the
     * merged source it carries them over from, so each of them carries that
     * nullability too.
     */
    private List<org.sqlcj.schema.Column> carriedMergedColumns(
        Source merged,
        List<JoinColumn> joinColumns
    ) {
        List<org.sqlcj.schema.Column> carried = merged.table().columns().stream()
            .filter(
                column -> joinColumns.stream()
                    .noneMatch(joinColumn -> joinColumn.name().equalsIgnoreCase(column.name()))
            )
            .toList();

        return resolveColumns(carried, merged.nullable());
    }

    /** The exposed names of one group's sources, in the order it joins them. */
    private List<String> groupSourceNames(List<Source> group) {
        return group.stream()
            .filter(source -> !source.merged())
            .map(Source::name)
            .toList();
    }

    /**
     * Records the names one join merged away from each source it merged them
     * from: the member the left column was read through, which is none for a
     * column the group's merged source already held, and the joined source.
     */
    private void mergeAwayJoinColumns(
        List<JoinColumn> joinColumns,
        List<Source> sources,
        List<Source> group,
        Source joined
    ) {
        Map<String, List<String>> mergedAway = new LinkedHashMap<>();

        for (JoinColumn joinColumn : joinColumns) {
            if (joinColumn.leftSource() != null) {
                mergedAway
                    .computeIfAbsent(joinColumn.leftSource(), name -> new ArrayList<>())
                    .add(joinColumn.name());
            }

            mergedAway
                .computeIfAbsent(joined.name(), name -> new ArrayList<>())
                .add(joinColumn.name());
        }

        mergedAway.forEach(
            (name, names) -> {
                Source source = findSource(group, name);

                replaceGroupSource(sources, group, source, source.merging(names));
            }
        );
    }

    /**
     * Replaces one source of a join group, in the group its later conditions
     * resolve against and in the level's sources alike, as null extension
     * replaces the sources it reads as rows that may be absent.
     */
    private void replaceGroupSource(
        List<Source> sources,
        List<Source> group,
        Source source,
        Source replacement
    ) {
        sources.set(sources.indexOf(source), replacement);
        group.set(group.indexOf(source), replacement);
    }

    private void addSource(List<Source> sources, Source source) {
        boolean duplicate = sources.stream()
            .filter(existing -> !existing.merged())
            .anyMatch(existing -> existing.name().equalsIgnoreCase(source.name()));

        if (duplicate) {
            throw duplicateSource(source.name());
        }

        sources.add(source);
    }

    /**
     * A write's target, which always contributes a row of its own. sqlcj reads
     * a view as a source but writes through none, so a target that names a
     * recorded view, and no modeled table, is rejected here, where every write
     * resolves its target.
     */
    Source toSource(ScannedQuery scanned, RangeVar table, Schema schema) {
        View view = recordedView(scanned, table, schema);

        if (view != null) {
            throw new UnsupportedOperationException(
                VIEW_WRITE_REJECTION.formatted(
                    WrittenNames.relation(scanned, table),
                    viewKind(view)
                )
            );
        }

        return toSource(scanned, table, schema, false);
    }

    private Source toSource(
        ScannedQuery scanned,
        RangeVar table,
        Schema schema,
        boolean nullable
    ) {
        return new Source(
            WrittenNames.exposed(scanned, table),
            sourceSqlName(table),
            findSourceTable(scanned, table, schema),
            false,
            nullable
        );
    }

    /**
     * The name PostgreSQL stores for the name one {@code FROM} item exposes,
     * which is its alias where it writes one and its own name otherwise, and
     * which PostgreSQL's tree already reports stored. The qualifier reaches only
     * the source itself, so a schema qualifier the item writes is no part of it.
     */
    private String sourceSqlName(RangeVar table) {
        return table.alias() == null
            ? table.relname()
            : table.alias().aliasname();
    }

    /**
     * The modeled table one query source names. A query group models one
     * namespace, so an unqualified name and a name qualified with the modeled
     * schema are the same table, and a name qualified with any other schema
     * names a table the group models nowhere, which is reported from the
     * qualifier alone before any lookup.
     *
     * <p>A source that names a recorded view is resolved as that view before
     * this lookup, and a write's target that names one is rejected before it,
     * so a name that reaches here and names no modeled table names nothing the
     * schema holds at all.
     */
    private org.sqlcj.schema.Table findSourceTable(
        ScannedQuery scanned,
        RangeVar table,
        Schema schema
    ) {
        SchemaNamespace namespace = new SchemaNamespace(schema.namespace());
        String declaredSchema = WrittenNames.schema(scanned, table);
        String tableName = WrittenNames.relation(scanned, table);

        if (!namespace.isModeled(declaredSchema)) {
            throw new IllegalArgumentException(
                OTHER_SCHEMA_SOURCE_REJECTION.formatted(
                    declaredSchema + "." + tableName,
                    declaredSchema,
                    namespace.name(),
                    declaredSchema
                )
            );
        }

        return findTable(schema, tableName)
            .orElseThrow(() -> tableNotFound(tableName, tableNames(schema)));
    }

    /**
     * The failure of a source that names no modeled table, which suggests the
     * closest of the names a source may have there.
     */
    static IllegalArgumentException tableNotFound(String tableName, List<String> candidates) {
        return new IllegalArgumentException(
            "Table not found in schema: " + tableName + suggestion(tableName, candidates)
        );
    }

    /** The failure of a source whose exposed name another source of its level has. */
    static IllegalArgumentException duplicateSource(String name) {
        return new IllegalArgumentException("Duplicate source name in query: " + name);
    }

    /**
     * Resolves the source one join joins.
     *
     * <p>PostgreSQL's grammar states only the inner, left, right, and full join
     * kinds this subset supports, and rejects a {@code CROSS JOIN} that carries
     * a condition or a {@code USING} list and a {@code NATURAL} join that
     * carries either, so no kind reaches here that this subset excludes.
     *
     * <p>A {@code LEFT} or {@code FULL} join reads its own joined source as a row
     * that may be absent, so that source is resolved as null-extended, and a
     * {@code LATERAL} joined source reads the {@code lateral} level its clause
     * states.
     */
    private Source requireSupportedJoin(
        JoinExpr join,
        String unsupportedSourceRejection,
        Analysis analysis,
        List<Source> commonTableExpressions,
        Scope lateral
    ) {
        return resolveSource(
            join.rarg(),
            unsupportedSourceRejection,
            analysis,
            commonTableExpressions,
            isLeft(join) || isFull(join),
            lateral
        );
    }

    /**
     * The single {@code ON} condition of one join, which may be any boolean
     * expression. PostgreSQL's grammar requires a condition of every join this
     * subset reads one for, so a join that reaches here without one states a
     * shape no rule above classified.
     */
    private Node requireJoinCondition(JoinExpr join) {
        if (join.quals() == null) {
            throw new UnsupportedOperationException(
                "A join requires one ON condition."
            );
        }

        return join.quals();
    }

    /**
     * Resolves every column reference an {@code ON} condition makes against the
     * sources of its own join group up to and including its own joined source,
     * as PostgreSQL scopes a join condition, so a reference to a later source
     * or to another group of the same level is an unknown qualifier, and then
     * against each enclosing level. A nested {@code SELECT} is not analyzed
     * here, so a subquery of the condition is analyzed by the predicate rules
     * alone.
     *
     * <p>A wildcard reference, such as the {@code x.*} of {@code count(x.*)},
     * names no column of its own, so the walk leaves it to the rules of the call
     * that writes it.
     */
    private void resolveJoinConditionColumns(Node condition, Scope scope) {
        if (condition instanceof SubLink) {
            return;
        }

        if (condition instanceof ColumnRef reference && directColumn(reference) != null) {
            if (readsSystemColumn(reference, scope)) {
                throw new UnsupportedOperationException(
                    SYSTEM_JOIN_COLUMN_REJECTION.formatted(shown(reference, scope))
                );
            }

            resolveColumn(reference, scope);

            return;
        }

        for (Node child : NodeWalk.children(condition)) {
            resolveJoinConditionColumns(child, scope);
        }
    }

    /**
     * Reports the column one expression reads directly, and {@code null} when
     * the expression reads none. A reference written with a subscript or a
     * slice, such as {@code labels[1]} or {@code labels[1:2]}, is an indirection
     * of the reference rather than the reference itself, so it reads one element
     * or one range of the column's array value, states neither the type nor the
     * name of the column it reads, and is left to the rules of any other
     * expression. A wildcard reference names no column either.
     */
    ColumnRef directColumn(Node expression) {
        if (!(expression instanceof ColumnRef reference)) {
            return null;
        }

        List<Node> fields = reference.fields();

        return fields.isEmpty() || fields.get(fields.size() - 1) instanceof A_Star
            ? null
            : reference;
    }

    /**
     * Resolves one column reference against the levels in scope, innermost
     * first, as PostgreSQL resolves a reference inside a subquery.
     *
     * <p>A qualified reference resolves through the innermost source of that
     * exposed name. An unqualified reference resolves in the innermost level
     * that has the column and is ambiguous only within that level, so the same
     * column name in an enclosing level never makes a reference ambiguous. A
     * reference no level has names every visible source, from the innermost
     * level outward, and suggests the column of them closest to the written
     * name.
     *
     * <p>A name a join merged away from its source is exposed by the merged
     * source of that source's group alone, so an unqualified reference to it
     * reads the merged column and a qualified one still reads the source's own
     * column. The merged source exposes no name of its own, so no qualifier
     * reaches it, and an ambiguity it takes part in names it by its group's
     * joined sources.
     */
    ResolvedColumn resolveColumn(ColumnRef column, Scope scope) {
        String columnName = columnName(column, scope);
        String qualifier = qualifier(column, scope);

        if (qualifier != null) {
            Source source = findSource(scope, qualifier);

            if (readsSystemColumn(column, scope)) {
                throw systemColumn(column, scope);
            }

            return new ResolvedColumn(source, findColumn(source.table(), columnName));
        }

        for (Scope level = scope; level != null; level = level.enclosing()) {
            List<Source> matches = level.sources().stream()
                .filter(source -> exposes(source, columnName))
                .toList();

            if (matches.size() > 1) {
                throw ambiguousColumn(columnName, sourceNames(matches));
            }

            if (!matches.isEmpty()) {
                Source source = matches.get(0);

                return new ResolvedColumn(source, findColumn(source.table(), columnName));
            }
        }

        if (readsSystemColumn(column, scope)) {
            throw systemColumn(column, scope);
        }

        Source row = lookupSource(scope, columnName).orElse(null);

        if (row != null && row.table() != null) {
            throw wholeRow(column, row, scope);
        }

        List<Source> visible = scope.visibleSources();

        throw columnNotFound(columnName, sourceNames(visible), columnNames(visible));
    }

    /**
     * Whether a reference reads one of PostgreSQL's system columns, which every
     * table has. A derived source has none, so its own columns alone answer a
     * qualified reference.
     */
    private boolean readsSystemColumn(ColumnRef column, Scope scope) {
        String qualifier = qualifier(column, scope);

        return NameChecker.SYSTEM_COLUMNS.contains(StoredName.of(columnName(column, scope)))
            && lookupColumn(column, scope).isEmpty()
            && (qualifier == null
                || lookupSource(scope, qualifier).filter(source -> !source.derived()).isPresent());
    }

    /** The failure of a reference that needs the type of a system column. */
    private IllegalArgumentException systemColumn(ColumnRef column, Scope scope) {
        return new IllegalArgumentException(
            """
                '%1$s' is a system column of PostgreSQL, whose type sqlcj does not know; \
                write it with a cast, such as %1$s::text, and give it an alias in a SELECT list"""
                .formatted(shown(column, scope))
        );
    }

    /**
     * The failure of a reference that names a source and so reads its whole row,
     * which a source of one column is mostly named for that column's value.
     *
     * <p>{@code count(u)} counts every row of the source, so the message names a
     * column that counts the same, which is one that is never null. Where the
     * source has none, it names {@code count(*)} too, unless an outer join adds
     * rows the source does not have.
     */
    private IllegalArgumentException wholeRow(ColumnRef reference, Source source, Scope scope) {
        List<org.sqlcj.schema.Column> columns = source.table().columns();
        String row = shown(reference, scope);
        String remedy = columns.stream()
            .filter(column -> column.type() != null)
            .min(Comparator.comparing(org.sqlcj.schema.Column::nullable))
            .map(column -> {
                String name = row + "." + shown(column.name(), column.sqlName());
                String written = columns.size() == 1
                    ? "write its column " + name
                    : "write one of its columns, such as " + name;

                return column.nullable() && !source.nullable()
                    ? written + ", or count(*) to count its rows"
                    : written;
            })
            .orElse("name a column of it with a cast");

        return new IllegalArgumentException(
            "'%s' names a source and not a column; %s".formatted(row, remedy)
        );
    }

    /** One reference as the query can write it again, delimited where it must be. */
    String shown(ColumnRef reference, Scope scope) {
        List<String> stored = reference.fields().stream()
            .filter(StringValue.class::isInstance)
            .map(field -> ((StringValue) field).sval())
            .toList();
        String column = shown(columnName(reference, scope), stored.get(stored.size() - 1));
        String qualifier = qualifier(reference, scope);

        return qualifier == null
            ? column
            : shown(qualifier, stored.get(stored.size() - 2)) + "." + column;
    }

    private String shown(String written, String stored) {
        return NameChecker.shown(new NameScope.Name(written, stored), analyzer.sqlParser);
    }

    /** The failure of an unqualified reference that several sources answer. */
    static IllegalArgumentException ambiguousColumn(String columnName, List<String> sources) {
        return new IllegalArgumentException(
            "Ambiguous column reference '%s' in sources: %s"
                .formatted(columnName, String.join(", ", sources))
        );
    }

    /**
     * The failure of an unqualified reference no source in scope answers, which
     * names the sources searched, where there are any, and the closest of the
     * columns in reach.
     */
    static IllegalArgumentException columnNotFound(
        String columnName,
        List<String> sources,
        List<String> candidates
    ) {
        return new IllegalArgumentException(
            "Column not found%s: %s%s".formatted(
                sources.isEmpty()
                    ? ""
                    : " in sources " + String.join(", ", sources),
                columnName,
                suggestion(columnName, candidates)
            )
        );
    }

    /** The failure of a column that the one table or source it is read from has not. */
    static IllegalArgumentException columnNotFoundInTable(
        String columnName,
        String tableName,
        List<String> candidates
    ) {
        return new IllegalArgumentException(
            "Column not found in table "
                + tableName
                + ": "
                + columnName
                + suggestion(columnName, candidates)
        );
    }

    /**
     * Resolves one column reference as {@link #resolveColumn} does, and reports
     * no column instead of a diagnostic wherever that resolution fails: an
     * unknown qualifier, a column the qualified source does not have, an
     * ambiguous reference, and a reference no level has alike. It is read where
     * a reference states a fact of its own, such as the nullness of a cast
     * operand, which leaves a reference it cannot resolve to the database.
     */
    Optional<ResolvedColumn> lookupColumn(
        ColumnRef column,
        Scope scope
    ) {
        String columnName = columnName(column, scope);
        String qualifier = qualifier(column, scope);

        if (qualifier != null) {
            return lookupSource(scope, qualifier)
                .flatMap(source -> resolvedColumn(source, columnName));
        }

        for (Scope level = scope; level != null; level = level.enclosing()) {
            List<Source> matches = level.sources().stream()
                .filter(source -> exposes(source, columnName))
                .toList();

            if (matches.size() > 1) {
                return Optional.empty();
            }

            if (!matches.isEmpty()) {
                return resolvedColumn(matches.get(0), columnName);
            }
        }

        return Optional.empty();
    }

    /** One named column of one source, and none where the source has none. */
    private Optional<ResolvedColumn> resolvedColumn(Source source, String columnName) {
        return lookupColumn(source.table(), columnName)
            .map(column -> new ResolvedColumn(source, column));
    }

    /**
     * The name one column reference reads, as the query writes it, which the
     * tree reports only as the name PostgreSQL stores.
     */
    String columnName(ColumnRef column, Scope scope) {
        return WrittenNames.column(scope.scanned(), column);
    }

    /**
     * The source qualifier one column reference writes, as the query writes it,
     * and {@code null} for an unqualified reference.
     */
    String qualifier(ColumnRef column, Scope scope) {
        return WrittenNames.qualifier(scope.scanned(), column);
    }

    Source findSource(List<Source> sources, String name) {
        return lookupSource(sources, name)
            .orElseThrow(
                () -> unknownSourceQualifier(
                    name,
                    sourceNames(sources.stream().filter(source -> !source.merged()).toList())
                )
            );
    }

    /**
     * The innermost source of one exposed name, which is the source a qualified
     * reference reads: a source of the level the reference stands in before one
     * of an enclosing level.
     */
    Source findSource(Scope scope, String name) {
        return lookupSource(scope, name)
            .orElseThrow(() -> unknownSourceQualifier(name, sourceNames(scope.visibleSources())));
    }

    /**
     * The innermost source of one exposed name, and none where no level in
     * scope exposes it.
     */
    Optional<Source> lookupSource(Scope scope, String name) {
        for (Scope level = scope; level != null; level = level.enclosing()) {
            Optional<Source> source = lookupSource(level.sources(), name);

            if (source.isPresent()) {
                return source;
            }
        }

        return Optional.empty();
    }

    /**
     * The first source of one list that exposes the given name. A join group's
     * merged source exposes no name of its own, because its merged columns
     * belong to no one of its sources, so no qualifier resolves to it.
     */
    Optional<Source> lookupSource(List<Source> sources, String name) {
        return sources.stream()
            .filter(source -> !source.merged())
            .filter(source -> source.name().equalsIgnoreCase(name))
            .findFirst();
    }

    /**
     * Reports whether one source exposes the given column name to an
     * unqualified reference, which a name a join merged away from it is read
     * through its group's merged source instead of.
     */
    boolean exposes(Source source, String columnName) {
        return !source.mergesAway(columnName)
            && lookupColumn(source.table(), columnName).isPresent();
    }

    /**
     * The failure of a qualifier no source in scope exposes, which names the
     * sources in scope, where there are any, and the closest of them.
     */
    static IllegalArgumentException unknownSourceQualifier(String name, List<String> sources) {
        return new IllegalArgumentException(
            "Unknown source qualifier in query: "
                + name
                + (sources.isEmpty()
                    ? ""
                    : "; the sources are " + String.join(", ", sources))
                + suggestion(name, sources)
        );
    }

    private List<String> sourceNames(List<Source> sources) {
        return sources.stream()
            .map(Source::name)
            .toList();
    }

    /**
     * The sentence a diagnostic that names an unknown table or column appends
     * when one of the names in reach is close enough to the written one, and
     * the empty text when none is.
     *
     * <p>A closest name spelled as the written one is was written in
     * delimiters, so it is suggested as PostgreSQL stores it.
     */
    private static String suggestion(String written, List<String> candidates) {
        return Suggestions.closest(written, candidates)
            .map(
                closest -> closest.equals(written)
                    ? StoredName.of(closest)
                    : closest
            )
            .map(closest -> ". Did you mean '" + closest + "'?")
            .orElse("");
    }

    /** The modeled tables of the schema, in declaration order. */
    private List<String> tableNames(Schema schema) {
        return schema.tables().stream()
            .map(org.sqlcj.schema.Table::name)
            .toList();
    }

    /** The columns of one table, in column order. */
    private List<String> columnNames(org.sqlcj.schema.Table table) {
        return table.columns().stream()
            .map(org.sqlcj.schema.Column::name)
            .toList();
    }

    /**
     * The columns of the given sources, in their order, each source's in column
     * order. A source no column may be read through contributes none.
     */
    private List<String> columnNames(List<Source> sources) {
        return sources.stream()
            .filter(source -> source.table() != null)
            .flatMap(source -> columnNames(source.table()).stream())
            .toList();
    }

    /** The modeled table of one name, which names are matched case-insensitively. */
    private Optional<org.sqlcj.schema.Table> findTable(Schema schema, String tableName) {
        return schema.tables().stream()
            .filter(table -> table.name().equalsIgnoreCase(tableName))
            .findFirst();
    }

    /**
     * The columns one source exposes in its own order, each nullable when the
     * source is null-extended, which is the expansion of a wildcard over that
     * source.
     */
    List<org.sqlcj.schema.Column> resolveAllColumns(Source source) {
        return resolveSourceColumns(source, source.nullable());
    }

    /**
     * The columns of one source's table in schema order, each with the
     * nullability the schema declares, which are the columns of the row record
     * a wildcard of that source embeds. A null-extended row is absent or complete
     * as a whole, and the component holding it carries that, so the row's own
     * columns keep their declaration and one table's row record stays the same
     * record in every query that embeds or returns it.
     */
    List<org.sqlcj.schema.Column> resolveRowColumns(Source source) {
        return resolveSourceColumns(source, false);
    }

    /**
     * The columns of one source's table in schema order, each nullable when the
     * schema declares it so or when {@code nullableSource} forces it.
     */
    private List<org.sqlcj.schema.Column> resolveSourceColumns(
        Source source,
        boolean nullableSource
    ) {
        return resolveWildcardColumns(source.table().columns(), nullableSource);
    }

    /**
     * The given columns of one source a wildcard expands to, resolved as
     * {@link #resolveColumns} resolves them, after rejecting the first column
     * the schema recorded without a mapped type. The query names no column of
     * its own there, so the rejection names the one the wildcard selected and
     * the fix of listing the columns instead.
     */
    List<org.sqlcj.schema.Column> resolveWildcardColumns(
        List<org.sqlcj.schema.Column> columns,
        boolean nullableSource
    ) {
        for (org.sqlcj.schema.Column column : columns) {
            if (column.type() == null) {
                throw new UnsupportedOperationException(
                    WILDCARD_COLUMN_TYPE_REJECTION
                        .formatted(column.name(), column.unsupportedType())
                );
            }
        }

        return resolveColumns(columns, nullableSource);
    }

    /**
     * The given columns of one source, each nullable when its own declaration
     * states it so or when {@code nullableSource} forces it.
     */
    private List<org.sqlcj.schema.Column> resolveColumns(
        List<org.sqlcj.schema.Column> columns,
        boolean nullableSource
    ) {
        return columns.stream()
            .map(
                column -> new org.sqlcj.schema.Column(
                    column.name(),
                    requireSupportedType(column),
                    column.nullable() || nullableSource,
                    null,
                    column.enumType(),
                    column.array(),
                    column.blankPadded(),
                    column.sqlName(),
                    column.domain(),
                    column.override(),
                    column.elementDomain()
                )
            )
            .toList();
    }

    /**
     * Reports the analyzed type of a schema column. A column the schema
     * recorded without a mapped type fails here, in the query that reads,
     * binds, or expands it, rather than when the schema is parsed.
     */
    ColumnType requireSupportedType(org.sqlcj.schema.Column column) {
        if (column.type() == null) {
            throw new UnsupportedOperationException(
                "Column '%s' has unsupported type %s"
                    .formatted(column.name(), column.unsupportedType())
            );
        }

        return column.type();
    }

    org.sqlcj.schema.Column findColumn(org.sqlcj.schema.Table table, String columnName) {
        return lookupColumn(table, columnName)
            .orElseThrow(
                () -> columnNotFoundInTable(columnName, table.name(), columnNames(table))
            );
    }

    private Optional<org.sqlcj.schema.Column> lookupColumn(org.sqlcj.schema.Table table, String columnName) {
        return table.columns().stream()
            .filter(column -> column.name().equalsIgnoreCase(columnName))
            .findFirst();
    }
}
