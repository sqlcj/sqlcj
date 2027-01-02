package org.sqlcj.analysis;

import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryType;
import org.sqlcj.pgparser.nodes.CommonTableExpr;
import org.sqlcj.pgparser.nodes.DeleteStmt;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.InsertStmt;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.SetOperation;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.UpdateStmt;
import org.sqlcj.pgparser.nodes.WithClause;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.OverrideTarget;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.View;
import org.sqlcj.schema.parser.ColumnTypeMapping;
import org.sqlcj.sql.NodeWalk;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.SqlParser;
import org.sqlcj.sql.SqlTokens;
import org.sqlcj.sql.StoredName;
import org.sqlcj.sql.WildcardOccurrence;
import org.sqlcj.type.TypeOverride;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class QueryAnalyzer {

    static final String ANONYMOUS_PARAMETER_REJECTION = """
        Anonymous '?' parameters are not supported; use an indexed placeholder such as $1""";

    /**
     * The rejection of a placeholder written with a colon or ampersand that is
     * not a supported named placeholder, which is written with the placeholder
     * as the query spells it.
     */
    static final String NAMED_PLACEHOLDER_REJECTION = """
        Named placeholder '%s' is not supported; write an unquoted name of letters, digits, and \
        underscores directly after ':', such as :userId""";

    /** The rejection of a statement kind outside the supported subset. */
    static final String UNSUPPORTED_STATEMENT_REJECTION = """
        Only SELECT, INSERT, UPDATE, and DELETE statements are supported.""";

    /**
     * The rejection of a {@code WITH} item whose body is a {@code VALUES} list,
     * which has no {@code SELECT} whose columns could take an alias.
     */
    private static final String VALUES_WITH_ITEM_REJECTION = """
        VALUES in WITH is not supported; write its rows as SELECT statements, such as \
        WITH %s AS (SELECT 1 AS id UNION ALL SELECT 2)""";

    /**
     * The rejection of a projected item that names one result component with an
     * alias and writes none: an {@code unnest}, a JSON path that reads
     * {@code text}, a literal, a boolean expression, and every other expression
     * this analysis types from its own parts. A catalogue call reports it where
     * another result column of the same projection already takes the name
     * PostgreSQL gives its column, as an aggregate reports its own there. Both
     * the rejected item and the example are the item as the query writes it, so
     * the named fix is the query's own item followed by an alias the user
     * writes.
     */
    static final String FUNCTION_ALIAS_REJECTION = """
        %s requires a result alias, such as %s AS <alias>.""";

    /**
     * The rejection of a top-level {@code SELECT} that projects a call of a
     * built-in function PostgreSQL declares as returning {@code void}, which no
     * result column holds. An {@code :exec} query is a write, so the form that
     * works is a read of the call as text: both the rejected item and the
     * example are the call as the query writes it, under the query's own alias
     * or {@code <alias>} where it writes none.
     */
    private static final String VOID_CALL_REJECTION = """
        %s returns void, which no result column holds; declare the query :one and select the \
        call as text, such as %s::text AS %s""";

    /**
     * The rejection of a column list that names more columns than the derived
     * source returns, so the names past the last returned column rename no
     * column at all. The source the columns come from is named as the form it
     * is: a derived source's own {@code SELECT}, or the call a function source
     * writes.
     */
    private static final String DERIVED_SOURCE_COLUMN_LIST_COUNT_REJECTION = """
        The column list of %s names %d columns, but %s returns only %d.""";

    /**
     * The source a derived source's columns come from, as the column-list
     * rejection of a {@code WITH} item, a view, and a subquery source names it,
     * which is that source's own query.
     */
    private static final String DERIVED_SOURCE_SELECT = "its SELECT";

    /** The same source of the columns of a {@code WITH} item that writes rows. */
    private static final String DERIVED_SOURCE_RETURNING = "its RETURNING";

    /**
     * The rejection of a read of a recursive {@code WITH} clause outside its
     * own recursive term, which is the one branch of its body that may read
     * it, as PostgreSQL requires of a recursive query.
     */
    private static final String RECURSIVE_SELF_REFERENCE_REJECTION = """
        WITH RECURSIVE %s may read itself only as a FROM or JOIN source of the branch after \
        its last UNION or UNION ALL.""";

    /**
     * The rejection of a read of a {@code WITH} clause of a recursive list that
     * is declared after the clause reading it, which PostgreSQL resolves and
     * this subset does not.
     */
    private static final String FORWARD_WITH_REFERENCE_REJECTION = """
        WITH clause %s is read before its declaration; declare it before the clause that \
        reads it.""";

    /**
     * The rejection of a {@code SEARCH} or {@code CYCLE} clause, which adds
     * columns to a {@code WITH} clause's rows that its own {@code SELECT} does
     * not state.
     */
    private static final String WITH_SEARCH_OR_CYCLE_REJECTION = """
        SEARCH and CYCLE clauses are not supported.""";

    /**
     * The rejection of one column of a recursive {@code WITH} clause whose two
     * terms resolve to a type the first term does not state, which PostgreSQL
     * requires the first term to state, so the cast belongs there.
     */
    private static final String RECURSIVE_COLUMN_TYPE_REJECTION = """
        Recursive WITH clause %s column %s has type %s in its first term but %s overall; \
        cast it in the first term, such as %s::%s""";

    /**
     * The rejection of a write in a {@code WITH} clause other than the outermost
     * statement's own, which is the one PostgreSQL allows a write in.
     */
    private static final String NESTED_WRITE_REJECTION = """
        WITH clause %s writes rows, which PostgreSQL allows only in the WITH of the outermost \
        statement; move it there.""";

    /**
     * The rejection of a read of a {@code WITH} clause that writes rows and
     * returns none, and of a column list on one, which has no column to name.
     */
    static final String UNRETURNED_WRITE_REJECTION = """
        WITH clause %s writes rows without RETURNING, so nothing can read from it; \
        add RETURNING with the columns to read.""";

    /**
     * The rejection of a read of a {@code WITH} clause inside its own write,
     * which PostgreSQL has no recursive form of.
     */
    static final String RECURSIVE_WRITE_REJECTION = """
        WITH RECURSIVE %s writes rows, so it may not read itself.""";

    /** The character that opens a supported named placeholder. */
    static final String NAME_PREFIX = ":";

    /**
     * The character that separates the group of a parameter group placeholder
     * from its field, both in the placeholder and in the logical parameter name
     * the SQL parser compiled it under.
     */
    static final String GROUP_SEPARATOR = ".";

    /**
     * The scalar numeric types a set operation resolves to the widest of,
     * narrowest first, which is the type PostgreSQL 16 resolves each pair of
     * them to. They are also the column types arithmetic types a placeholder
     * written beside them from.
     */
    static final List<ColumnType> NUMERIC_WIDENING = List.of(
        ColumnType.SMALLINT,
        ColumnType.INTEGER,
        ColumnType.BIGINT,
        ColumnType.DECIMAL,
        ColumnType.REAL,
        ColumnType.DOUBLE_PRECISION
    );

    /**
     * The built-in functions PostgreSQL 16 declares as returning {@code void},
     * which no result column of a projection holds. Each name is unqualified
     * and in lower case, as {@link #builtinFunction} reports one.
     */
    private static final Set<String> VOID_FUNCTIONS = Set.of(
        "pg_advisory_lock",
        "pg_advisory_lock_shared",
        "pg_advisory_xact_lock",
        "pg_advisory_xact_lock_shared",
        "pg_advisory_unlock_all",
        "pg_notify",
        "pg_sleep"
    );

    /** Resolves the type a cast states, as a schema column declares its own. */
    final ColumnTypeMapping columnTypeMapping = new ColumnTypeMapping();

    /** The built-in functions whose projected result needs no cast. */
    final FunctionCatalogue functionCatalogue = new FunctionCatalogue();

    /** Resolves the sources of a query and the columns read through them. */
    final SourceResolver sources = new SourceResolver(this);

    /**
     * Reads the defining query of a recorded view, so that a view's query and a
     * user's query are read by the one SQL parser of the compilation run.
     */
    final SqlParser sqlParser;

    /** Resolves the placeholders of a query and the parameters they bind. */
    final PlaceholderResolver placeholderResolver = new PlaceholderResolver(this);

    /** Resolves the projection of a query and the result columns it selects. */
    final ProjectionResolver projectionResolver = new ProjectionResolver(this);

    /** Resolves the set operations of a query and the columns they combine. */
    final SetOperationResolver setOperationResolver = new SetOperationResolver(this);

    /** Resolves the writes of a query and the result columns they return. */
    final WriteResolver writeResolver = new WriteResolver(this);

    /**
     * The columns of each view this analyzer has resolved, by the overrides of
     * the schema it was read in, which are all of that schema its columns
     * depend on. Without them, views that read other views more than once
     * would each double the work.
     */
    final Map<View, Map<Map<OverrideTarget, TypeOverride>, List<Column>>> viewColumns = new IdentityHashMap<>();

    /** The names each view exposes, by the schema of the query that reads it. */
    final Map<View, Map<Schema, NameChecker.Result>> viewResults = new IdentityHashMap<>();

    public QueryAnalyzer(SqlParser sqlParser) {
        this.sqlParser = sqlParser;
    }

    public QueryModel analyze(Query query, ParsedSql parsedSql, Schema schema) {
        placeholderResolver.requireSupportedPlaceholders(parsedSql);
        placeholderResolver.requireNoParameterGroupInBatch(query, parsedSql);
        placeholderResolver.requireUsableParameterRecord(query, parsedSql);

        requireNoTableCommand(parsedSql);

        Node statement = parsedSql.statement();

        if (!(statement instanceof SelectStmt) && !WriteResolver.isWrite(statement)) {
            throw new UnsupportedOperationException(UNSUPPORTED_STATEMENT_REJECTION);
        }

        requireNoWriteInWith(statement, outermostWith(statement));

        new NameChecker(this, parsedSql.scanned(), schema).check(statement);

        return statement instanceof SelectStmt select
            ? analyzeSelectStatement(query, parsedSql, select, schema)
            : writeResolver.analyzeWrite(query, parsedSql, statement, schema);
    }

    /**
     * The {@code WITH} clause one read or write declares itself, and
     * {@code null} where it declares none.
     */
    private static WithClause outermostWith(Node statement) {
        if (statement instanceof SelectStmt select) {
            return select.withClause();
        }

        if (statement instanceof InsertStmt insert) {
            return insert.withClause();
        }

        if (statement instanceof UpdateStmt update) {
            return update.withClause();
        }

        return ((DeleteStmt) statement).withClause();
    }

    /**
     * Rejects a write in every {@code WITH} clause at any depth of one statement
     * except {@code allowed}, which is {@code null} where none may write. The
     * allowed clause is the node itself and not an equal one, because two
     * clauses written the same are equal as records.
     */
    void requireNoWriteInWith(Node statement, WithClause allowed) {
        NodeWalk.walk(statement, node -> {
            if (!(node instanceof WithClause with) || with == allowed) {
                return;
            }

            for (Node item : with.ctes()) {
                CommonTableExpr withItem = (CommonTableExpr) item;

                if (WriteResolver.isWrite(withItem.ctequery())) {
                    throw new UnsupportedOperationException(
                        NESTED_WRITE_REJECTION.formatted(withItem.ctename())
                    );
                }
            }
        });
    }

    /**
     * Rejects a query that writes the {@code TABLE t} command anywhere, which
     * PostgreSQL states identically to the {@code SELECT * FROM t} it is short
     * for: at the start of the query, inside parentheses, and as a {@code WITH}
     * item's body, a subquery, an arm of a set operation, or the row source of
     * an {@code INSERT}.
     *
     * <p>The command writes no wildcard token, so the executed statement would
     * keep {@code TABLE t} and read the columns a later migration adds in place
     * of the ones analyzed, which the wildcard rule exists to prevent, and
     * listing them would mean rewriting the statement rather than one item of
     * it.
     *
     * <p>It is found from the written tokens: {@code TABLE} is a keyword
     * PostgreSQL reserves, so a read or a write writes it either to open this
     * command or as one result alias, which is the one position the grammar
     * takes a reserved keyword as a label in. Every other keyword token is
     * therefore the command, wherever it stands.
     *
     * <p>A view's defining query is read by the same rule, so a query that
     * reads a view defined as the command is rejected naming that view.
     */
    void requireNoTableCommand(ParsedSql parsedSql) {
        List<Integer> keywords = parsedSql.scanned().tableKeywordTokens();

        if (keywords.isEmpty() || parsedSql.statement() == null) {
            return;
        }

        Set<Integer> aliases = resultAliasTokens(parsedSql);

        for (int keyword : keywords) {
            if (!aliases.contains(keyword)) {
                throw new UnsupportedOperationException(UNSUPPORTED_STATEMENT_REJECTION);
            }
        }
    }

    /**
     * The tokens at which the selected and returned items of one statement write
     * their own result alias, which is the last token of each item that names
     * one, as {@link ItemAlias} reads it.
     */
    private Set<Integer> resultAliasTokens(ParsedSql parsedSql) {
        ScannedQuery scanned = parsedSql.scanned();
        Set<Integer> aliases = new HashSet<>();

        NodeWalk.walk(parsedSql.statement(), node -> {
            if (
                !(node instanceof ResTarget item)
                    || item.name() == null
                    || item.name().isEmpty()
            ) {
                return;
            }

            int[] span = scanned.span(item);

            if (span != null) {
                aliases.add(span[1]);
            }
        });

        return aliases;
    }

    /**
     * Analyzes a {@code SELECT} statement, which PostgreSQL states as the query
     * it writes whether or not parentheses enclose it: a plain {@code SELECT} or
     * a set operation of {@code SELECT}s. The analyzed read is the top-level
     * statement, so the
     * annotation and the query model are decided here, while the sources, the
     * result columns, the row table, and the clause placeholders follow the
     * rules every analyzed query shares.
     *
     * <p>A projected {@code void} call is rejected before the annotation, so
     * the diagnostic names the read that works under every annotation alike.
     */
    private QueryModel analyzeSelectStatement(
        Query query,
        ParsedSql parsedSql,
        SelectStmt select,
        Schema schema
    ) {
        if (select.op() != SetOperation.SETOP_NONE) {
            return analyzeSetOperationStatement(query, parsedSql, select, schema);
        }

        requirePlainSelect(select);

        requireNonVoidProjection(select, parsedSql.scanned());

        requireResultQueryType(query);

        Analysis analysis = new Analysis(
            parsedSql,
            schema,
            placeholderResolver.toPlaceholders(parsedSql, schema),
            new MissingTypes(select)
        );

        try {
            return toReadQueryModel(
                query,
                analysis,
                analyzePlainSelect(
                    select,
                    analysis,
                    analyzeCommonTableExpressions(select.withClause(), analysis, List.of()),
                    true,
                    0,
                    null
                )
            );
        } catch (RuntimeException e) {
            if (e instanceof MissingTypesException || analysis.missingTypes().isEmpty()) {
                throw e;
            }

            // What fails after an item without a type may fail because of it.
            throw placeholderResolver.unfinishedRejection(analysis);
        }
    }

    /**
     * Rejects a top-level {@code SELECT} whose projection writes a call of a
     * built-in function PostgreSQL declares as returning {@code void}, which no
     * result column holds, naming the first such item in the order the
     * projection writes them. The rejection states the read that works, so it
     * runs before the annotation check and before any source or projection
     * resolves, under every annotation and whether or not the statement writes
     * {@code WITH} or {@code FROM}.
     *
     * <p>Only a call the projection writes directly, unqualified and unquoted,
     * is named here: a cast of such a call is the form this rejection names,
     * and a call nested in another expression, a qualified call, and a quoted
     * call keep the diagnostics their own forms state. A set operation, a
     * {@code WITH} body, and a subquery keep theirs too, because this rule
     * reads the top-level statement's own projection alone.
     */
    private void requireNonVoidProjection(SelectStmt plainSelect, ScannedQuery scanned) {
        for (Node item : plainSelect.targetList()) {
            ResTarget selectItem = (ResTarget) item;

            if (
                !(selectItem.val() instanceof FuncCall function)
                    || !VOID_FUNCTIONS.contains(writtenFunction(function, scanned))
            ) {
                continue;
            }

            String call = scanned.writtenGroup(function);

            throw new UnsupportedOperationException(
                VOID_CALL_REJECTION.formatted(
                    call,
                    call,
                    projectionResolver.hintAlias(ItemAlias.of(scanned, selectItem))
                )
            );
        }
    }

    /**
     * The built-in function one call names, in lower case, read from the query's
     * own tokens, for a rule here to recognize by name: an unquoted, unqualified
     * name compared ignoring case. A qualified call reports the empty text, so
     * it names a built-in of no such rule.
     */
    private String writtenFunction(FuncCall function, ScannedQuery scanned) {
        List<String> written = WrittenNames.parts(scanned, function.location());

        return written.size() == 1
            ? written.get(0).toLowerCase(Locale.ROOT)
            : "";
    }

    /**
     * The function one call resolves to, in lower case, which is the name
     * PostgreSQL stores it under. A qualified call reports the empty text, so it
     * names a built-in of no rule that reads this.
     */
    String builtinFunction(FuncCall function) {
        List<Node> name = function.funcname();

        return name.size() == 1 && name.get(0) instanceof StringValue called
            ? called.sval().toLowerCase(Locale.ROOT)
            : "";
    }

    /**
     * Analyzes a top-level set operation: every branch is analyzed as a query
     * of its own against the common table expressions each parenthesis level of
     * the statement declares, which every branch sees, and the result is the
     * branches' columns resolved into one projection.
     */
    private QueryModel analyzeSetOperationStatement(
        Query query,
        ParsedSql parsedSql,
        SelectStmt setOperation,
        Schema schema
    ) {
        requireResultQueryType(query);

        Analysis analysis = new Analysis(
            parsedSql,
            schema,
            placeholderResolver.toPlaceholders(parsedSql, schema)
        );

        AnalyzedSelect analyzed = setOperationResolver.analyzeSetOperation(
            setOperation,
            analysis,
            analyzeCommonTableExpressions(setOperation.withClause(), analysis, List.of()),
            true,
            0,
            null
        );

        return toReadQueryModel(query, analysis, analyzed);
    }

    /**
     * The analyzed model of one read, which returns the shared row record of
     * the table its analysis reports and otherwise the result components of its
     * own projection.
     */
    private QueryModel toReadQueryModel(
        Query query,
        Analysis analysis,
        AnalyzedSelect analyzed
    ) {
        String rowTable = analyzed.rowTable();

        QueryModel model = toQueryModel(
            query,
            analysis,
            analyzed.table(),
            rowTable == null
                ? analyzed.projection().resultColumns()
                : projectionResolver.toQueryColumns(analyzed.columns(), analysis.schema()),
            rowTable
        );

        projectionResolver.requireReadableArrays(
            firstSelect((SelectStmt) analysis.parsedSql().statement()).targetList(),
            analyzed.columns(),
            analysis.parsedSql().scanned()
        );

        return model;
    }

    /** The plain {@code SELECT} itself, or the first one of a set operation. */
    private static SelectStmt firstSelect(SelectStmt select) {
        return select.op() == SetOperation.SETOP_NONE
            ? select
            : firstSelect(select.larg());
    }

    /**
     * Analyzes one nested {@code SELECT} by the rules of a top-level read: its
     * own {@code WITH} list is analyzed beside the common table expressions of
     * the queries around it, and its sources, result columns, and clause
     * placeholders are resolved as a top-level read's are. Its annotation, its
     * row table, and the query model stay the top-level statement's own facts.
     *
     * <p>A set operation is analyzed as a top-level one is, so the columns a
     * {@code WITH} body or a subquery source exposes are the columns the set
     * operation rules resolve from its branches.
     *
     * <p>{@code listedColumns} is the number of leading columns a column list
     * on the derived source renames, which are the positions the body itself
     * need not name, and {@code 0} where the derived source writes no list.
     *
     * <p>{@code enclosing} is the level this query's columns and placeholders
     * resolve through after its own, which a {@code LATERAL} source's body
     * receives and every other nested query receives as {@code null}. A
     * {@code WITH} list declared inside this query keeps its own scope either
     * way, so its bodies see no enclosing level.
     */
    AnalyzedSelect analyzeNestedSelect(
        SelectStmt select,
        Analysis analysis,
        List<Source> commonTableExpressions,
        int listedColumns,
        Scope enclosing
    ) {
        return analyzeNestedSelect(
            select,
            analysis,
            commonTableExpressions,
            listedColumns,
            enclosing,
            true
        );
    }

    /**
     * Analyzes one nested {@code SELECT} by those same rules, naming its result
     * columns only where {@code namesResultColumns} states it.
     *
     * <p>A derived source and a {@code WITH} body expose their columns by name,
     * so each names them. The subquery of a scalar select-list item exposes one
     * column the item itself names, which PostgreSQL names after that column
     * rather than after an alias written inside, so it names none and an item
     * of any form inside it needs no alias of its own.
     */
    AnalyzedSelect analyzeNestedSelect(
        SelectStmt select,
        Analysis analysis,
        List<Source> commonTableExpressions,
        int listedColumns,
        Scope enclosing,
        boolean namesResultColumns
    ) {
        List<Source> scope = analyzeCommonTableExpressions(
            select.withClause(),
            analysis,
            commonTableExpressions
        );

        if (select.op() != SetOperation.SETOP_NONE) {
            return setOperationResolver.analyzeSetOperation(
                select,
                analysis,
                scope,
                namesResultColumns,
                listedColumns,
                enclosing
            );
        }

        requirePlainSelect(select);

        return analyzePlainSelect(
            select,
            analysis,
            scope,
            namesResultColumns,
            listedColumns,
            enclosing
        );
    }

    /**
     * Requires the query one {@code SELECT} states to be a single plain
     * {@code SELECT}, which every caller classifies a set operation of its own
     * before. A query form that is neither, such as a {@code VALUES} statement,
     * states no supported query at all, so it is rejected before the annotation
     * is checked and before any {@code WITH} body is analyzed.
     *
     * <p>PostgreSQL states a {@code VALUES} statement as a query whose rows are
     * its own value lists and which selects nothing, so it is recognized by
     * those lists.
     */
    void requirePlainSelect(SelectStmt select) {
        if (!select.valuesLists().isEmpty()) {
            throw new UnsupportedOperationException(UNSUPPORTED_STATEMENT_REJECTION);
        }
    }

    /**
     * Analyzes one plain {@code SELECT} against the common table expressions in
     * scope: its sources, its result columns, the parameters its join
     * conditions, {@code WHERE}, and pagination clauses type, and the table
     * whose complete row it returns.
     *
     * <p>{@code namesResultColumns} states whether this {@code SELECT} names
     * the result columns, which every read does and which only the leftmost
     * branch of a set operation does. {@code listedColumns} is the number of
     * leading columns a column list on the derived source this {@code SELECT}
     * is the body of renames, which are the positions this projection need not
     * name, and {@code 0} elsewhere.
     *
     * <p>This {@code SELECT} may omit {@code FROM}, which reads no source at
     * all, so it names no source and returns no table's complete row.
     *
     * <p>{@code enclosing} is the level this {@code SELECT} resolves through
     * after its own, which only the body of a {@code LATERAL} source receives
     * and which is {@code null} for every other read.
     */
    AnalyzedSelect analyzePlainSelect(
        SelectStmt plainSelect,
        Analysis analysis,
        List<Source> commonTableExpressions,
        boolean namesResultColumns,
        int listedColumns,
        Scope enclosing
    ) {
        List<Source> sources = this.sources.resolvePlainSelectSources(
            plainSelect,
            analysis,
            commonTableExpressions,
            enclosing
        );

        Scope scope = new Scope(
            analysis.parsedSql().scanned(),
            sources,
            commonTableExpressions,
            enclosing
        );

        Scope projected = GroupingSets.projected(this.sources, plainSelect, scope);

        ResolvedProjection projection = projectionResolver.resolveProjection(
            plainSelect,
            analysis,
            projected,
            namesResultColumns,
            listedColumns
        );

        placeholderResolver.resolveBindingParameters(plainSelect, scope, analysis);

        if (sources.isEmpty()) {
            return new AnalyzedSelect(null, projection, null);
        }

        return new AnalyzedSelect(
            declaredSourceName(plainSelect, sources.get(0), analysis.parsedSql().scanned()),
            projection,
            projectionResolver.resolveSelectRowTable(
                plainSelect,
                projected.sources(),
                analysis.parsedSql().scanned()
            )
        );
    }

    /**
     * Analyzes one subquery of a predicate, which is the level inside the level
     * its predicate stands in, against the common table expressions in scope
     * around the predicate.
     */
    void analyzePredicateSubquery(
        SelectStmt subquery,
        Scope enclosing,
        Analysis analysis
    ) {
        analyzePredicateQuery(subquery, enclosing.commonTableExpressions(), enclosing, analysis);
    }

    /**
     * Analyzes the query of one predicate subquery, which is classified inside
     * its own parentheses as a top-level read is: its own {@code WITH} list is
     * analyzed beside the common table expressions in scope around it, and its
     * sources, its join conditions, and its clause placeholders resolve through
     * its own level and then each enclosing one.
     *
     * <p>Its {@code SELECT} list states no result column of the analyzed query,
     * because the predicate reads whether a row exists or compares one value,
     * so a direct column there only resolves, whether or not the schema maps its
     * type, and every other item reaches the database as written.
     *
     * <p>A set operation there states no result column either, so each of its
     * branches is analyzed by these same rules, against the common table
     * expressions the list declares and the same enclosing level, while
     * PostgreSQL checks that the branches pair their columns. Only the
     * operators and the {@code LIMIT} and {@code OFFSET} paging the list's own
     * result are resolved here, because no analyzed column reads that result.
     */
    private void analyzePredicateQuery(
        SelectStmt select,
        List<Source> commonTableExpressionsInScope,
        Scope enclosing,
        Analysis analysis
    ) {
        List<Source> commonTableExpressions = analyzeCommonTableExpressions(
            select.withClause(),
            analysis,
            commonTableExpressionsInScope
        );

        if (select.op() != SetOperation.SETOP_NONE) {
            analyzePredicateQuery(select.larg(), commonTableExpressions, enclosing, analysis);
            analyzePredicateQuery(select.rarg(), commonTableExpressions, enclosing, analysis);

            placeholderResolver.resolvePaginationParameters(select, analysis.placeholders());

            return;
        }

        requirePlainSelect(select);

        Scope scope = new Scope(
            analysis.parsedSql().scanned(),
            sources.resolvePlainSelectSources(select, analysis, commonTableExpressions, enclosing),
            commonTableExpressions,
            enclosing
        );

        resolvePredicateSubqueryColumns(select, scope);
        placeholderResolver.resolveBindingParameters(select, scope, analysis);
    }

    /**
     * Resolves the direct columns of a predicate subquery's {@code SELECT}
     * list, which reach the database as written like every other item there but
     * name a column of the sources in scope.
     */
    private void resolvePredicateSubqueryColumns(SelectStmt plainSelect, Scope scope) {
        for (Node item : plainSelect.targetList()) {
            org.sqlcj.pgparser.nodes.ColumnRef selectedColumn = sources
                .directColumn(((ResTarget) item).val());

            if (selectedColumn != null) {
                sources.resolveColumn(selectedColumn, scope);
            }
        }
    }

    /**
     * The name the query writes for its first source, which the analyzed model
     * carries as the query's table: the table's own name as the query spells
     * it, and the exposed name of a derived source, which names no table.
     *
     * <p>A join opens the {@code FROM} list with the source on its own left, at
     * any depth, so the first source is the one that left side finally states.
     */
    private String declaredSourceName(
        SelectStmt plainSelect,
        Source source,
        ScannedQuery scanned
    ) {
        if (source.derived()) {
            return source.name();
        }

        Node leading = plainSelect.fromClause().get(0);

        while (leading instanceof org.sqlcj.pgparser.nodes.JoinExpr group) {
            leading = group.larg();
        }

        return WrittenNames.relation(scanned, (RangeVar) leading);
    }

    /**
     * Analyzes the {@code WITH} items one query declares, in the order the query
     * writes them, and reports the derived sources they declare after the ones
     * the queries around it declared.
     *
     * <p>Every body is analyzed, whether or not a source reads it, so its
     * placeholders are typed by its own clause rules. A body sees the common
     * table expressions written before it and those of every enclosing query,
     * so a name declared here reads the schema table of that name inside its
     * own body.
     */
    List<Source> analyzeCommonTableExpressions(
        WithClause withClause,
        Analysis analysis,
        List<Source> commonTableExpressions
    ) {
        if (withClause == null) {
            return List.copyOf(commonTableExpressions);
        }

        List<Source> scope = new ArrayList<>(commonTableExpressions);

        analyzeWithItems(withClause, analysis, scope);

        return List.copyOf(scope);
    }

    /**
     * Analyzes one {@code WITH} list, in the order the query writes it, adding
     * the derived source each item declares to the scope the items after it
     * see.
     *
     * <p>{@code RECURSIVE} covers the whole list, as it does in PostgreSQL, so
     * a list the query writes it on is a recursive list. In one, an item's own
     * name and the name of every item declared
     * after it stand in that item's own scope as unreadable names, because a
     * source there may read neither: its own name only its recursive term may
     * read, and a name declared later this subset does not resolve at all. A
     * {@code WITH} list nested inside the body still declares that name anew,
     * so it shadows the unreadable one as it shadows any other.
     */
    private void analyzeWithItems(
        WithClause withClause,
        Analysis analysis,
        List<Source> scope
    ) {
        List<Node> withItems = withClause.ctes();
        boolean recursive = withClause.recursive();

        for (int index = 0; index < withItems.size(); index++) {
            CommonTableExpr withItem = (CommonTableExpr) withItems.get(index);

            scope.add(
                analyzeCommonTableExpression(
                    withItem,
                    analysis,
                    recursive
                        ? withUnreadableNames(scope, withItems, index)
                        : List.copyOf(scope),
                    recursive
                )
            );
        }
    }

    /**
     * The scope one item of a recursive {@code WITH} list is analyzed in: the
     * clauses declared before it, followed by one unreadable name per name no
     * source of its body may read — its own, which only its recursive term may
     * read and a write may not read at all, and the name of every item declared
     * after it.
     */
    private List<Source> withUnreadableNames(
        List<Source> scope,
        List<Node> withItems,
        int index
    ) {
        List<Source> names = new ArrayList<>(scope);
        CommonTableExpr own = (CommonTableExpr) withItems.get(index);

        names.add(
            Source.unreadable(
                own.ctename(),
                WriteResolver.isWrite(own.ctequery())
                    ? RECURSIVE_WRITE_REJECTION
                    : RECURSIVE_SELF_REFERENCE_REJECTION
            )
        );

        for (int later = index + 1; later < withItems.size(); later++) {
            names.add(
                Source.unreadable(
                    ((CommonTableExpr) withItems.get(later)).ctename(),
                    FORWARD_WITH_REFERENCE_REJECTION
                )
            );
        }

        return List.copyOf(names);
    }

    /**
     * Analyzes one {@code WITH} item into the derived source it declares, whose
     * columns are its body's result columns, renamed by the item's column list
     * where it writes one. An item that writes rows is analyzed by
     * {@link #analyzeWriteItem}.
     *
     * <p>The number of names the list writes is the number of leading columns
     * the body itself need not name, so it is known before the body is
     * analyzed, while the renaming itself reads the columns that analysis
     * resolves.
     *
     * <p>An item of a recursive list whose body states the recursive form is
     * analyzed as a recursive clause; every other item, in a recursive list or
     * not, is analyzed as the query its body states.
     */
    private Source analyzeCommonTableExpression(
        CommonTableExpr withItem,
        Analysis analysis,
        List<Source> commonTableExpressions,
        boolean recursiveList
    ) {
        requireNoSearchOrCycleClause(withItem);

        if (WriteResolver.isWrite(withItem.ctequery())) {
            return analyzeWriteItem(withItem, analysis, commonTableExpressions);
        }

        SelectStmt body = requireSelectBody(withItem);
        String name = withItem.ctename();

        if (writesValues(body)) {
            throw new UnsupportedOperationException(
                VALUES_WITH_ITEM_REJECTION.formatted(NameChecker.shown(new NameScope.Name(name, name), sqlParser))
            );
        }

        List<Node> columnList = withItem.aliascolnames();

        if (recursiveList && readsItselfRecursively(body, name, analysis)) {
            return analyzeRecursiveCommonTableExpression(
                name,
                columnList,
                body,
                analysis,
                commonTableExpressions
            );
        }

        AnalyzedSelect analyzed = analyzeNestedSelect(
            body,
            analysis,
            commonTableExpressions,
            columnList.size(),
            null
        );

        return sources.toDerivedSource(
            name,
            name,
            renamedDerivedColumns(
                name,
                declaredColumnListNames(columnList),
                analyzed.columns()
            ),
            false
        );
    }

    /**
     * Analyzes one {@code WITH} item that writes rows, by the rules of the same
     * write as a query of its own, into the derived source its
     * {@code RETURNING} declares. Without {@code RETURNING} its name is in scope
     * and no source may read it, and it has no column a list could name.
     */
    private Source analyzeWriteItem(
        CommonTableExpr withItem,
        Analysis analysis,
        List<Source> commonTableExpressions
    ) {
        String name = withItem.ctename();
        List<String> declaredNames = declaredColumnListNames(withItem.aliascolnames());
        ResolvedProjection returned = writeResolver
            .resolveWrite(withItem.ctequery(), analysis, commonTableExpressions)
            .returned();

        if (returned == null) {
            if (!declaredNames.isEmpty()) {
                throw new UnsupportedOperationException(UNRETURNED_WRITE_REJECTION.formatted(name));
            }

            return Source.unreadable(name, UNRETURNED_WRITE_REJECTION);
        }

        return sources.toDerivedSource(
            name,
            name,
            renamedDerivedColumns(name, declaredNames, returned.columns(), DERIVED_SOURCE_RETURNING),
            false
        );
    }

    /**
     * Rejects a {@code SEARCH} or a {@code CYCLE} clause on a {@code WITH}
     * item, recursive or not, because each adds a column to that clause's rows
     * that its own {@code SELECT} does not state.
     */
    private void requireNoSearchOrCycleClause(CommonTableExpr withItem) {
        if (withItem.searchClause() != null || withItem.cycleClause() != null) {
            throw new UnsupportedOperationException(WITH_SEARCH_OR_CYCLE_REJECTION);
        }
    }

    /**
     * Reports whether one item of a recursive {@code WITH} list states the
     * recursive form PostgreSQL defines: its body, inside its parentheses, is a
     * set operation whose last operator is {@code UNION} or {@code UNION ALL},
     * and whose last branch reads the clause itself as a {@code FROM} or
     * {@code JOIN} source.
     *
     * <p>PostgreSQL states the operators and the parentheses of a set operation
     * as a tree, so the last operator of the body is the body's own and its
     * right side is the last branch.
     *
     * <p>Only an unqualified name of that branch's own sources reads the
     * clause, as a source names a clause in scope, so a schema-qualified name
     * and a read at any other depth state no recursive term; a body that is not
     * this form is analyzed as the query it states, where the item's own name
     * is unreadable.
     */
    private boolean readsItselfRecursively(SelectStmt body, String name, Analysis analysis) {
        if (body.op() != SetOperation.SETOP_UNION) {
            return false;
        }

        SelectStmt recursiveTerm = body.rarg();

        if (recursiveTerm.op() != SetOperation.SETOP_NONE) {
            return false;
        }

        ScannedQuery scanned = analysis.parsedSql().scanned();

        for (Node item : recursiveTerm.fromClause()) {
            if (namesSource(item, name, scanned)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Reports whether one source names the given {@code WITH} clause, which an
     * unqualified table name does, compared ignoring case as a source resolves
     * a clause in scope.
     */
    private boolean namesSource(Node fromItem, String name, ScannedQuery scanned) {
        if (fromItem instanceof org.sqlcj.pgparser.nodes.JoinExpr join) {
            return namesSource(join.larg(), name, scanned)
                || namesSource(join.rarg(), name, scanned);
        }

        return fromItem instanceof RangeVar table
            && (table.schemaname() == null || table.schemaname().isEmpty())
            && WrittenNames.relation(scanned, table).equalsIgnoreCase(name);
    }

    /**
     * Analyzes one recursive {@code WITH} item into the derived source it
     * declares.
     *
     * <p>The left side of the body's last operator is the clause's first term,
     * analyzed by the set operation rules against the scope around the clause,
     * where its own name is unreadable. Their columns, renamed by the item's column list,
     * are the columns the clause exposes, so the recursive term — the last
     * branch — reads them through a provisional source of that name appended to
     * the scope.
     *
     * <p>Each column of the recursive term must resolve to the type the first
     * term states, as PostgreSQL requires, so the cast that states one type for
     * both terms belongs to the first term. A column is nullable when either
     * term's is, and a column the recursive term alone makes nullable makes
     * every column of the clause nullable, because the recursive term read them
     * before that was known.
     *
     * <p>The body's own {@code ORDER BY}, {@code LIMIT}, and {@code OFFSET} are
     * the list's own clauses, resolved as they are for any set operation.
     */
    private Source analyzeRecursiveCommonTableExpression(
        String name,
        List<Node> columnList,
        SelectStmt body,
        Analysis analysis,
        List<Source> commonTableExpressions
    ) {
        List<Source> scope = analyzeCommonTableExpressions(
            body.withClause(),
            analysis,
            commonTableExpressions
        );

        SetOperationResolver.ResolvedSetOperation first = setOperationResolver.resolveSetOperationSide(
            body.larg(),
            analysis,
            scope,
            true,
            columnList.size(),
            null,
            null
        );

        List<org.sqlcj.schema.Column> firstColumns = renamedDerivedColumns(
            name,
            declaredColumnListNames(columnList),
            first.columns()
        );

        List<Source> recursiveScope = new ArrayList<>(scope);

        recursiveScope.add(sources.toDerivedSource(name, name, firstColumns, false));

        AnalyzedSelect recursiveTerm = setOperationResolver.analyzeSetOperationBranch(
            body.rarg(),
            analysis,
            List.copyOf(recursiveScope),
            false,
            0,
            null
        );

        List<AnalyzedSelect> allBranches = new ArrayList<>(first.branches());

        allBranches.add(recursiveTerm);

        setOperationResolver.requireSameSetOperationColumnCounts(allBranches);

        List<org.sqlcj.schema.Column> columns = resolveRecursiveColumns(
            name,
            firstColumns,
            recursiveTerm.columns(),
            analysis.schema()
        );

        setOperationResolver.requireResultColumnOrdering(
            body,
            columns,
            Scope.of(analysis.parsedSql().scanned(), List.of(), scope)
        );

        placeholderResolver.resolvePaginationParameters(body, analysis.placeholders());

        return sources.toDerivedSource(name, name, columns, false);
    }

    /**
     * Resolves the columns of a recursive {@code WITH} clause from its first
     * term's columns and its recursive term's: each column keeps the first
     * term's name and type, which the recursive term's column must resolve to,
     * and is nullable when either term's is or when the recursive term alone
     * makes any column nullable. It has an override of its own only where both
     * terms have the same one.
     */
    private List<org.sqlcj.schema.Column> resolveRecursiveColumns(
        String name,
        List<org.sqlcj.schema.Column> firstTerm,
        List<org.sqlcj.schema.Column> recursiveTerm,
        Schema schema
    ) {
        boolean allNullable = false;

        for (int index = 0; index < firstTerm.size(); index++) {
            org.sqlcj.schema.Column first = firstTerm.get(index);
            org.sqlcj.schema.Column recursive = recursiveTerm.get(index);

            requireRecursiveColumnType(name, first, recursive);

            allNullable = allNullable || (recursive.nullable() && !first.nullable());
        }

        List<org.sqlcj.schema.Column> columns = new ArrayList<>();

        for (int index = 0; index < firstTerm.size(); index++) {
            org.sqlcj.schema.Column first = firstTerm.get(index);

            columns.add(
                new org.sqlcj.schema.Column(
                    first.name(),
                    first.type(),
                    allNullable || first.nullable() || recursiveTerm.get(index).nullable(),
                    null,
                    first.enumType(),
                    first.array(),
                    first.blankPadded(),
                    first.sqlName(),
                    null,
                    schema.commonOverride(first, recursiveTerm.get(index)),
                    first.elementDomain()
                )
            );
        }

        return List.copyOf(columns);
    }

    /**
     * Requires the type both terms of a recursive {@code WITH} clause resolve
     * one column to, by the set operation rules, to be the type its first term
     * states, which is the type PostgreSQL gives that column, naming the cast
     * the first term writes otherwise.
     */
    private void requireRecursiveColumnType(
        String name,
        org.sqlcj.schema.Column first,
        org.sqlcj.schema.Column recursive
    ) {
        org.sqlcj.schema.Column resolved = setOperationResolver
            .resolveSetOperationColumnType(first, first, recursive);

        if (setOperationResolver.isSameResultType(resolved, first)) {
            return;
        }

        throw new UnsupportedOperationException(
            RECURSIVE_COLUMN_TYPE_REJECTION.formatted(
                name,
                first.name(),
                setOperationResolver.sqlType(first),
                setOperationResolver.sqlType(resolved),
                first.name(),
                setOperationResolver.sqlType(resolved)
            )
        );
    }

    /**
     * The columns of one derived source under the names a column list on it
     * gives them: each name renames the column of its own position, keeping
     * that column's type, enum type, array spelling, blank-padded spelling, and
     * nullability, because the list names columns and states nothing about
     * them. The columns past a shorter list keep the names their own
     * {@code SELECT} states, and a list is rejected where it names more columns
     * than that {@code SELECT} returns at all.
     *
     * <p>The renamed columns are the ones the distinct-name rule of a derived
     * source then reads, so a list may resolve a name its {@code SELECT}
     * repeats, and may repeat one itself.
     *
     * <p>{@code declaredNames} are the names the list writes, SQL identifier
     * delimiters included, and no name at all where the derived source writes
     * no list.
     */
    List<org.sqlcj.schema.Column> renamedDerivedColumns(
        String name,
        List<String> declaredNames,
        List<org.sqlcj.schema.Column> columns
    ) {
        return renamedDerivedColumns(name, declaredNames, columns, DERIVED_SOURCE_SELECT);
    }

    /**
     * The same columns under the names a column list gives them, where
     * {@code returns} is the source the columns come from as a rejection of a
     * too-long list names it: a derived source's own {@code SELECT}, and the
     * call a function source writes.
     */
    List<org.sqlcj.schema.Column> renamedDerivedColumns(
        String name,
        List<String> declaredNames,
        List<org.sqlcj.schema.Column> columns,
        String returns
    ) {
        if (declaredNames.isEmpty()) {
            return columns;
        }

        if (declaredNames.size() > columns.size()) {
            throw new UnsupportedOperationException(
                DERIVED_SOURCE_COLUMN_LIST_COUNT_REJECTION.formatted(
                    name,
                    declaredNames.size(),
                    returns,
                    columns.size()
                )
            );
        }

        List<org.sqlcj.schema.Column> renamed = new ArrayList<>(columns);

        for (int index = 0; index < declaredNames.size(); index++) {
            org.sqlcj.schema.Column column = columns.get(index);
            String declaredName = declaredNames.get(index);

            renamed.set(
                index,
                new org.sqlcj.schema.Column(
                    SqlTokens.unquote(declaredName),
                    column.type(),
                    column.nullable(),
                    column.unsupportedType(),
                    column.enumType(),
                    column.array(),
                    column.blankPadded(),
                    StoredName.of(declaredName),
                    column.domain(),
                    column.override(),
                    column.elementDomain()
                )
            );
        }

        return List.copyOf(renamed);
    }

    /**
     * The names one column list on a derived source writes, and no name at all
     * where the source writes no list. PostgreSQL reports each of them as the
     * name it stores, which is the name a wildcard of the source reads the
     * column under and the name the generated component takes.
     */
    List<String> declaredColumnListNames(List<Node> columnList) {
        return columnList.stream()
            .filter(StringValue.class::isInstance)
            .map(name -> ((StringValue) name).sval())
            .toList();
    }

    /** Reports whether a query, or one that its set operations combine, is a {@code VALUES} list. */
    private static boolean writesValues(SelectStmt select) {
        return select.op() == SetOperation.SETOP_NONE
            ? !select.valuesLists().isEmpty()
            : writesValues(select.larg()) || writesValues(select.rarg());
    }

    /**
     * The {@code SELECT} one {@code WITH} item that writes no rows states. Every
     * other body is a statement this subset does not model.
     */
    private SelectStmt requireSelectBody(CommonTableExpr withItem) {
        Node body = withItem.ctequery();

        if (body instanceof SelectStmt select) {
            return select;
        }

        throw new UnsupportedOperationException(UNSUPPORTED_STATEMENT_REJECTION);
    }

    private void requireResultQueryType(Query query) {
        if (!producesResult(query)) {
            throw new UnsupportedOperationException(
                "SELECT queries must be declared as :one, :optional, or :many"
            );
        }
    }

    /** The annotations that declare a row-producing result shape. */
    boolean producesResult(Query query) {
        return query.type() == QueryType.ONE
            || query.type() == QueryType.OPTIONAL
            || query.type() == QueryType.MANY;
    }

    /**
     * Builds the analyzed model from the parameter occurrences resolved in
     * textual order, keeping that order for JDBC binding and exposing one
     * logical parameter per placeholder index.
     */
    QueryModel toQueryModel(
        Query query,
        Analysis analysis,
        String tableName,
        List<QueryColumn> columns,
        String rowTable
    ) {
        ParsedSql parsedSql = analysis.parsedSql();

        ResolvedOccurrences resolved = placeholderResolver.resolveOccurrences(analysis);

        List<QueryParameter> occurrences = resolved.occurrences();

        List<Integer> bindingParameterIndexes = placeholderResolver.requireAccountedOccurrences(parsedSql, occurrences);

        List<String> names = parsedSql.parameters().names();

        List<QueryParameter> parameters = placeholderResolver.toParameters(occurrences, resolved.textLists(), names);
        String executableSql = toExecutableSql(parsedSql, resolved, analysis.wildcards(), analysis.schema().enums());

        analysis.repeatedPlaceholders().requireNone();

        return new QueryModel(
            query.name(),
            query.type(),
            tableName,
            executableSql,
            bindingParameterIndexes,
            columns,
            parameters,
            rowTable,
            query.comment(),
            query.writtenSql(),
            query.line(),
            query.parameterRecord(),
            toPlaceholders(parameters, names),
            toPositionParameters(occurrences, parameters)
        );
    }

    /**
     * Writes the placeholder of each logical parameter of one query as the
     * query source spells it, in logical parameter order, so that the generated
     * documentation names the placeholder a method parameter or record
     * component binds.
     */
    private List<String> toPlaceholders(List<QueryParameter> parameters, List<String> names) {
        return parameters.stream()
            .map(parameter -> placeholderResolver.describePlaceholder(parameter.index(), names))
            .toList();
    }

    /**
     * The parameter of each binding position, which is the logical parameter
     * itself unless the occurrence at that position has another database type.
     */
    private List<QueryParameter> toPositionParameters(
        List<QueryParameter> occurrences,
        List<QueryParameter> parameters
    ) {
        return occurrences.stream()
            .map(occurrence -> {
                QueryParameter parameter = parameters.get(occurrence.index() - 1);

                return sqlTypeName(occurrence).equals(sqlTypeName(parameter))
                    ? parameter
                    : occurrence;
            })
            .toList();
    }

    /**
     * The JDBC-executable SQL of one analyzed query, which is the compiled SQL
     * with each wildcard this analysis expanded replaced by the columns it
     * selects and with {@code ::<type>} written directly after the {@code ?} of
     * each occurrence typed from another occurrence of its parameter, and of
     * each one that does not read the value as its parameter binds it, so that
     * PostgreSQL reads the columns this analysis resolved and types the bound
     * value where the query itself states no type.
     *
     * <p>Every other character stays as the compiler wrote it, so a query that
     * expands no wildcard and whose every occurrence a clause or a cast types
     * executes its compiled SQL unchanged, and a wildcard no clause expanded
     * stays as the query writes it.
     *
     * <p>The whole wildcard item is replaced, its alias included, because
     * PostgreSQL ignores an alias on a wildcard and would read one written
     * after a column list as the name of its last column.
     */
    private String toExecutableSql(
        ParsedSql parsedSql,
        ResolvedOccurrences resolved,
        Wildcards wildcards,
        List<EnumType> enums
    ) {
        String sql = parsedSql.parameters().executableSql();

        List<WrittenSpan> spans = writtenSpans(parsedSql, resolved, wildcards, enums);

        if (spans.isEmpty()) {
            return sql;
        }

        StringBuilder executableSql = new StringBuilder();
        int copied = 0;

        for (WrittenSpan span : spans) {
            executableSql
                .append(sql, copied, span.begin())
                .append(span.text());

            copied = span.end();
        }

        return executableSql
            .append(sql, copied, sql.length())
            .toString();
    }

    /**
     * One span of the compiled SQL the executable SQL writes its own text at: a
     * type hint, which stands directly after one {@code ?} and replaces no
     * character of it, and the columns of one expanded wildcard, which replace
     * the whole wildcard item.
     */
    private record WrittenSpan(int begin, int end, String text) {
    }

    /**
     * The spans the executable SQL of one query writes, in ascending order of
     * where they stand in the compiled SQL, which is the order they are written
     * in. A type hint and a wildcard never share a position, because a
     * wildcard item spells no placeholder.
     */
    private List<WrittenSpan> writtenSpans(
        ParsedSql parsedSql,
        ResolvedOccurrences resolved,
        Wildcards wildcards,
        List<EnumType> enums
    ) {
        List<Integer> offsets = parsedSql.parameters().offsets();
        List<WrittenSpan> spans = new ArrayList<>();

        for (int position : resolved.writtenTypes()) {
            int marker = offsets.get(position) + 1;

            spans.add(
                new WrittenSpan(
                    marker,
                    marker,
                    "::" + castTypeName(resolved.occurrences().get(position), enums)
                )
            );
        }

        for (WildcardOccurrence occurrence : parsedSql.wildcards()) {
            String columnList = wildcards.columnList(occurrence.item());

            if (columnList != null) {
                spans.add(
                    new WrittenSpan(occurrence.begin(), occurrence.end(), columnList)
                );
            }
        }

        spans.sort(Comparator.comparingInt(WrittenSpan::begin));

        return spans;
    }

    /**
     * The type one written cast names. An enum type goes by its declared name
     * where PostgreSQL reads that name as the type, and by the delimited name it
     * stores where it does not, as for a name declared delimited with an
     * upper-case letter or a space, or one that is a reserved word.
     */
    private String castTypeName(QueryParameter parameter, List<EnumType> enums) {
        String name = sqlTypeName(parameter);

        if (parameter.type() != ColumnType.ENUM) {
            return name;
        }

        String storedName = EnumType.named(enums, parameter.enumType()).sqlName();

        if (sqlParser.readsAsType(parameter.enumType(), storedName)) {
            return name;
        }

        String delimited = '"' + storedName.replace("\"", "\"\"") + '"';

        return parameter.array()
            ? delimited + "[]"
            : delimited;
    }

    /**
     * The PostgreSQL name of one parameter's type, which the executable SQL
     * writes as a cast at an occurrence typed from another occurrence. It is
     * the name PostgreSQL gives the type the runtime binds the parameter as, a
     * blank-padded character type's own {@code bpchar} included, an enum type's
     * declared name, and {@code []} after the element name of an array.
     */
    String sqlTypeName(QueryParameter parameter) {
        return parameter.array()
            ? parameter.scalarTypeName() + "[]"
            : parameter.scalarTypeName();
    }
}
