package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.A_Expr;
import org.sqlcj.pgparser.nodes.A_Expr_Kind;
import org.sqlcj.pgparser.nodes.A_Indirection;
import org.sqlcj.pgparser.nodes.A_Star;
import org.sqlcj.pgparser.nodes.BoolExpr;
import org.sqlcj.pgparser.nodes.BooleanValue;
import org.sqlcj.pgparser.nodes.CaseExpr;
import org.sqlcj.pgparser.nodes.CaseWhen;
import org.sqlcj.pgparser.nodes.CoalesceExpr;
import org.sqlcj.pgparser.nodes.CoercionForm;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.FloatValue;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.IntegerValue;
import org.sqlcj.pgparser.nodes.MinMaxExpr;
import org.sqlcj.pgparser.nodes.MinMaxOp;
import org.sqlcj.pgparser.nodes.NamedArgExpr;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.NullTest;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SQLValueFunction;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.SubLink;
import org.sqlcj.pgparser.nodes.SubLinkType;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.ColumnTypeMapping;
import org.sqlcj.sql.NodeWalk;
import org.sqlcj.sql.PlaceholderOccurrence;
import org.sqlcj.sql.ScannedQuery;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves the projection of a query and the result columns it selects: it
 * expands the wildcards of a projection, types each selected item, an
 * aggregate, a catalogue call, and a cast included, and names the result
 * columns. It reads the analyzer it belongs to for the facts the rest of one
 * query's analysis resolves.
 */
final class ProjectionResolver {

    /**
     * The rejection of a projected expression that is neither a column, a
     * wildcard, a typed aggregate, a cast, nor an {@code EXISTS} of a
     * subquery, which is written as the query spells it. An aggregate outside
     * the typed forms, such as one of an argument or a column type PostgreSQL
     * defines no such aggregate for, is one of them, and so is an
     * {@code EXISTS} the parser reports around anything but the subquery
     * itself, such as {@code NOT EXISTS (...)} or {@code EXISTS (...)::boolean}.
     * A cast states the type of such a projection, so the rejection names that
     * fix: the query's own expression, cast to a type the user writes in place
     * of {@code <type>}, under the query's own alias or {@code <alias>} where
     * it writes none. sqlcj types no result expression, so the example names no
     * type of its own rather than one the expression may not have.
     */
    private static final String COMPUTED_PROJECTION_REJECTION = """
        Cannot infer the type of %s in SELECT; state it with a cast and an alias, \
        such as %s::<type> AS %s""";

    /**
     * The rejection of a result column that is an array of a domain over one of
     * {@link #ELEMENT_TYPES_READ_BY_NAME}. The remedy casts the whole item, as the
     * query writes it, to an array of the base type.
     */
    private static final String DOMAIN_ARRAY_REJECTION = """
        %s is an array of the domain %s, which the PostgreSQL driver cannot read; cast it \
        to an array of the base type, such as %s::%s[] AS %s""";

    /** The same rejection of a column that a wildcard reads, which takes no cast. */
    private static final String DOMAIN_ARRAY_WILDCARD_REJECTION = """
        Column %1$s of the * is an array of the domain %2$s, which the PostgreSQL driver cannot read; \
        write the columns instead of the * and cast it to an array of the base type, \
        such as %1$s::%3$s[] AS %1$s""";

    /**
     * The types whose array elements the PostgreSQL driver converts by the name
     * of the element type, which for a domain is the name of the domain. It reads
     * the elements of every other type as text.
     */
    private static final Set<ColumnType> ELEMENT_TYPES_READ_BY_NAME = Set.of(
        ColumnType.SMALLINT,
        ColumnType.INTEGER,
        ColumnType.BIGINT,
        ColumnType.DECIMAL,
        ColumnType.REAL,
        ColumnType.DOUBLE_PRECISION,
        ColumnType.BOOLEAN,
        ColumnType.UUID,
        ColumnType.DATE,
        ColumnType.TIME,
        ColumnType.TIMESTAMP,
        ColumnType.TIMESTAMP_WITH_TIME_ZONE
    );

    /**
     * The rejection of a typed aggregate projection whose own column name,
     * which is the name PostgreSQL gives it, another result column of the same
     * projection already takes, because such a name names no component of its
     * own. Both the rejected item and the example are the aggregate as the
     * query writes it, so the named fix is the query's own aggregate followed
     * by an alias.
     */
    private static final String AGGREGATE_ALIAS_REJECTION = """
        %s requires a result alias, such as %s AS total.""";

    /**
     * The rejection of an {@code EXISTS} projection whose own column name,
     * which is the name PostgreSQL gives it, another result column of the same
     * projection already takes, because such a name names no component of its
     * own. The item itself writes no name, and the computed-projection
     * rejection would name a cast instead of the alias this item needs, so the
     * named fix is an {@code EXISTS} followed by one.
     */
    private static final String EXISTS_ALIAS_REJECTION = """
        An EXISTS projection requires a result alias, such as EXISTS (SELECT 1 FROM ...) AS present.""";

    /**
     * The name PostgreSQL 16 gives the column of an {@code EXISTS} projection,
     * which the item itself writes nowhere, so a projection that names its
     * result columns takes it from the predicate PostgreSQL stores.
     */
    private static final String EXISTS_COLUMN_NAME = "exists";

    /**
     * The rejection of a bare {@code *} that lists a merged column of a
     * {@code USING} or {@code NATURAL} join another source of the same
     * {@code FROM} clause also has a column of that name in. The merged column
     * belongs to no one source, so the executed statement can only write it
     * unqualified, which PostgreSQL would read as an ambiguous reference.
     */
    private static final String AMBIGUOUS_MERGED_WILDCARD_COLUMN_REJECTION = """
        A bare * cannot list the merged column '%s' of a USING or NATURAL join, because another \
        source of the same FROM clause also has a column '%s'; list the columns the query needs \
        instead.""";

    /**
     * The operators PostgreSQL 16 returns a {@code boolean} for whichever
     * operands they are written on, as PostgreSQL names them: the comparisons,
     * the regular-expression matches, the JSONB key tests, and the containment
     * and overlap operators of JSONB and of arrays. {@code !=} is stored as
     * {@code <>}, so one name states both spellings.
     */
    private static final Set<String> BOOLEAN_OPERATORS = Set.of(
        "=",
        "<>",
        "<",
        ">",
        "<=",
        ">=",
        "~",
        "~*",
        "!~",
        "!~*",
        "?",
        "?|",
        "?&",
        "@>",
        "<@",
        "&&"
    );

    /**
     * The operators an {@code ANY} or an {@code ALL} form compares its value
     * with the elements of its right operand through, which are PostgreSQL's
     * comparisons.
     */
    private static final Set<String> QUANTIFIED_OPERATORS = Set.of("=", "<>", "<", ">", "<=", ">=");

    /**
     * The {@code A_Expr} kinds PostgreSQL 16 returns a {@code boolean} for
     * whichever operands they are written on, which it states as kinds of their
     * own rather than as an operator: {@code IS [NOT] DISTINCT FROM},
     * {@code [NOT] IN}, {@code [NOT] LIKE} and {@code ILIKE}, and the four
     * {@code BETWEEN} forms.
     */
    private static final Set<A_Expr_Kind> BOOLEAN_EXPRESSION_KINDS = Set.of(
        A_Expr_Kind.AEXPR_DISTINCT,
        A_Expr_Kind.AEXPR_NOT_DISTINCT,
        A_Expr_Kind.AEXPR_IN,
        A_Expr_Kind.AEXPR_LIKE,
        A_Expr_Kind.AEXPR_ILIKE,
        A_Expr_Kind.AEXPR_BETWEEN,
        A_Expr_Kind.AEXPR_NOT_BETWEEN,
        A_Expr_Kind.AEXPR_BETWEEN_SYM,
        A_Expr_Kind.AEXPR_NOT_BETWEEN_SYM
    );

    /**
     * The subquery predicates PostgreSQL 16 returns a {@code boolean} for,
     * which are {@code EXISTS} and the quantified comparisons {@code ANY} and
     * {@code ALL}; {@code IN (SELECT ...)} is an {@code ANY} comparison there.
     */
    private static final Set<SubLinkType> BOOLEAN_SUBQUERIES = Set.of(
        SubLinkType.EXISTS_SUBLINK,
        SubLinkType.ANY_SUBLINK,
        SubLinkType.ALL_SUBLINK
    );

    /**
     * The operators that read one element of a {@code jsonb} value, as
     * PostgreSQL names them: {@code ->} reads one key or one array index and
     * {@code #>} reads one path. Both return {@code jsonb}, while {@code ->>}
     * and {@code #>>} return {@code text} and are the projected JSON text path.
     */
    private static final Set<String> JSON_ELEMENT_OPERATORS = Set.of("->", "#>");

    /**
     * The scalar types PostgreSQL 16 concatenates with {@code ||} as
     * {@code text}, which are the types of its text category sqlcj maps:
     * {@code text}, {@code varchar}, whose blank-padded spelling is one of them,
     * and {@code citext}. An operand of any other type leaves the item a
     * computed projection, because PostgreSQL either concatenates it as another
     * type, as it does an array, or converts it to {@code text} by a rule this
     * subset does not state.
     */
    private static final Set<ColumnType> TEXT_CONCATENATION_TYPES = Set.of(
        ColumnType.TEXT,
        ColumnType.VARCHAR,
        ColumnType.CITEXT
    );

    /**
     * The scalar types PostgreSQL 16 defines no {@code MIN} and no {@code MAX}
     * for: the types it orders no two values of, and {@code macaddr} and
     * {@code macaddr8}, which it orders without defining the aggregates. An
     * array of such a type is ordered, so a column of one is excluded only
     * where it is scalar.
     */
    private static final Set<ColumnType> UNORDERED_TYPES = Set.of(
        ColumnType.BOOLEAN,
        ColumnType.UUID,
        ColumnType.BYTEA,
        ColumnType.JSON,
        ColumnType.JSONB,
        ColumnType.MACADDR,
        ColumnType.MACADDR8
    );

    /**
     * The scalar types whose {@code MIN} and {@code MAX} PostgreSQL 16 defines
     * over a type other than the argument's own. A type this table does not
     * name keeps its own type, as an array of any ordered type does.
     */
    private static final Map<ColumnType, ColumnType> EXTREMUM_TYPES = Map.of(
        ColumnType.CIDR, ColumnType.INET
    );

    /**
     * The type of a {@code SUM} of each scalar type PostgreSQL 16 defines one
     * for, which widens an integral type so that the sum of many rows fits, and
     * keeps {@code INTERVAL}, whose sum PostgreSQL defines as well. A type this
     * table does not name has no sum, an array included.
     */
    private static final Map<ColumnType, ColumnType> SUM_TYPES = Map.of(
        ColumnType.SMALLINT, ColumnType.BIGINT,
        ColumnType.INTEGER, ColumnType.BIGINT,
        ColumnType.BIGINT, ColumnType.DECIMAL,
        ColumnType.DECIMAL, ColumnType.DECIMAL,
        ColumnType.REAL, ColumnType.REAL,
        ColumnType.DOUBLE_PRECISION, ColumnType.DOUBLE_PRECISION,
        ColumnType.INTERVAL, ColumnType.INTERVAL
    );

    /**
     * The type of an {@code AVG} of each scalar type PostgreSQL 16 defines one
     * for, which is exact for an exact input and floating for a floating one,
     * and keeps {@code INTERVAL}, whose average PostgreSQL defines as well. A
     * type this table does not name has no average, an array included.
     */
    private static final Map<ColumnType, ColumnType> AVERAGE_TYPES = Map.of(
        ColumnType.SMALLINT, ColumnType.DECIMAL,
        ColumnType.INTEGER, ColumnType.DECIMAL,
        ColumnType.BIGINT, ColumnType.DECIMAL,
        ColumnType.DECIMAL, ColumnType.DECIMAL,
        ColumnType.REAL, ColumnType.DOUBLE_PRECISION,
        ColumnType.DOUBLE_PRECISION, ColumnType.DOUBLE_PRECISION,
        ColumnType.INTERVAL, ColumnType.INTERVAL
    );

    /**
     * The types PostgreSQL casts a {@code jsonb} scalar to. From PostgreSQL 18
     * on, such a cast of a JSON {@code null} is {@code NULL}, and every other
     * cast writes the JSON as a text.
     */
    private static final Set<ColumnType> JSON_SCALAR_TYPES = Set.of(
        ColumnType.BOOLEAN,
        ColumnType.SMALLINT,
        ColumnType.INTEGER,
        ColumnType.BIGINT,
        ColumnType.DECIMAL,
        ColumnType.REAL,
        ColumnType.DOUBLE_PRECISION
    );

    /** The aggregates that take an expression, whose type may depend on a parameter. */
    private static final Set<String> TYPED_AGGREGATES = Set.of("sum", "avg", "min", "max", "string_agg");

    /** The functions whose type depends on the types of their arguments. */
    private static final Set<String> ARGUMENT_TYPED_FUNCTIONS = Set.of(
        "sum",
        "avg",
        "min",
        "max",
        "string_agg",
        "abs",
        "round",
        "date_trunc",
        "lag",
        "lead",
        "first_value",
        "last_value"
    );

    /** The functions that read a bound of a range, beside changing the case of a text. */
    private static final Set<String> RANGE_BOUND_FUNCTIONS = Set.of("lower", "upper");

    /**
     * The type of the bounds of each range type and multirange type of
     * PostgreSQL. The function that builds one has the name of its type.
     */
    private static final Map<String, ColumnType> RANGE_BOUND_TYPES = Map.ofEntries(
        Map.entry("int4range", ColumnType.INTEGER),
        Map.entry("int8range", ColumnType.BIGINT),
        Map.entry("numrange", ColumnType.DECIMAL),
        Map.entry("daterange", ColumnType.DATE),
        Map.entry("tsrange", ColumnType.TIMESTAMP),
        Map.entry("tstzrange", ColumnType.TIMESTAMP_WITH_TIME_ZONE),
        Map.entry("int4multirange", ColumnType.INTEGER),
        Map.entry("int8multirange", ColumnType.BIGINT),
        Map.entry("nummultirange", ColumnType.DECIMAL),
        Map.entry("datemultirange", ColumnType.DATE),
        Map.entry("tsmultirange", ColumnType.TIMESTAMP),
        Map.entry("tstzmultirange", ColumnType.TIMESTAMP_WITH_TIME_ZONE)
    );

    /** The functions of PostgreSQL that return a range or a multirange. */
    private static final Set<String> RANGE_FUNCTIONS = Set.of(
        "int4range",
        "int8range",
        "numrange",
        "daterange",
        "tsrange",
        "tstzrange",
        "int4multirange",
        "int8multirange",
        "nummultirange",
        "datemultirange",
        "tsmultirange",
        "tstzmultirange",
        "multirange",
        "range_merge",
        "range_agg",
        "range_intersect_agg"
    );

    /**
     * The functions of PostgreSQL that always return a {@code text} and that
     * only {@link #comparedType} reads.
     */
    private static final Set<String> COMPARED_TEXT_FUNCTIONS = Set.of(
        "host",
        "abbrev",
        "json_typeof",
        "jsonb_typeof",
        "jsonb_pretty",
        "json_extract_path_text",
        "jsonb_extract_path_text"
    );

    /**
     * The functions of a text that PostgreSQL defines for a range or a
     * {@code bytea} as well, with another result.
     */
    private static final Set<String> OVERLOADED_TEXT_FUNCTIONS = Set.of("lower", "upper", "trim");

    /** The unmapped types PostgreSQL converts to a text by itself. */
    private static final Set<String> TEXT_LIKE_TYPES = Set.of("name", "\"char\"");

    /** The analysis whose query this projection is resolved for. */
    private final QueryAnalyzer analyzer;

    ProjectionResolver(QueryAnalyzer analyzer) {
        this.analyzer = analyzer;
    }

    /**
     * Resolves the selected columns in declared order, expanding {@code *}
     * across the query sources in their declared order and
     * {@code qualifier.*} across one source, each in schema column order. A
     * column of a null-extended source is nullable even when its schema
     * declaration is not, because an unmatched row reads it as {@code NULL}.
     *
     * <p>An aliased scalar count and an aliased cast each resolve to one column
     * in their own position, so either may stand beside any other item.
     *
     * <p>A bare placeholder projection is a placeholder a cast makes a
     * supported result column, so it is rejected as an untyped placeholder
     * rather than as an unsupported result expression.
     *
     * <p>A subscripted reference projects an element rather than the column, so
     * it is rejected as any other computed item is, and a cast states its type.
     *
     * <p>Beside the expanded columns, which are the columns a derived source
     * exposes, the projection carries the result components of a top-level
     * read, where a wildcard of a schema table is one embedded row rather than
     * that table's own columns, nullable when its source is null-extended. A
     * bare {@code *} over a join group that merges columns lists that group's
     * columns flat instead, as PostgreSQL lists them, so a merged column
     * stands once and in its own position in both.
     *
     * <p>A cast names its column with an alias, which is required only of a
     * projection that names the result columns, so a branch of a set operation
     * other than the leftmost may write one without it. A column list on the
     * derived source this projection is the body of names its own
     * {@code listedColumns} leading columns, so it needs no alias in one of
     * those positions either.
     *
     * <p>An aggregate, a catalogue call, and an {@code EXISTS} of a subquery
     * need no alias at all, because each takes the name PostgreSQL gives its
     * column. That name is checked once every item has resolved, so an item
     * whose name another column of this projection takes, a column a wildcard
     * expanded included, is rejected naming the first such item the projection
     * writes.
     */
    ResolvedProjection resolveProjection(
        SelectStmt plainSelect,
        Analysis analysis,
        Scope scope,
        boolean namesResultColumns,
        int listedColumns
    ) {
        List<Source> sources = scope.sources();

        List<org.sqlcj.schema.Column> columns = new ArrayList<>();
        List<QueryColumn> resultColumns = new ArrayList<>();
        List<ImplicitName> implicitNames = new ArrayList<>();

        for (Node item : plainSelect.targetList()) {
            ResTarget selectItem = (ResTarget) item;
            Node expression = selectItem.val();

            String wildcardQualifier = qualifiedWildcard(expression, scope.scanned());

            if (wildcardQualifier != null) {
                Source qualified = analyzer.sources.findSource(sources, wildcardQualifier);

                addWildcardColumns(columns, resultColumns, qualified, analysis.schema());

                recordWildcardColumns(
                    analysis.wildcards(),
                    selectItem,
                    qualified,
                    sources
                );

                continue;
            }

            if (isBareWildcard(expression)) {
                for (WildcardSource wildcardSource : bareWildcardSources(sources)) {
                    if (wildcardSource.flat()) {
                        List<org.sqlcj.schema.Column> flatColumns = analyzer.sources.resolveWildcardColumns(
                            wildcardSource.columns(),
                            wildcardSource.source().nullable()
                        );

                        columns.addAll(flatColumns);
                        resultColumns.addAll(toQueryColumns(flatColumns, analysis.schema()));

                        continue;
                    }

                    addWildcardColumns(columns, resultColumns, wildcardSource.source(), analysis.schema());
                }

                recordWildcardColumns(analysis.wildcards(), selectItem, null, sources);

                continue;
            }

            org.sqlcj.schema.Column column = resolveColumnItem(
                selectItem,
                analysis,
                scope,
                namesResultColumns && columns.size() >= listedColumns,
                implicitNames
            );

            if (column == null) {
                if (!analysis.missingTypes().collectsItemsOf(plainSelect)) {
                    throw analyzer.placeholderResolver.unfinishedRejection(analysis);
                }

                continue;
            }

            if (isLeftOut(expression, scope)) {
                column = column.asNullable();
            }

            columns.add(column);
            resultColumns.add(toQueryColumn(column, analysis.schema()));
        }

        requireDistinctImplicitNames(columns, implicitNames);

        return new ResolvedProjection(columns, resultColumns);
    }

    /**
     * Whether one expression is a grouped one that a grouping set of its level
     * leaves out of some rows, where it reads {@code NULL} whatever its own
     * parts state.
     */
    private boolean isLeftOut(Node expression, Scope scope) {
        return scope.leftOut()
            .stream()
            .anyMatch(leftOut -> GroupingSets.isSame(analyzer.sources, scope, leftOut, expression));
    }

    /**
     * Requires every item that took the name PostgreSQL gives its column — a
     * typed aggregate, a catalogue call, and an {@code EXISTS} — to be the only
     * result column of this projection under that name, compared ignoring case
     * as a derived source's column names are, because a name another column
     * already takes names no component of its own. Every column the projection
     * resolved is compared, a column a wildcard expanded included, and the items
     * are checked in the order the projection writes them, so the first one
     * whose name is taken is the one its own rejection asks an alias for.
     */
    private void requireDistinctImplicitNames(
        List<org.sqlcj.schema.Column> columns,
        List<ImplicitName> implicitNames
    ) {
        for (ImplicitName implicitName : implicitNames) {
            long named = columns.stream()
                .filter(column -> column.name().equalsIgnoreCase(implicitName.name()))
                .count();

            if (named > 1) {
                throw new UnsupportedOperationException(implicitName.rejection());
            }
        }
    }

    /**
     * The qualifier one {@code qualifier.*} names, as the query writes it, and
     * {@code null} for every other item. PostgreSQL states a wildcard as a
     * reference whose last field is the {@code *}, so the qualifier is the field
     * written before it.
     */
    private String qualifiedWildcard(Node expression, ScannedQuery scanned) {
        if (!(expression instanceof ColumnRef reference)) {
            return null;
        }

        List<Node> fields = reference.fields();

        if (fields.size() < 2 || !(fields.get(fields.size() - 1) instanceof A_Star)) {
            return null;
        }

        return WrittenNames.qualifier(scanned, reference);
    }

    /** Reports whether one item writes a bare {@code *}, which names no qualifier. */
    private boolean isBareWildcard(Node expression) {
        return expression instanceof ColumnRef reference
            && reference.fields().size() == 1
            && reference.fields().get(0) instanceof A_Star;
    }

    /**
     * The sources a bare {@code *} expands, in the order PostgreSQL lists
     * their columns: every join group of the level in the order the query
     * writes it, and within a group that merges columns its merged columns
     * first and then the columns each of its sources still exposes, in the
     * order the group joins them. A group that merges none expands each of its
     * sources as it is written.
     *
     * <p>A group's merged source stands right after the group's first source,
     * and every other source of that group after it, so the sources a merging
     * group expands are the merged source's own and the ones the level lists
     * beside it.
     */
    List<WildcardSource> bareWildcardSources(List<Source> sources) {
        List<WildcardSource> wildcardSources = new ArrayList<>();

        for (int index = 0; index < sources.size(); index++) {
            Source source = sources.get(index);

            Source merged = index + 1 < sources.size() && sources.get(index + 1).merged()
                ? sources.get(index + 1)
                : null;

            if (merged == null) {
                wildcardSources.add(WildcardSource.of(source));

                continue;
            }

            wildcardSources.add(WildcardSource.flat(merged, merged.table().columns()));

            for (String name : merged.groupSources()) {
                Source groupSource = analyzer.sources.findSource(sources, name);

                wildcardSources.add(
                    WildcardSource.flat(groupSource, analyzer.sources.exposedColumns(groupSource))
                );
            }

            index += merged.groupSources().size();
        }

        return List.copyOf(wildcardSources);
    }

    /**
     * Records the columns one analyzed wildcard selects, written as the
     * executed statement lists them, so that the statement reads the columns
     * this analysis resolved and a column the database gains later shifts no
     * value the generated mapper reads.
     *
     * <p>{@code qualified} is the source a {@code qualifier.*} names, every
     * column of whose own table it lists under that qualifier, the names a join
     * merged away from the source included, because PostgreSQL exposes each of
     * them there. A bare {@code *} is {@code null} instead and lists the
     * columns of its level's sources exactly as {@link #bareWildcardSources}
     * expands them: a join group's merged columns unqualified, because they
     * belong to no one source of the group, and every other column under the
     * name its own source exposes.
     *
     * <p>Every name is written as a delimited identifier, so a stored name of
     * any spelling reads the column it names and no keyword is read as one.
     */
    void recordWildcardColumns(
        Wildcards wildcards,
        ResTarget selectItem,
        Source qualified,
        List<Source> sources
    ) {
        List<String> columns = new ArrayList<>();

        if (qualified != null) {
            for (org.sqlcj.schema.Column column : qualified.table().columns()) {
                columns.add(qualifiedColumn(qualified, column));
            }
        } else {
            for (WildcardSource wildcardSource : bareWildcardSources(sources)) {
                for (org.sqlcj.schema.Column column : wildcardSource.columns()) {
                    columns.add(
                        wildcardSource.source().merged()
                            ? mergedWildcardColumn(column, sources)
                            : qualifiedColumn(wildcardSource.source(), column)
                    );
                }
            }
        }

        wildcards.record(selectItem, String.join(", ", columns));
    }

    /**
     * One column a wildcard lists, written under the name its source exposes,
     * which is the only name a qualified reference reads it through.
     */
    private String qualifiedColumn(Source source, org.sqlcj.schema.Column column) {
        return delimited(source.sqlName()) + "." + delimited(column.sqlName());
    }

    /**
     * One merged column a bare {@code *} lists, written unqualified, because
     * the join merged it away from every source of its group.
     *
     * <p>Another source of the same {@code FROM} clause may have a column of
     * that name, which PostgreSQL would read the unqualified name as ambiguous
     * between, so such a wildcard is rejected naming the fix of listing the
     * columns the query needs.
     */
    private String mergedWildcardColumn(
        org.sqlcj.schema.Column column,
        List<Source> sources
    ) {
        boolean ambiguous = sources.stream()
            .filter(source -> analyzer.sources.exposes(source, column.name()))
            .count() > 1;

        if (ambiguous) {
            throw new UnsupportedOperationException(
                AMBIGUOUS_MERGED_WILDCARD_COLUMN_REJECTION.formatted(column.name(), column.name())
            );
        }

        return delimited(column.sqlName());
    }

    /**
     * One name PostgreSQL stores, written as a delimited SQL identifier, with
     * each quote of the name itself doubled.
     */
    private String delimited(String storedName) {
        return '"' + storedName.replace("\"", "\"\"") + '"';
    }

    /**
     * Adds one wildcard of one source to the expanded columns and to the result
     * components: the source's columns in schema order, and one embedded row of
     * the source's table in its own position.
     *
     * <p>The embedded row holds the table's own columns with their declared
     * nullability, and the component itself is nullable when the source is
     * null-extended, which is where the absence of the whole row is recorded.
     * The expanded columns stay the columns a derived source exposes, so a
     * null-extended source still exposes every one of them as nullable.
     *
     * <p>A derived source has no row record, so it contributes its expanded
     * columns as result components too.
     */
    private void addWildcardColumns(
        List<org.sqlcj.schema.Column> columns,
        List<QueryColumn> resultColumns,
        Source source,
        Schema schema
    ) {
        List<org.sqlcj.schema.Column> sourceColumns = analyzer.sources.resolveAllColumns(source);

        columns.addAll(sourceColumns);

        if (embedsRow(source)) {
            resultColumns.add(
                QueryColumn.row(
                    source.name(),
                    source.nullable(),
                    source.rowTable(),
                    toQueryColumns(analyzer.sources.resolveRowColumns(source), schema)
                )
            );

            return;
        }

        resultColumns.addAll(toQueryColumns(sourceColumns, schema));
    }

    /**
     * Reports whether a wildcard of one source selects the complete row of a
     * table the package generates a row record for, which a derived source has
     * none of.
     */
    private boolean embedsRow(Source source) {
        return !source.derived();
    }

    /**
     * Reports whether a wildcard of one source returns the shared row record
     * itself rather than embedding it, which a null-extended source does not,
     * because its row may be absent and a result of its own records that.
     */
    private boolean returnsRow(Source source) {
        return embedsRow(source) && !source.nullable();
    }

    /**
     * Resolves one projection item that is not a wildcard into its single
     * column: a direct column, an aggregate this subset types, a call the
     * function catalogue types, an {@code EXISTS} of a subquery, an aliased
     * cast, an aliased JSON path that reads {@code text}, an aliased
     * {@code unnest} of an array column, an aliased literal or boolean
     * expression, or an aliased {@code ||} of text, {@code jsonb} element
     * access, arithmetic expression, {@code CASE}, or scalar subquery. Every other item is a computed
     * projection, which a cast states the type of.
     *
     * <p>A {@code COUNT} written with {@code FILTER (WHERE ...)}, which the
     * parser reports as a filtered analytic expression rather than a function
     * call, is the aggregate it counts as, so it is typed here beside the
     * plain call, and an {@code array_agg} of one column is the array
     * aggregate it collects, typed where no other aggregate rule types the
     * call.
     *
     * <p>A JSON path whose last step reads {@code text} is a nullable
     * {@code TEXT} column, because both text operators always return
     * {@code text}, and requires its alias exactly where a cast does, because
     * PostgreSQL names such a column {@code ?column?}.
     *
     * <p>A literal and a boolean expression are typed as PostgreSQL 16 types
     * them, so neither needs a cast, and each requires its alias exactly where
     * a cast does, because PostgreSQL names such a column {@code ?column?} as
     * well.
     *
     * <p>A {@code ||} of two operands of PostgreSQL's text category, a
     * {@code ->} or {@code #>} on a {@code jsonb} value, a {@code CASE} whose
     * results state one type, and a scalar subquery of one column are typed
     * from what the expressions inside them state, which is tried after every
     * other rule has left the item untyped, so a cast keeps its own type and
     * nullness over any of them. Each requires its alias exactly where a cast
     * does, and one whose own parts state no type stays a computed projection.
     *
     * <p>An {@code unnest} of an array column is that column's element type and
     * always nullable, because an element may be {@code NULL}, and requires its
     * alias exactly where a cast does, even though PostgreSQL names such a
     * column {@code unnest}.
     *
     * <p>A call of the function catalogue is typed by the catalogue from the
     * facts its arguments state, so a cast is not needed; a call the catalogue
     * types no result of stays a computed projection, and a cast over such a
     * call keeps the cast's own type and nullness.
     *
     * <p>An {@code EXISTS} of a subquery is a non-null {@code BOOLEAN} column,
     * because PostgreSQL defines the predicate as {@code true} or
     * {@code false} and never {@code NULL}, and its subquery is analyzed as
     * the predicate's own subquery is, as the level inside this one, so a
     * correlated reference and a placeholder inside it resolve there. An
     * {@code EXISTS} the parser reports around anything but the subquery
     * itself, such as {@code NOT EXISTS (...)} or
     * {@code EXISTS (...)::boolean}, is not this item and stays a computed
     * projection.
     *
     * <p>A cast is typed by the cast itself and is non-null only where its
     * operand is one this analysis knows to read no {@code NULL}, which it
     * resolves a direct operand against the levels in scope for.
     *
     * <p>An item the parser read as a date unit is a word it reserves standing
     * where a name was written, which is an alias written without {@code AS}
     * after it, so it is rejected naming that word rather than a cast.
     *
     * <p>A cast requires its alias only where {@code namesResultColumns} states
     * that this item names its own column, which a projection that names no
     * result column and a position a column list renames both state it does
     * not. An aggregate, a catalogue call, and an {@code EXISTS} take the name
     * PostgreSQL gives their column there instead, and each is recorded in
     * {@code implicitNames} for the projection to check that name once every
     * item of it has resolved.
     *
     * <p>An item no rule types is added to the missing types of the analysis,
     * and has no column.
     */
    private org.sqlcj.schema.Column resolveColumnItem(
        ResTarget selectItem,
        Analysis analysis,
        Scope scope,
        boolean namesResultColumns,
        List<ImplicitName> implicitNames
    ) {
        Node expression = selectItem.val();
        ScannedQuery scanned = scope.scanned();
        ItemAlias alias = ItemAlias.of(scanned, selectItem);

        ColumnRef selectedColumn = analyzer.sources.directColumn(expression);

        if (selectedColumn != null) {
            return selectedColumn(alias, analyzer.sources.resolveColumn(selectedColumn, scope));
        }

        if (expression instanceof FuncCall function && (isPlainCall(function) || isWindowCall(function))) {
            org.sqlcj.schema.Column aggregate = aggregateColumn(
                function,
                alias,
                scope,
                namesResultColumns,
                analysis
            );

            if (aggregate == null && isPlainCall(function)) {
                aggregate = arrayAggregateColumn(
                    function,
                    alias,
                    scope,
                    namesResultColumns
                );
            }

            if (aggregate != null) {
                recordImplicitAggregate(
                    implicitNames,
                    selectItem,
                    aggregate,
                    alias,
                    namesResultColumns,
                    scanned
                );

                return aggregate;
            }
        }

        if (expression instanceof FuncCall analytic && isFilteredCall(analytic)) {
            org.sqlcj.schema.Column filtered = filteredCountColumn(
                analytic,
                alias,
                scope,
                namesResultColumns
            );

            if (filtered != null) {
                recordImplicitAggregate(
                    implicitNames,
                    selectItem,
                    filtered,
                    alias,
                    namesResultColumns,
                    scanned
                );

                return filtered;
            }
        }

        org.sqlcj.schema.Column catalogued = catalogueColumn(
            expression,
            alias,
            analysis,
            scope,
            namesResultColumns,
            implicitNames
        );

        if (catalogued != null) {
            return catalogued;
        }

        if (expression instanceof FuncCall unnest) {
            org.sqlcj.schema.Column unnested = unnestColumn(
                unnest,
                alias,
                scope,
                namesResultColumns
            );

            if (unnested != null) {
                return unnested;
            }
        }

        if (expression instanceof TypeCast cast) {
            return castColumn(
                cast,
                alias,
                analysis.placeholders(),
                scope,
                namesResultColumns
            );
        }

        if (
            expression instanceof SubLink exists
                && exists.subLinkType() == SubLinkType.EXISTS_SUBLINK
        ) {
            analyzer.analyzePredicateSubquery(
                (SelectStmt) exists.subselect(),
                scope,
                analysis
            );

            String implicitName = namesResultColumns
                ? EXISTS_COLUMN_NAME
                : scanned.writtenGroup(exists);

            if (alias == null && namesResultColumns) {
                implicitNames.add(new ImplicitName(implicitName, EXISTS_ALIAS_REJECTION));
            }

            return new org.sqlcj.schema.Column(
                alias == null
                    ? implicitName
                    : alias.written(),
                ColumnType.BOOLEAN,
                false,
                null,
                null,
                false,
                false,
                aliasSqlName(alias, implicitName)
            );
        }

        if (
            expression instanceof A_Expr json
                && analyzer.placeholderResolver.readsJsonText(json)
        ) {
            return jsonTextColumn(json, alias, scope, namesResultColumns);
        }

        org.sqlcj.schema.Column typed = typedExpressionColumn(
            expression,
            alias,
            analysis,
            scope,
            namesResultColumns
        );

        if (typed != null) {
            return typed;
        }

        org.sqlcj.schema.Column inferred = inferredExpressionColumn(
            expression,
            alias,
            analysis,
            scope,
            namesResultColumns
        );

        if (inferred != null) {
            return inferred;
        }

        if (expression instanceof ParamRef placeholder) {
            analysis.missingTypes()
                .addParameter(
                    placeholder.number(),
                    analyzer.placeholderResolver.untypedPlaceholder(
                        analyzer.placeholderResolver.occurrenceOf(analysis.parsedSql(), placeholder),
                        analysis.parsedSql().parameters().names()
                    )
                );
        } else {
            analysis.missingTypes()
                .addItem(
                    COMPUTED_PROJECTION_REJECTION.formatted(
                        scanned.writtenGroup(expression),
                        castOperand(expression, scanned),
                        hintAlias(alias)
                    ),
                    typingPlaceholders(expression, scanned)
                );
        }

        return null;
    }

    /**
     * The placeholders whose types may be all one untyped item needs, which are
     * those inside it, and none for an item that needs a cast of its own
     * whatever they are.
     */
    private List<ParamRef> typingPlaceholders(Node expression, ScannedQuery scanned) {
        List<ParamRef> placeholders = new ArrayList<>();

        if (!needsOwnCast(expression, scanned)) {
            NodeWalk.walk(expression, node -> {
                if (node instanceof ParamRef placeholder) {
                    placeholders.add(placeholder);
                }
            });
        }

        return placeholders;
    }

    /**
     * Reports whether the type of one expression comes from a part whose type
     * sqlcj never knows, however its placeholders are typed: a call of another
     * function, an aggregate with {@code FILTER}, or another operator.
     */
    private boolean needsOwnCast(Node expression, ScannedQuery scanned) {
        if (expression instanceof FuncCall function) {
            String name = unqualifiedName(function, scanned);

            if ("count".equals(name)) {
                return false;
            }

            CatalogueCall call = catalogueCall(function, scanned);

            boolean typed = name != null && TYPED_AGGREGATES.contains(name) && function.aggFilter() == null
                || call != null
                    && analyzer.functionCatalogue.holds(
                        call.name(),
                        call.form(),
                        FunctionCatalogue.Reading.INFERRED
                    );

            return !typed
                || ARGUMENT_TYPED_FUNCTIONS.contains(name)
                    && function.args().stream().anyMatch(argument -> needsOwnCast(argument, scanned));
        }

        if (expression instanceof A_Expr operation && operation.kind() == A_Expr_Kind.AEXPR_NULLIF) {
            return needsOwnCast(operation.lexpr(), scanned);
        }

        if (expression instanceof A_Expr operation && operation.kind() == A_Expr_Kind.AEXPR_OP) {
            if (isArithmetic(operation) || isConcatenation(operation)) {
                return needsOwnCast(operation.lexpr(), scanned) || needsOwnCast(operation.rexpr(), scanned);
            }

            return !isJsonElementAccess(operation)
                && !analyzer.placeholderResolver.readsJsonText(operation)
                && !isBooleanExpression(operation)
                && !(operation.lexpr() == null && operation.rexpr() instanceof A_Const);
        }

        return resultNodes(expression).stream().anyMatch(result -> needsOwnCast(result, scanned));
    }

    /**
     * Reports whether one call is a plain function call, which writes neither a
     * {@code FILTER} condition nor an {@code OVER} window.
     */
    private boolean isPlainCall(FuncCall function) {
        return function.aggFilter() == null && function.over() == null;
    }

    /**
     * Reports whether one call writes an {@code OVER} window and no
     * {@code FILTER} condition. An aggregate written so keeps the type and the
     * nullness of its plain call, because a window without rows counts
     * {@code 0} and reads every other aggregate as {@code NULL}.
     */
    private boolean isWindowCall(FuncCall function) {
        return function.aggFilter() == null && function.over() != null;
    }

    /**
     * Reports whether one call writes a {@code FILTER} condition and no
     * {@code OVER} window, which is the filtered form of an aggregate.
     */
    private boolean isFilteredCall(FuncCall function) {
        return function.aggFilter() != null && function.over() == null;
    }

    /**
     * Records one resolved aggregate that took the name PostgreSQL gives its
     * column, which is every typed aggregate a projection that names the
     * result columns writes no alias on, so that the projection checks that
     * name against its other result columns.
     */
    private void recordImplicitAggregate(
        List<ImplicitName> implicitNames,
        ResTarget selectItem,
        org.sqlcj.schema.Column aggregate,
        ItemAlias alias,
        boolean namesResultColumns,
        ScannedQuery scanned
    ) {
        if (alias == null && namesResultColumns) {
            String written = scanned.writtenGroup(selectItem.val());

            implicitNames.add(
                new ImplicitName(
                    aggregate.name(),
                    AGGREGATE_ALIAS_REJECTION.formatted(written, written)
                )
            );
        }
    }

    /**
     * One computed projection as the cast that states its type writes its
     * operand: the expression as the query writes it, which a function call is
     * cast directly, and every other expression in parentheses, because
     * {@code ::} binds tighter than an operator the expression writes. A call
     * that the query writes as an operator, such as {@code AT TIME ZONE}, needs
     * them too, which the parser decides.
     */
    String castOperand(Node expression, ScannedQuery scanned) {
        String written = scanned.writtenGroup(expression);

        return isCallShaped(expression) && analyzer.sqlParser.readsAsCastOf(written, expression)
            ? written
            : "(" + written + ")";
    }

    /**
     * Reports whether one expression is written as a call, which a cast casts
     * directly, as against every other expression, which {@code ::} binds
     * tighter than and so needs parentheses around it.
     *
     * <p>A {@code FILTER} or {@code OVER} clause stands after the call's own
     * argument list, so a call that writes either is not cast directly.
     * PostgreSQL states {@code coalesce}, {@code greatest}, {@code least}, and
     * {@code nullif} as nodes of their own, which the query writes as calls all
     * the same.
     */
    private boolean isCallShaped(Node expression) {
        if (expression instanceof FuncCall call) {
            return call.aggFilter() == null && call.over() == null;
        }

        if (expression instanceof A_Expr operation) {
            return operation.kind() == A_Expr_Kind.AEXPR_NULLIF;
        }

        return expression instanceof CoalesceExpr || expression instanceof MinMaxExpr;
    }

    /**
     * The result alias a cast hint writes, which is the alias the query writes
     * as it spells it, and {@code <alias>} for the user to fill in where the
     * query writes none.
     */
    String hintAlias(ItemAlias alias) {
        return alias == null
            ? "<alias>"
            : alias.raw();
    }

    /**
     * Resolves one projected aggregate into its single result column, and
     * reports {@code null} for a function this rule types no result of, which
     * the computed-projection rejection then names as the query writes it.
     *
     * <p>A typed aggregate is an unqualified case-insensitive {@code COUNT},
     * {@code MIN}, {@code MAX}, {@code SUM}, or {@code AVG} of exactly one
     * argument, written with or without {@code DISTINCT} or {@code ALL}, so a
     * qualified name such as {@code pg_catalog.count(*)} and another function
     * are typed by no rule here. A caller decides which calls it hands over: a
     * projected one may write {@code OVER}, and a filtered {@code COUNT} is
     * typed by {@link #filteredCountColumn} instead.
     *
     * <p>A typed aggregate names its own result column, so it needs no alias:
     * the column takes the alias the query writes, and the name PostgreSQL
     * gives it, which is the aggregate's function name in lower case, where
     * the query writes none.
     *
     * <p>A {@code COUNT} is a non-null {@code BIGINT} of any argument, because
     * {@code count} returns {@code bigint} and counts {@code 0} rows rather
     * than none: a direct column resolves against the query's sources whether
     * or not its type is mapped, {@code COUNT(<source>.*)} resolves its
     * qualifier, and any other argument reaches the database as written. Only
     * {@code *} written with {@code DISTINCT} or {@code ALL} is left untyped,
     * because PostgreSQL's grammar admits {@code *} alone.
     *
     * <p>{@code MIN}, {@code MAX}, {@code SUM}, and {@code AVG} take one
     * direct, unsubscripted column of a mapped type and are nullable, because
     * each reads {@code NULL} over no row. {@code MIN} and {@code MAX} take the
     * column's own type, its enum type, its array spelling, and its
     * blank-padded spelling included; {@code SUM} and {@code AVG} take the type
     * PostgreSQL 16 defines for the column's scalar type. A column of any other
     * type is left untyped, because PostgreSQL defines no such aggregate for
     * it.
     *
     * <p>Where {@code analysis} is given, they also take an expression whose
     * type sqlcj knows, such as {@code sum(price * quantity)}, and a
     * {@code string_agg} is typed too. It is {@code null} where nothing is
     * required to resolve, and where a call keeps what it states without them.
     */
    org.sqlcj.schema.Column aggregateColumn(
        FuncCall function,
        ItemAlias alias,
        Scope scope,
        boolean namesResultColumns,
        Analysis analysis
    ) {
        String aggregate = unqualifiedName(function, scope.scanned());
        List<Node> arguments = function.args();

        if (aggregate != null && aggregate.equals("string_agg") && analysis != null) {
            return stringAggregateColumn(function, alias, scope, namesResultColumns, analysis);
        }

        if (aggregate == null || !function.aggOrder().isEmpty()) {
            return null;
        }

        if (aggregate.equals("count") && function.aggStar()) {
            return countedColumn(
                null,
                function.aggDistinct(),
                alias,
                implicitAggregateName(aggregate, function, namesResultColumns, scope.scanned()),
                scope
            );
        }

        if (arguments.size() != 1) {
            return null;
        }

        Node argument = arguments.get(0);
        String implicitName = implicitAggregateName(
            aggregate,
            function,
            namesResultColumns,
            scope.scanned()
        );

        if (aggregate.equals("count")) {
            return countedColumn(
                argument,
                function.aggDistinct(),
                alias,
                implicitName,
                scope
            );
        }

        boolean extremum = aggregate.equals("min") || aggregate.equals("max");

        Map<ColumnType, ColumnType> scalarTypes = switch (aggregate) {
            case "sum" -> SUM_TYPES;
            case "avg" -> AVERAGE_TYPES;
            default -> Map.of();
        };

        if (!extremum && scalarTypes.isEmpty()) {
            return null;
        }

        ColumnRef argumentColumn = analyzer.sources.directColumn(argument);

        org.sqlcj.schema.Column column;

        if (argumentColumn != null) {
            column = analyzer.sources.resolveColumn(argumentColumn, scope).column();
        } else {
            FunctionCatalogue.Argument fact = analysis == null
                ? FunctionCatalogue.Argument.untyped()
                : operandFact(argument, analysis, scope);

            if (fact.kind() != FunctionCatalogue.Kind.TYPED) {
                return null;
            }

            column = statedColumn(fact.type());
        }

        ColumnType type = analyzer.sources.requireSupportedType(column);

        if (extremum) {
            return column.array() || !UNORDERED_TYPES.contains(type)
                ? new org.sqlcj.schema.Column(
                    aggregateName(alias, implicitName),
                    extremumType(type, column.array()),
                    true,
                    null,
                    column.enumType(),
                    column.array(),
                    column.blankPadded(),
                    aliasSqlName(alias, implicitName),
                    null,
                    null,
                    column.elementDomain()
                )
                : null;
        }

        ColumnType aggregated = column.array()
            ? null
            : scalarTypes.get(type);

        return aggregated == null
            ? null
            : new org.sqlcj.schema.Column(
                aggregateName(alias, implicitName),
                aggregated,
                true,
                null,
                null,
                false,
                false,
                aliasSqlName(alias, implicitName)
            );
    }

    /**
     * Resolves a {@code string_agg} of a text into its single result column,
     * which is a nullable {@code TEXT}, because it reads {@code NULL} over no
     * row, and reports {@code null} for every other call.
     *
     * <p>The value has to state a type of PostgreSQL's text category, because a
     * {@code string_agg} of a {@code bytea} is defined too. The separator may be
     * a placeholder, which still needs a type of its own. {@code DISTINCT} and
     * an {@code ORDER BY} inside the call change no type, but PostgreSQL takes
     * neither with {@code OVER}.
     */
    private org.sqlcj.schema.Column stringAggregateColumn(
        FuncCall function,
        ItemAlias alias,
        Scope scope,
        boolean namesResultColumns,
        Analysis analysis
    ) {
        List<Node> arguments = function.args();

        if (
            arguments.size() != 2
                || function.over() != null && (function.aggDistinct() || !function.aggOrder().isEmpty())
        ) {
            return null;
        }

        FunctionCatalogue.Argument value = operandFact(arguments.get(0), analysis, scope);
        FunctionCatalogue.Argument separator = operandFact(arguments.get(1), analysis, scope);

        if (
            value.kind() != FunctionCatalogue.Kind.TYPED
                || !isTextOperand(value)
                || !isTextOperand(separator) && separator.kind() != FunctionCatalogue.Kind.PLACEHOLDER
        ) {
            return null;
        }

        String implicitName = implicitAggregateName(
            "string_agg",
            function,
            namesResultColumns,
            scope.scanned()
        );

        return new org.sqlcj.schema.Column(
            aggregateName(alias, implicitName),
            ColumnType.TEXT,
            true,
            null,
            null,
            false,
            false,
            aliasSqlName(alias, implicitName)
        );
    }

    /**
     * Resolves a projected {@code array_agg} of one column into its single
     * result column, and reports {@code null} for every other call, which the
     * computed-projection rejection then names as the query writes it.
     *
     * <p>The column is a nullable one-dimensional array of the collected
     * column's own type, its enum type and its blank-padded spelling included,
     * because {@code array_agg} reads {@code NULL} over no row. It keeps the
     * collected column's own override, which applies to its elements, and is named
     * as every other typed aggregate is: by its alias, and by the name
     * PostgreSQL gives it, {@code array_agg}, where the query writes none.
     *
     * <p>Only an unqualified case-insensitive {@code array_agg} of exactly one
     * direct, unsubscripted, non-array column is collected, written with or
     * without {@code DISTINCT}, {@code ALL}, or an {@code ORDER BY} inside the
     * call. An array column, which PostgreSQL collects into a multidimensional
     * array, a {@code BYTEA}, {@code JSON}, or {@code JSONB} column, an array
     * of which sqlcj maps no type of, a qualified name, another argument, and
     * the {@code FILTER} and {@code OVER} forms, which the parser reports as
     * expressions of their own, stay computed projections; a column of a type
     * the schema recorded without a mapping is rejected as a {@code MIN} of one
     * is, because the result takes its type from the column. The domain of the
     * collected column is kept as the array's element domain; see
     * {@link #requireReadableArrays}.
     */
    private org.sqlcj.schema.Column arrayAggregateColumn(
        FuncCall function,
        ItemAlias alias,
        Scope scope,
        boolean namesResultColumns
    ) {
        String name = unqualifiedName(function, scope.scanned());
        List<Node> arguments = function.args();

        if (name == null || !name.equals("array_agg") || arguments.size() != 1) {
            return null;
        }

        ColumnRef argumentColumn = analyzer.sources.directColumn(arguments.get(0));

        if (argumentColumn == null) {
            return null;
        }

        org.sqlcj.schema.Column column = analyzer.sources.resolveColumn(argumentColumn, scope).column();
        ColumnType type = analyzer.sources.requireSupportedType(column);

        if (column.array() || !analyzer.columnTypeMapping.isArrayElementType(type)) {
            return null;
        }

        String implicitName = implicitAggregateName(
            "array_agg",
            function,
            namesResultColumns,
            scope.scanned()
        );

        return new org.sqlcj.schema.Column(
            aggregateName(alias, implicitName),
            type,
            true,
            null,
            column.enumType(),
            true,
            column.blankPadded(),
            aliasSqlName(alias, implicitName),
            null,
            column.override(),
            column.domain()
        );
    }

    /**
     * Rejects a statement that returns an array of a domain over one of
     * {@link #ELEMENT_TYPES_READ_BY_NAME}, whose elements the driver cannot read.
     * Such an array works everywhere else in the statement, because only
     * PostgreSQL reads it there. {@code items} are the returned items as the
     * statement writes them, which for a set operation are those of its first
     * {@code SELECT}, because PostgreSQL takes the type from it.
     */
    void requireReadableArrays(
        List<Node> items,
        List<org.sqlcj.schema.Column> columns,
        ScannedQuery scanned
    ) {
        for (int index = 0; index < columns.size(); index++) {
            org.sqlcj.schema.Column column = columns.get(index);

            if (column.elementDomain() != null && ELEMENT_TYPES_READ_BY_NAME.contains(column.type())) {
                throw unreadableArray(itemAt(items, index, columns.size()), column, scanned);
            }
        }
    }

    private UnsupportedOperationException unreadableArray(
        ResTarget item,
        org.sqlcj.schema.Column column,
        ScannedQuery scanned
    ) {
        String elementType = analyzer.setOperationResolver.scalarSqlType(column);
        String name = NameChecker.shown(
            new NameScope.Name(column.name(), column.sqlName()),
            analyzer.sqlParser
        );

        if (item == null) {
            return new UnsupportedOperationException(
                DOMAIN_ARRAY_WILDCARD_REJECTION.formatted(name, column.elementDomain(), elementType)
            );
        }

        Node expression = item.val();
        ItemAlias alias = ItemAlias.of(scanned, item);
        String written = scanned.writtenGroup(expression);

        return new UnsupportedOperationException(
            DOMAIN_ARRAY_REJECTION.formatted(
                written,
                column.elementDomain(),
                analyzer.sqlParser.readsAsCastOf(written, expression)
                    ? written
                    : "(" + written + ")",
                elementType,
                alias == null && analyzer.sources.directColumn(expression) != null
                    ? name
                    : hintAlias(alias)
            )
        );
    }

    /**
     * The item that states one of {@code count} result columns, and {@code null}
     * for a column that a wildcard states. Items before the first wildcard are
     * counted from the start, and those after the last one from the end.
     */
    private ResTarget itemAt(List<Node> items, int index, int count) {
        int fromEnd = items.size() - (count - index);

        if (index < items.size() && items.subList(0, index + 1).stream().noneMatch(this::isWildcardItem)) {
            return (ResTarget) items.get(index);
        }

        return fromEnd >= 0
            && items.subList(fromEnd, items.size()).stream().noneMatch(this::isWildcardItem)
                ? (ResTarget) items.get(fromEnd)
                : null;
    }

    private boolean isWildcardItem(Node item) {
        return ((ResTarget) item).val() instanceof ColumnRef reference
            && analyzer.sources.directColumn(reference) == null;
    }

    /**
     * Resolves one projected {@code unnest} of an array column into its single
     * result column, which is that column's element type, its enum type and its
     * blank-padded spelling included, and always nullable, because an element of
     * the array may be {@code NULL}. Every other call reports {@code null} and
     * stays a computed projection.
     *
     * <p>The call is PostgreSQL's own one-part {@code unnest} of exactly one
     * positional argument, so a qualified call, a second argument, and the
     * {@code DISTINCT}, {@code ORDER BY}, {@code FILTER}, {@code OVER},
     * {@code *}, and {@code VARIADIC} forms each leave the item a computed
     * projection. The argument is a direct column that resolves against the
     * levels in scope as a selected column does, so an unknown or an ambiguous
     * reference is rejected there, while a cast, a placeholder, and every other
     * argument state no array column at all.
     *
     * <p>An element type the schema maps no Java type for is rejected as a
     * selected column of it is, and a non-array column leaves the item a
     * computed projection, because {@code unnest} expands no element of one.
     *
     * <p>PostgreSQL names such a column {@code unnest}, which the item itself
     * does not write, so the alias is required exactly where a catalogue call's
     * is and is rejected with the same diagnostic.
     */
    private org.sqlcj.schema.Column unnestColumn(
        FuncCall function,
        ItemAlias alias,
        Scope scope,
        boolean namesResultColumns
    ) {
        if (!isPlainUnnest(function)) {
            return null;
        }

        ColumnRef argument = analyzer.sources.directColumn(function.args().get(0));

        if (argument == null) {
            return null;
        }

        org.sqlcj.schema.Column column = analyzer.sources.resolveColumn(argument, scope).column();
        ColumnType type = analyzer.sources.requireSupportedType(column);

        if (!column.array()) {
            return null;
        }

        String written = scope.scanned().writtenGroup(function);

        if (alias == null && namesResultColumns) {
            throw new UnsupportedOperationException(
                QueryAnalyzer.FUNCTION_ALIAS_REJECTION.formatted(written, written)
            );
        }

        return new org.sqlcj.schema.Column(
            alias == null
                ? written
                : alias.written(),
            type,
            true,
            null,
            column.enumType(),
            false,
            column.blankPadded(),
            aliasSqlName(alias, written)
        );
    }

    /**
     * Reports whether one call is PostgreSQL's own {@code unnest} of one value,
     * which is the one-part name it stores the function under, written with
     * exactly one argument and with none of the forms that change what the call
     * expands: {@code DISTINCT}, {@code ORDER BY}, {@code FILTER}, {@code OVER},
     * {@code *}, and {@code VARIADIC}.
     */
    private boolean isPlainUnnest(FuncCall function) {
        return analyzer.builtinFunction(function).equals("unnest")
            && function.args().size() == 1
            && !function.aggDistinct()
            && function.aggOrder().isEmpty()
            && function.aggFilter() == null
            && function.over() == null
            && !function.aggStar()
            && !function.funcVariadic();
    }

    /**
     * The type of a {@code MIN} or {@code MAX} of one ordered column, which is
     * the column's own type except where PostgreSQL 16 defines the aggregate
     * over another type: a scalar {@code cidr} is compared as the
     * {@code inet} it converts to, so its extremum is an {@code inet}. An
     * array keeps its element type, because PostgreSQL orders the array itself.
     */
    private ColumnType extremumType(ColumnType type, boolean array) {
        return array
            ? type
            : EXTREMUM_TYPES.getOrDefault(type, type);
    }

    /**
     * Resolves a projected {@code COUNT} of one argument into its single result
     * column, and reports {@code null} for the one argument shape PostgreSQL
     * counts no rows of, a {@code *} written with {@code DISTINCT} or
     * {@code ALL}.
     *
     * <p>A direct column and the qualifier of {@code COUNT(<source>.*)} resolve
     * against the query's sources, which rejects a reference no source exposes,
     * while the type of a counted column is never read, so a column of an
     * unmapped type is counted too. Every other argument reaches the database
     * as written, as the operand of a cast projection does.
     *
     * <p>{@code quantified} states that the query writes {@code DISTINCT} before
     * the argument, {@code argument} is {@code null} for the {@code *} form, and
     * {@code implicitName} is the name the column takes where the query writes no
     * alias, so a plain and a filtered {@code COUNT} count one argument by the
     * same rules.
     */
    private org.sqlcj.schema.Column countedColumn(
        Node argument,
        boolean quantified,
        ItemAlias alias,
        String implicitName,
        Scope scope
    ) {
        if (argument == null) {
            if (quantified) {
                return null;
            }
        } else if (qualifiedWildcard(argument, scope.scanned()) != null) {
            analyzer.sources.findSource(scope, qualifiedWildcard(argument, scope.scanned()));
        } else {
            ColumnRef counted = analyzer.sources.directColumn(argument);

            if (counted != null) {
                analyzer.sources.resolveColumn(counted, scope);
            }
        }

        return new org.sqlcj.schema.Column(
            aggregateName(alias, implicitName),
            ColumnType.BIGINT,
            false,
            null,
            null,
            false,
            false,
            aliasSqlName(alias, implicitName)
        );
    }

    /**
     * Resolves a projected {@code COUNT} written with {@code FILTER (WHERE
     * ...)}, which the parser reports as a filtered analytic expression rather
     * than a function call, into its single result column, and reports
     * {@code null} for every other analytic expression, which the
     * computed-projection rejection then names as the query writes it.
     *
     * <p>The counted rows are the ones the condition keeps, so the column is
     * the non-null {@code BIGINT} a plain {@code COUNT} is, under its argument
     * rules and under its naming, while the condition itself is no result
     * expression and reaches the database as written.
     *
     * <p>Only an unqualified case-insensitive {@code count} of exactly one
     * argument is counted here, so a qualified name such as
     * {@code pg_catalog.count(*) FILTER (...)}, a second argument, which the
     * parser reports as the offset, a {@code FILTER} on another aggregate, and
     * the {@code OVER} forms are typed by no rule here.
     */
    org.sqlcj.schema.Column filteredCountColumn(
        FuncCall analytic,
        ItemAlias alias,
        Scope scope,
        boolean namesResultColumns
    ) {
        String name = unqualifiedName(analytic, scope.scanned());

        if (
            !isFilteredCall(analytic)
                || name == null
                || !name.equals("count")
                || !analytic.aggOrder().isEmpty()
                || countedArgumentCount(analytic) != 1
        ) {
            return null;
        }

        return countedColumn(
            analytic.aggStar()
                ? null
                : analytic.args().get(0),
            analytic.aggDistinct(),
            alias,
            implicitAggregateName("count", analytic, namesResultColumns, scope.scanned()),
            scope
        );
    }

    /**
     * The number of arguments one call counts, where the {@code *} form counts as
     * the one argument it writes.
     */
    private int countedArgumentCount(FuncCall function) {
        return function.aggStar()
            ? 1
            : function.args().size();
    }

    /**
     * The name a typed aggregate's result column takes, which is its alias,
     * written with or without {@code AS}, and {@code implicitName} where the
     * query writes no alias at all.
     */
    private String aggregateName(ItemAlias alias, String implicitName) {
        return alias == null
            ? implicitName
            : alias.written();
    }

    /**
     * The name a typed aggregate's result column takes where the query writes
     * no alias on it, which is also the name PostgreSQL stores for it, so a
     * derived source exposes the column and a wildcard of that source reads it
     * under this name.
     *
     * <p>Wherever the projection names the result columns, it is the name
     * PostgreSQL gives the column: the aggregate's own function name in lower
     * case, such as {@code count}. A projection that names no result column —
     * a branch of a set operation other than the leftmost, and a position a
     * column list on a {@code WITH} name renames — keeps the aggregate as the
     * query writes it as a name of its own.
     */
    private String implicitAggregateName(
        String aggregate,
        Node expression,
        boolean namesResultColumns,
        ScannedQuery scanned
    ) {
        return namesResultColumns
            ? aggregate
            : scanned.writtenGroup(expression);
    }

    /**
     * Resolves one projected call of the function catalogue into its single
     * result column, and reports {@code null} for every expression the
     * catalogue types no result of, which the computed-projection rejection then
     * names as the query writes it.
     *
     * <p>The call's own shape decides whether the catalogue reads it at all: a
     * plain call must be written unqualified, without {@code DISTINCT},
     * {@code ALL}, an {@code ORDER BY} inside the call, a named argument, or a
     * {@code *}, and a window call must be written with {@code OVER} and
     * without {@code FILTER} or {@code IGNORE NULLS}, so every other spelling
     * stays a computed projection. The arguments are the ones the query writes,
     * in order, which for {@code trim} are the characters and the string the
     * parser reports and for a window call are the read value, the offset, and
     * the default value.
     *
     * <p>A call needs no alias at all, because it takes the name PostgreSQL
     * gives its column, which {@link #catalogueColumnName} reads from the node
     * the catalogue typed. That name is checked once every item has resolved, so
     * a call whose name another column of this projection takes is recorded in
     * {@code implicitNames} rather than named here. A projection that names no
     * result column keeps the call as the query writes it as a name of its own,
     * as an aggregate does.
     */
    private org.sqlcj.schema.Column catalogueColumn(
        Node expression,
        ItemAlias alias,
        Analysis analysis,
        Scope scope,
        boolean namesResultColumns,
        List<ImplicitName> implicitNames
    ) {
        FunctionCatalogue.Result result = catalogueResult(expression, analysis, scope);

        if (result == null) {
            return null;
        }

        String written = scope.scanned().writtenGroup(expression);

        String implicitName = namesResultColumns
            ? catalogueColumnName(expression)
            : written;

        if (alias == null && namesResultColumns) {
            implicitNames.add(
                new ImplicitName(
                    implicitName,
                    QueryAnalyzer.FUNCTION_ALIAS_REJECTION.formatted(written, written)
                )
            );
        }

        FunctionCatalogue.ResultType type = result.type();

        return new org.sqlcj.schema.Column(
            alias == null
                ? implicitName
                : alias.written(),
            type.type(),
            !result.nonNull(),
            null,
            type.enumType(),
            type.array(),
            type.blankPadded(),
            aliasSqlName(alias, implicitName),
            null,
            null,
            type.elementDomain()
        );
    }

    /**
     * The name PostgreSQL 16 gives the column of one catalogue call, read from
     * the node the catalogue typed rather than from the query's own tokens,
     * because a call the grammar spells with its own keywords never writes that
     * name: {@code trim(x)} and {@code trim(BOTH ...)} are {@code btrim},
     * {@code trim(LEADING ...)} is {@code ltrim}, and
     * {@code trim(TRAILING ...)} is {@code rtrim}.
     *
     * <p>A {@code FuncCall} is named by the last part of the name PostgreSQL
     * stores it under, exactly as it is stored, which is the function's own name
     * for a plain and for a window call alike. {@code coalesce},
     * {@code greatest}, {@code least}, {@code nullif}, and
     * {@code CURRENT_DATE}, which the parser reports as nodes of their own,
     * are named by the function each of them is.
     *
     * <p>Only an expression {@link #catalogueCall} reads is named here, so the
     * one {@code A_Expr} this reaches is a {@code nullif} and the one
     * {@code SQLValueFunction} is a {@code CURRENT_DATE}.
     */
    private String catalogueColumnName(Node expression) {
        if (expression instanceof CoalesceExpr) {
            return "coalesce";
        }

        if (expression instanceof MinMaxExpr choice) {
            return choice.op() == MinMaxOp.IS_GREATEST
                ? "greatest"
                : "least";
        }

        if (expression instanceof A_Expr) {
            return "nullif";
        }

        if (expression instanceof SQLValueFunction value) {
            return currentTimeName(value);
        }

        List<Node> name = ((FuncCall) expression).funcname();

        return ((StringValue) name.get(name.size() - 1)).sval();
    }

    /**
     * Resolves one projected JSON path whose last step reads {@code text} into
     * its single result column, which is a nullable {@code TEXT}, because
     * {@code ->>} and {@code #>>} always return {@code text} and either may
     * read a key the document does not hold.
     *
     * <p>A direct column the path reads resolves against the query's sources as
     * a selected column does, so a reference no source exposes is rejected,
     * while its type is not read, because PostgreSQL rather than sqlcj checks
     * that the operator applies to it. Every other base and every key reaches
     * the database as written.
     *
     * <p>PostgreSQL names such a column {@code ?column?}, so the alias is
     * required exactly where a catalogue call's is and is rejected with the
     * same diagnostic, naming the path as the query writes it.
     */
    private org.sqlcj.schema.Column jsonTextColumn(
        A_Expr json,
        ItemAlias alias,
        Scope scope,
        boolean namesResultColumns
    ) {
        ColumnRef base = analyzer.sources.directColumn(json.lexpr());

        if (base != null) {
            analyzer.sources.resolveColumn(base, scope);
        }

        String written = scope.scanned().writtenGroup(json);

        if (alias == null && namesResultColumns) {
            throw new UnsupportedOperationException(
                QueryAnalyzer.FUNCTION_ALIAS_REJECTION.formatted(written, written)
            );
        }

        return new org.sqlcj.schema.Column(
            alias == null
                ? written
                : alias.written(),
            ColumnType.TEXT,
            true,
            null,
            null,
            false,
            false,
            aliasSqlName(alias, written)
        );
    }

    /**
     * Resolves one projected literal or boolean expression into its single
     * result column, and reports {@code null} for every other expression, which
     * the computed-projection rejection then names as the query writes it.
     *
     * <p>A literal carries the type PostgreSQL 16 reads it as and is non-null,
     * because a literal other than {@code NULL} is a value of its own. A bare
     * {@code NULL} states no type at all, so it stays a computed projection
     * that a cast states the type of.
     *
     * <p>A boolean expression is a {@code BOOLEAN} column, because PostgreSQL
     * returns {@code boolean} for each of these forms whichever operands they
     * are written on, and reads no {@code NULL} where
     * {@link #booleanReadsNoNull} states it.
     *
     * <p>Its operands are analyzed exactly as the same expression's are in a
     * {@code WHERE} clause: a placeholder compared with a column takes that
     * column's type, and a subquery is analyzed as the level inside this one,
     * so an item that PostgreSQL types as it types that predicate needs no cast
     * anywhere inside it either.
     *
     * <p>PostgreSQL names such a column {@code ?column?}, which names no
     * component of its own, so the alias is required exactly where a catalogue
     * call's is and is rejected with the same diagnostic, naming the item as the
     * query writes it.
     */
    private org.sqlcj.schema.Column typedExpressionColumn(
        Node expression,
        ItemAlias alias,
        Analysis analysis,
        Scope scope,
        boolean namesResultColumns
    ) {
        ColumnType literal = literalType(expression);

        if (literal == null && !isBooleanExpression(expression)) {
            return null;
        }

        String written = scope.scanned().writtenGroup(expression);

        if (alias == null && namesResultColumns) {
            throw new UnsupportedOperationException(
                QueryAnalyzer.FUNCTION_ALIAS_REJECTION.formatted(written, written)
            );
        }

        boolean nonNull = true;

        if (literal == null) {
            analyzer.placeholderResolver.resolveParameters(expression, scope, analysis);

            nonNull = booleanReadsNoNull(expression, analysis, scope);
        }

        return new org.sqlcj.schema.Column(
            alias == null
                ? written
                : alias.written(),
            literal == null
                ? ColumnType.BOOLEAN
                : literal,
            !nonNull,
            null,
            null,
            false,
            false,
            aliasSqlName(alias, written)
        );
    }

    /**
     * The type PostgreSQL 16 reads one projected literal as, and {@code null}
     * for every expression that is no typed literal.
     *
     * <p>An integer literal is the narrowest integer type that holds it, a
     * literal written with a decimal point or an exponent is {@code numeric}, a
     * string literal is {@code text}, which is what PostgreSQL resolves an
     * unknown literal to in a result, and {@code TRUE} and {@code FALSE} are
     * {@code boolean}. A number written with a leading {@code -} is the signed
     * constant PostgreSQL's grammar folds it into, so it is typed by the value
     * that constant holds.
     *
     * <p>A bare {@code NULL} and a bit-string literal state no type sqlcj maps,
     * so each stays a computed projection.
     */
    private ColumnType literalType(Node expression) {
        if (!(expression instanceof A_Const constant) || constant.isnull()) {
            return null;
        }

        if (constant.val() instanceof IntegerValue integer) {
            return integerType(BigInteger.valueOf(integer.ival()));
        }

        if (constant.val() instanceof FloatValue number) {
            return numberType(number.fval());
        }

        if (constant.val() instanceof BooleanValue) {
            return ColumnType.BOOLEAN;
        }

        return constant.val() instanceof StringValue
            ? ColumnType.TEXT
            : null;
    }

    /**
     * The type PostgreSQL 16 reads one projected number literal as, where it
     * reports the number as the text the query wrote: the narrowest integer
     * type that holds an integer spelling, and {@code numeric} for every other
     * spelling, such as one written with a decimal point or an exponent and an
     * integer past {@code int8}, which PostgreSQL reads as a {@code numeric}
     * too.
     */
    private ColumnType numberType(String written) {
        BigInteger value = integerValue(written);

        return value == null
            ? ColumnType.DECIMAL
            : integerType(value);
    }

    /**
     * The value one written number states as an integer, read as PostgreSQL 16
     * reads it — an optional sign, which its grammar folds into the constant, an
     * optional radix prefix of {@code 0x}, {@code 0o}, or {@code 0b}, and digits
     * a {@code _} may separate — and {@code null} for a spelling that states no
     * integer at all, such as one written with a decimal point or an exponent.
     *
     * <p>PostgreSQL has read the spelling already, so only a number its own
     * grammar accepts reaches here, and a {@code _} stands between digits alone.
     */
    private BigInteger integerValue(String written) {
        String digits = written;
        boolean negated = digits.startsWith("-");

        if (negated || digits.startsWith("+")) {
            digits = digits.substring(1);
        }

        int radix = 10;

        if (digits.length() > 2 && digits.charAt(0) == '0') {
            radix = switch (Character.toLowerCase(digits.charAt(1))) {
                case 'x' -> 16;
                case 'o' -> 8;
                case 'b' -> 2;
                default -> 10;
            };

            if (radix != 10) {
                digits = digits.substring(2);
            }
        }

        try {
            BigInteger value = new BigInteger(digits.replace("_", ""), radix);

            return negated
                ? value.negate()
                : value;
        } catch (NumberFormatException noInteger) {
            return null;
        }
    }

    /**
     * Reports whether one expression is a form PostgreSQL 16 returns a
     * {@code boolean} for, which its own node states rather than the operands it
     * is written on.
     *
     * <p>These are a null test, an {@code AND}, {@code OR}, or {@code NOT}, an
     * {@code EXISTS}, {@code ANY}, or {@code ALL} subquery, which also states
     * {@code IN (SELECT ...)}, a binary operator expression of an operator that
     * returns a {@code boolean}, an {@code ANY} or {@code ALL} comparison with
     * an array, and the kinds PostgreSQL states of their own:
     * {@code IS [NOT] DISTINCT FROM}, {@code [NOT] IN}, {@code [NOT] LIKE} and
     * {@code ILIKE}, and {@code BETWEEN}. Every other form, {@code SIMILAR TO}
     * and {@code IS [NOT] TRUE} included, stays a computed projection.
     */
    private boolean isBooleanExpression(Node expression) {
        if (expression instanceof NullTest || expression instanceof BoolExpr) {
            return true;
        }

        if (expression instanceof SubLink subquery) {
            return BOOLEAN_SUBQUERIES.contains(subquery.subLinkType());
        }

        if (!(expression instanceof A_Expr operation)) {
            return false;
        }

        String operator = analyzer.placeholderResolver.operatorName(operation);

        return switch (operation.kind()) {
            case AEXPR_OP -> operation.lexpr() != null
                && operation.rexpr() != null
                && BOOLEAN_OPERATORS.contains(operator);
            case AEXPR_OP_ANY, AEXPR_OP_ALL -> QUANTIFIED_OPERATORS.contains(operator);
            default -> BOOLEAN_EXPRESSION_KINDS.contains(operation.kind());
        };
    }

    /**
     * Reports whether one projected boolean expression reads no {@code NULL},
     * so that the column it resolves to is non-null.
     *
     * <p>A null test, an {@code IS [NOT] DISTINCT FROM}, and an {@code EXISTS}
     * read none, because PostgreSQL defines each as {@code true} or
     * {@code false} and never {@code NULL}. An {@code ANY} or {@code ALL}
     * comparison and an {@code ANY} or {@code ALL} subquery are nullable
     * however their operands read, because an element or a row of theirs may be
     * {@code NULL}.
     *
     * <p>Every other form reads no {@code NULL} exactly where each of its
     * operands does, as {@link #booleanOperandReadsNoNull} states it. The
     * operands are read whichever nullness the form itself states, so a direct
     * column written in any of them resolves against the levels in scope there.
     */
    private boolean booleanReadsNoNull(Node expression, Analysis analysis, Scope scope) {
        if (isLeftOut(expression, scope)) {
            return false;
        }

        if (expression instanceof SubLink subquery) {
            return subquery.subLinkType() == SubLinkType.EXISTS_SUBLINK;
        }

        boolean operandsReadNoNull = true;

        for (Node operand : booleanOperands(expression)) {
            operandsReadNoNull &= booleanOperandReadsNoNull(operand, analysis, scope);
        }

        if (expression instanceof NullTest) {
            return true;
        }

        if (expression instanceof A_Expr operation) {
            A_Expr_Kind kind = operation.kind();

            if (kind == A_Expr_Kind.AEXPR_DISTINCT || kind == A_Expr_Kind.AEXPR_NOT_DISTINCT) {
                return true;
            }

            if (kind == A_Expr_Kind.AEXPR_OP_ANY || kind == A_Expr_Kind.AEXPR_OP_ALL) {
                return false;
            }
        }

        return operandsReadNoNull;
    }

    /**
     * The operands one boolean expression reads, which are the arguments of an
     * {@code AND}, {@code OR}, or {@code NOT}, the tested value of a null test,
     * and the two sides of every operator expression, where a side PostgreSQL
     * states as a list — the items of an {@code IN} list and the two bounds of
     * a {@code BETWEEN} — contributes each of its own items.
     */
    private List<Node> booleanOperands(Node expression) {
        if (expression instanceof BoolExpr predicate) {
            return predicate.args();
        }

        List<Node> operands = new ArrayList<>();

        if (expression instanceof NullTest isNull) {
            addBooleanOperand(operands, isNull.arg());

            return operands;
        }

        if (expression instanceof A_Expr operation) {
            addBooleanOperand(operands, operation.lexpr());
            addBooleanOperand(operands, operation.rexpr());
        }

        return operands;
    }

    /** Adds one operand of a boolean expression, a list of them flattened. */
    private void addBooleanOperand(List<Node> operands, Node operand) {
        if (operand instanceof NodeList list) {
            operands.addAll(list.items());

            return;
        }

        if (operand != null) {
            operands.add(operand);
        }
    }

    /**
     * Reports whether one operand of a projected boolean expression reads no
     * {@code NULL}.
     *
     * <p>An operand reads none where the facts a catalogue argument states say
     * so — a {@code NOT NULL} column of a source no join null-extends, a
     * literal other than {@code NULL}, a cast whose operand reads none, an
     * uncast placeholder whose parameter the query does not test for null, and
     * a non-null catalogue call or aggregate — and where it is a nested literal
     * or boolean expression that reads none. Every other operand is read as
     * nullable, because nothing here states what it returns.
     *
     * <p>A direct column resolves against the levels in scope exactly as a
     * selected column does, so an unknown or an ambiguous reference written in
     * any operand is rejected there.
     */
    private boolean booleanOperandReadsNoNull(Node operand, Analysis analysis, Scope scope) {
        if (operand == null) {
            return false;
        }

        if (isBooleanExpression(operand)) {
            return booleanReadsNoNull(operand, analysis, scope);
        }

        return argumentFact(operand, analysis, scope).nonNull();
    }

    /**
     * Resolves one projected item this subset types from what the expressions
     * inside it state — a {@code ||} of text, a {@code jsonb} element access,
     * arithmetic, a {@code CASE}, or a scalar subquery — into its single result column, and
     * reports {@code null} for every other expression and for one of these forms
     * whose own parts state no type, which the computed-projection rejection
     * then names as the query writes it.
     *
     * <p>The type is resolved before the alias is required, so an item this
     * subset types no result of says why rather than that it is unnamed, and the
     * alias itself is required exactly where a catalogue call's is, because
     * PostgreSQL names such a column {@code ?column?}, {@code case}, or the
     * inner column's own name, none of which the item writes.
     */
    private org.sqlcj.schema.Column inferredExpressionColumn(
        Node expression,
        ItemAlias alias,
        Analysis analysis,
        Scope scope,
        boolean namesResultColumns
    ) {
        FunctionCatalogue.Result result = inferredExpressionResult(expression, analysis, scope);

        if (result == null) {
            return null;
        }

        String written = scope.scanned().writtenGroup(expression);

        if (alias == null && namesResultColumns) {
            throw new UnsupportedOperationException(
                QueryAnalyzer.FUNCTION_ALIAS_REJECTION.formatted(written, written)
            );
        }

        FunctionCatalogue.ResultType type = result.type();

        return new org.sqlcj.schema.Column(
            alias == null
                ? written
                : alias.written(),
            type.type(),
            !result.nonNull(),
            null,
            type.enumType(),
            type.array(),
            type.blankPadded(),
            aliasSqlName(alias, written),
            null,
            null,
            type.elementDomain()
        );
    }

    /**
     * The type and the nullness one of these forms states, and {@code null} for
     * every other expression and for one of them whose own parts state no type.
     *
     * <p>Each form is read from the node PostgreSQL states it as, so the query's
     * own text decides none of them: a {@code ||}, a {@code jsonb} element
     * access, and arithmetic are operator expressions of their own operator, a
     * {@code CASE} is PostgreSQL's own {@code CaseExpr}, and a scalar subquery is a subquery
     * link that reads one value. {@code ARRAY(SELECT ...)} is a link of its own
     * kind, so it stays a computed projection.
     */
    private FunctionCatalogue.Result inferredExpressionResult(
        Node expression,
        Analysis analysis,
        Scope scope
    ) {
        if (expression instanceof A_Expr operation && isConcatenation(operation)) {
            return concatenationResult(operation, analysis, scope);
        }

        if (expression instanceof A_Expr element && isJsonElementAccess(element)) {
            return jsonElementResult(element, analysis, scope);
        }

        if (expression instanceof A_Expr arithmetic && isArithmetic(arithmetic)) {
            return arithmeticResult(arithmetic, analysis, scope);
        }

        if (expression instanceof CaseExpr conditional) {
            return caseResult(conditional, analysis, scope);
        }

        return expression instanceof SubLink subquery
            && subquery.subLinkType() == SubLinkType.EXPR_SUBLINK
                ? scalarSubqueryResult(subquery, analysis, scope)
                : null;
    }

    /**
     * Reports whether one operator expression concatenates two written
     * operands, which is the one-part operator {@code ||} PostgreSQL stores for
     * its own concatenation. A quoted {@code OPERATOR(...)} names its schema as
     * a part of its own, so it is no such operator.
     */
    private boolean isConcatenation(A_Expr operation) {
        return operation.kind() == A_Expr_Kind.AEXPR_OP
            && operation.lexpr() != null
            && operation.rexpr() != null
            && analyzer.placeholderResolver.operatorName(operation).equals("||");
    }

    /**
     * The result one projected {@code ||} states, which is a {@code TEXT}
     * column, because PostgreSQL 16 concatenates two operands of its text
     * category as {@code text}, and reads no {@code NULL} exactly where both of
     * its operands read none.
     *
     * <p>Both operands must be of that category, which a scalar {@code text},
     * {@code varchar}, or {@code citext} and an untyped literal are, so an
     * operand of another type, such as a number or an array, and an uncast
     * placeholder each leave the item a computed projection: PostgreSQL
     * concatenates an array as an array and converts a number by a rule this
     * subset does not state.
     */
    private FunctionCatalogue.Result concatenationResult(
        A_Expr operation,
        Analysis analysis,
        Scope scope
    ) {
        // Both are read first, because reading one types the placeholders inside it.
        FunctionCatalogue.Argument left = operandFact(operation.lexpr(), analysis, scope);
        FunctionCatalogue.Argument right = operandFact(operation.rexpr(), analysis, scope);

        return isTextOperand(left) && isTextOperand(right)
            ? new FunctionCatalogue.Result(
                new FunctionCatalogue.ResultType(ColumnType.TEXT),
                left.nonNull() && right.nonNull()
            )
            : null;
    }

    /**
     * Reports whether one operand of a {@code ||} is of PostgreSQL's text
     * category, which a scalar column or expression of one of its mapped types
     * and an untyped literal — a string literal or {@code NULL} — are, and an
     * array of any of them is not.
     */
    private boolean isTextOperand(FunctionCatalogue.Argument fact) {
        if (fact.kind() == FunctionCatalogue.Kind.LITERAL) {
            return true;
        }

        if (fact.kind() != FunctionCatalogue.Kind.TYPED) {
            return false;
        }

        FunctionCatalogue.ResultType type = fact.type();

        return !type.array() && TEXT_CONCATENATION_TYPES.contains(type.type());
    }

    /**
     * Reports whether one operator expression calculates with two written
     * operands, which is one of the one-part operators {@link Arithmetic}
     * reads. A quoted {@code OPERATOR(...)} names its schema as a part of its
     * own, so it is no such operator.
     */
    private boolean isArithmetic(A_Expr operation) {
        return operation.kind() == A_Expr_Kind.AEXPR_OP
            && operation.lexpr() != null
            && operation.rexpr() != null
            && Arithmetic.isOperator(analyzer.placeholderResolver.operatorName(operation));
    }

    /**
     * The result one projected arithmetic expression states, whose type
     * {@link Arithmetic} reads from the types of its operands, and which reads
     * no {@code NULL} exactly where both of its operands read none.
     *
     * <p>An operand of no type, an array, an untyped literal such as
     * {@code '1 day'}, and an uncast placeholder each leave the item a computed
     * projection, because PostgreSQL chooses the operator by a rule this subset
     * does not state then.
     */
    private FunctionCatalogue.Result arithmeticResult(
        A_Expr operation,
        Analysis analysis,
        Scope scope
    ) {
        FunctionCatalogue.Argument left = operandFact(operation.lexpr(), analysis, scope);
        FunctionCatalogue.Argument right = operandFact(operation.rexpr(), analysis, scope);

        if (!isScalar(left) || !isScalar(right)) {
            return null;
        }

        ColumnType type = Arithmetic.result(
            analyzer.placeholderResolver.operatorName(operation),
            left.type().type(),
            right.type().type()
        );

        return type == null
            ? null
            : new FunctionCatalogue.Result(
                new FunctionCatalogue.ResultType(type),
                left.nonNull() && right.nonNull()
            );
    }

    /** Reports whether one operand states a type that is no array. */
    private boolean isScalar(FunctionCatalogue.Argument fact) {
        return fact.kind() == FunctionCatalogue.Kind.TYPED && !fact.type().array();
    }

    /**
     * Reports whether one operator expression reads one element of a
     * {@code jsonb} value, which is the one-part operator {@code ->} or
     * {@code #>} PostgreSQL stores for its own key, index, and path access,
     * written on two operands. A quoted {@code OPERATOR(...)} names its schema
     * as a part of its own, so it is no such operator.
     */
    private boolean isJsonElementAccess(A_Expr operation) {
        return operation.kind() == A_Expr_Kind.AEXPR_OP
            && operation.lexpr() != null
            && operation.rexpr() != null
            && JSON_ELEMENT_OPERATORS.contains(
                analyzer.placeholderResolver.operatorName(operation)
            );
    }

    /**
     * The result one projected {@code ->} or {@code #>} states, which is a
     * nullable {@code JSONB} column, because PostgreSQL 16 returns
     * {@code jsonb} for either operator on a {@code jsonb} value and reads
     * {@code NULL} for a key, an index, or a path the document does not hold.
     *
     * <p>The left operand must state a scalar {@code jsonb}, by the facts a
     * {@code ||} operand states, which a {@code jsonb} column, a cast to
     * {@code jsonb}, and a nested {@code ->} or {@code #>} each do. A
     * {@code json} operand, which PostgreSQL types {@code json}, a text operand
     * such as a {@code ->>} path, an operand of no type, a literal, and an
     * uncast placeholder each leave the item a computed projection.
     *
     * <p>The key, the index, and the path reach the database as written, as a
     * {@code ->>} key does, so nothing at all is read from the right operand and
     * an uncast placeholder written there keeps needing a cast.
     */
    private FunctionCatalogue.Result jsonElementResult(
        A_Expr operation,
        Analysis analysis,
        Scope scope
    ) {
        return isJsonbOperand(operandFact(operation.lexpr(), analysis, scope))
            ? new FunctionCatalogue.Result(
                new FunctionCatalogue.ResultType(ColumnType.JSONB),
                false
            )
            : null;
    }

    /**
     * Reports whether one operand of a {@code ->} or a {@code #>} is the scalar
     * {@code jsonb} value either operator reads an element of. An untyped
     * literal, an uncast placeholder, an operand of no type, and an array of
     * {@code jsonb} state no such value.
     */
    private boolean isJsonbOperand(FunctionCatalogue.Argument fact) {
        if (fact.kind() != FunctionCatalogue.Kind.TYPED) {
            return false;
        }

        FunctionCatalogue.ResultType type = fact.type();

        return !type.array() && type.type() == ColumnType.JSONB;
    }

    /**
     * The result one projected {@code CASE} states, and {@code null} where its
     * results state no single type.
     *
     * <p>PostgreSQL resolves the type of a {@code CASE} over its {@code ELSE}
     * result first and then each {@code THEN} result as the query writes it, so
     * the results are read in that order and resolved pairwise by the rules a
     * set operation's column follows. An untyped literal — a string literal or
     * {@code NULL} — takes no part in that resolution, because PostgreSQL
     * resolves it to the type the other results state, and a {@code CASE} of
     * such literals alone is {@code text}, which is what PostgreSQL resolves an
     * unknown result to. A result of no type and an uncast placeholder result
     * each leave the item a computed projection, as does a pair those rules
     * resolve to no single type.
     *
     * <p>The {@code CASE} reads {@code NULL} where any result does and where it
     * writes no {@code ELSE} at all, because an unmatched row reads such a
     * {@code CASE} as {@code NULL}.
     *
     * <p>A searched {@code CASE} states each of its conditions as the same
     * expression in a {@code WHERE} clause states it, so a placeholder written
     * in one takes the type that condition states for it. The operand and the
     * compared values of a simple {@code CASE} reach the database as written,
     * as a cast projection's operand does.
     */
    private FunctionCatalogue.Result caseResult(
        CaseExpr conditional,
        Analysis analysis,
        Scope scope
    ) {
        Node defaultResult = conditional.defresult();

        List<Node> results = new ArrayList<>();

        if (defaultResult != null) {
            results.add(defaultResult);
        }

        for (Node when : conditional.args()) {
            results.add(((CaseWhen) when).result());
        }

        // Every part is read first, because reading one types the placeholders inside
        // it.
        if (conditional.arg() == null) {
            for (Node when : conditional.args()) {
                analyzer.placeholderResolver.resolveParameters(
                    ((CaseWhen) when).expr(),
                    scope,
                    analysis
                );
            }
        }

        List<FunctionCatalogue.Argument> facts = new ArrayList<>();

        for (Node result : results) {
            facts.add(operandFact(result, analysis, scope));
        }

        org.sqlcj.schema.Column resolved = null;
        boolean nonNull = defaultResult != null;

        for (FunctionCatalogue.Argument fact : facts) {
            if (
                fact.kind() == FunctionCatalogue.Kind.UNTYPED
                    || fact.kind() == FunctionCatalogue.Kind.PLACEHOLDER
            ) {
                return null;
            }

            nonNull &= fact.nonNull();

            if (fact.kind() != FunctionCatalogue.Kind.TYPED) {
                continue;
            }

            org.sqlcj.schema.Column stated = statedColumn(fact.type());

            resolved = resolved == null
                ? stated
                : analyzer.setOperationResolver.resolveCommonColumnType(resolved, stated);

            if (resolved == null) {
                return null;
            }
        }

        return new FunctionCatalogue.Result(
            resolved == null
                ? new FunctionCatalogue.ResultType(ColumnType.TEXT)
                : new FunctionCatalogue.ResultType(
                    resolved.type(),
                    resolved.enumType(),
                    resolved.array(),
                    resolved.blankPadded(),
                    resolved.elementDomain()
                ),
            nonNull
        );
    }

    /**
     * One type stated as a result column, so that the rules a set operation's
     * column resolves by read it. Only the type facts of such a column are read
     * there, so the name and the nullability state nothing.
     */
    private org.sqlcj.schema.Column statedColumn(FunctionCatalogue.ResultType type) {
        return new org.sqlcj.schema.Column(
            "result",
            type.type(),
            false,
            null,
            type.enumType(),
            type.array(),
            type.blankPadded(),
            null,
            null,
            null,
            type.elementDomain()
        );
    }

    /**
     * The result one projected scalar subquery states, which is the one column
     * its own {@code SELECT} returns, its enum type and its array and
     * blank-padded spellings included, and always nullable, because a subquery
     * that returns no row reads as {@code NULL}. A subquery that returns any
     * other number of columns states no single value, so the item stays a
     * computed projection, as PostgreSQL rejects it too.
     *
     * <p>The subquery is analyzed once, as the level inside the item's own,
     * against the common table expressions in scope around it, so a correlated
     * reference and a placeholder inside it resolve there and an item inside it
     * that no rule types is rejected by its own diagnostic. It names no result
     * column of the analyzed query, because PostgreSQL names the item's column
     * after the subquery's own column rather than after an alias written inside
     * it.
     */
    private FunctionCatalogue.Result scalarSubqueryResult(
        SubLink subquery,
        Analysis analysis,
        Scope scope
    ) {
        AnalyzedSelect analyzed = analyzer.analyzeNestedSelect(
            (SelectStmt) subquery.subselect(),
            analysis,
            scope.commonTableExpressions(),
            0,
            scope,
            false
        );

        List<org.sqlcj.schema.Column> columns = analyzed.columns();

        if (columns.size() != 1) {
            return null;
        }

        org.sqlcj.schema.Column column = columns.get(0);

        return new FunctionCatalogue.Result(
            new FunctionCatalogue.ResultType(
                column.type(),
                column.enumType(),
                column.array(),
                column.blankPadded(),
                column.elementDomain()
            ),
            false
        );
    }

    /**
     * The facts one operand of a {@code ||} or of arithmetic and one result of a
     * {@code CASE} state, which are the facts a catalogue argument states with
     * four exceptions.
     *
     * <p>A nested {@code ||}, arithmetic expression, {@code CASE}, or scalar
     * subquery states what its own rule resolves for it. An aggregate written
     * with {@code OVER} states what the same projected aggregate does. A nested boolean expression is a
     * {@code BOOLEAN}, whose placeholders resolve as the same expression's do in
     * a {@code WHERE} clause and whose nullness is the one a projected boolean
     * expression carries. A number or a boolean literal states the type a
     * projected literal of that spelling carries, which reads a radix prefix and
     * the {@code _} between digits as PostgreSQL reads them.
     *
     * <p>Every other operand states what a catalogue argument of it states, so a
     * string literal and {@code NULL} are untyped literals, an uncast
     * placeholder is one, and a column, a cast, a catalogue call, and an
     * aggregate each carry their own type and nullness.
     */
    private FunctionCatalogue.Argument operandFact(
        Node operand,
        Analysis analysis,
        Scope scope
    ) {
        FunctionCatalogue.Argument inferred = inferredFact(operand, analysis, scope);

        if (inferred != null) {
            return inferred;
        }

        if (
            operand instanceof A_Const constant
                && !constant.isnull()
                && !(constant.val() instanceof StringValue)
        ) {
            ColumnType literal = literalType(constant);

            if (literal != null) {
                return FunctionCatalogue.Argument.typed(
                    new FunctionCatalogue.ResultType(literal),
                    true
                );
            }
        }

        return argumentFact(
            operand,
            analysis,
            scope,
            true,
            FunctionCatalogue.Reading.INFERRED,
            false
        );
    }

    /**
     * The facts one expression states that is neither a call nor a value: a
     * {@code ||}, arithmetic, a {@code jsonb} element, a {@code CASE}, a scalar
     * subquery, an aggregate with {@code OVER}, or a boolean expression, and
     * {@code null} for every other one and for one whose parts state no type.
     */
    private FunctionCatalogue.Argument inferredFact(
        Node expression,
        Analysis analysis,
        Scope scope
    ) {
        return analysis.inferredFacts()
            .of(expression, scope, () -> {
                try {
                    return readInferredFact(expression, analysis, scope);
                } catch (IllegalArgumentException e) {
                    if (readsUnlistedReference(expression, scope)) {
                        return null;
                    }

                    throw e;
                }
            });
    }

    /**
     * Whether one expression reads, outside a subquery, a reference no source
     * lists as a column. The names are checked before, so this is a system
     * column or a whole row, which has no type here.
     */
    private boolean readsUnlistedReference(Node expression, Scope scope) {
        if (expression instanceof SubLink) {
            return false;
        }

        ColumnRef column = analyzer.sources.directColumn(expression);

        return column != null
            ? analyzer.sources.lookupColumn(column, scope).isEmpty()
            : NodeWalk.children(expression).stream().anyMatch(child -> readsUnlistedReference(child, scope));
    }

    private FunctionCatalogue.Argument readInferredFact(
        Node operand,
        Analysis analysis,
        Scope scope
    ) {
        FunctionCatalogue.Result nested = inferredExpressionResult(operand, analysis, scope);

        if (nested != null) {
            return FunctionCatalogue.Argument.typed(
                nested.type(),
                nested.nonNull() && !isLeftOut(operand, scope)
            );
        }

        if (
            operand instanceof FuncCall function
                && isWindowCall(function)
                && !leavesAggregateUntyped(function, scope, true)
        ) {
            org.sqlcj.schema.Column aggregate = aggregateColumn(function, null, scope, false, analysis);

            if (aggregate != null) {
                return typedFact(aggregate, !aggregate.nullable());
            }
        }

        if (isBooleanExpression(operand)) {
            analyzer.placeholderResolver.resolveParameters(operand, scope, analysis);

            return FunctionCatalogue.Argument.typed(
                new FunctionCatalogue.ResultType(ColumnType.BOOLEAN),
                booleanReadsNoNull(operand, analysis, scope)
            );
        }

        return null;
    }

    /**
     * The result the catalogue states for one expression, and {@code null} for
     * an expression that writes no catalogue call and for a call the catalogue
     * types no result of.
     *
     * <p>The called name is read before any argument is, so the arguments of a
     * call the catalogue does not hold are never resolved and such a call keeps
     * the rejection it has without this catalogue.
     */
    private FunctionCatalogue.Result catalogueResult(
        Node expression,
        Analysis analysis,
        Scope scope
    ) {
        return catalogueResult(expression, analysis, scope, true);
    }

    /**
     * The result the catalogue states for one expression, resolving its
     * arguments' references as {@code resolving} requires.
     *
     * <p>The call is read in the catalogue's earlier reading first, with the
     * added functions unread at every depth beneath it, a cast operand included,
     * and in each later reading only where that states no result at all. So a
     * call the earlier functions type keeps exactly the result and the nullness
     * it had before the added ones, and an added function is read only where
     * nothing was read before, such as the {@code nullif} inside
     * {@code coalesce(nullif(nickname, ''), 'none')}. The first two readings
     * record nothing in the analysis, and the inferring one reads an expression
     * that types a parameter once, so reading a call again states what reading
     * it once states.
     */
    private FunctionCatalogue.Result catalogueResult(
        Node expression,
        Analysis analysis,
        Scope scope,
        boolean resolving
    ) {
        return catalogueResult(expression, analysis, scope, resolving, FunctionCatalogue.Reading.INFERRED);
    }

    /**
     * The result the first of the catalogue's readings states for one
     * expression, up to the given one. The inferring reading types parameters
     * and requires its references to resolve, so the operand of a cast is never
     * read in it.
     */
    private FunctionCatalogue.Result catalogueResult(
        Node expression,
        Analysis analysis,
        Scope scope,
        boolean resolving,
        FunctionCatalogue.Reading last
    ) {
        for (FunctionCatalogue.Reading reading : FunctionCatalogue.Reading.values()) {
            if (reading == FunctionCatalogue.Reading.INFERRED && !resolving) {
                return null;
            }

            FunctionCatalogue.Result result = readCatalogueResult(
                expression,
                analysis,
                scope,
                resolving,
                reading
            );

            if (result != null || reading == last) {
                return result;
            }
        }

        return null;
    }

    /**
     * The result the catalogue states for one expression in one reading of its
     * functions, which every argument of the call is read in as well.
     */
    private FunctionCatalogue.Result readCatalogueResult(
        Node expression,
        Analysis analysis,
        Scope scope,
        boolean resolving,
        FunctionCatalogue.Reading reading
    ) {
        CatalogueCall call = catalogueCall(expression, scope.scanned());

        if (
            call == null
                || !analyzer.functionCatalogue.holds(call.name(), call.form(), reading)
        ) {
            return null;
        }

        if (isRangeBound(call, analysis, scope)) {
            return reading == FunctionCatalogue.Reading.INFERRED
                ? rangeBoundResult(call.arguments().get(0), analysis, scope)
                : null;
        }

        boolean rows = analyzer.functionCatalogue.readsRows(call.name(), call.form());
        List<FunctionCatalogue.Argument> arguments = new ArrayList<>();

        for (Node argument : call.arguments()) {
            arguments.add(argumentFact(argument, analysis, scope, resolving, reading, rows));
        }

        return analyzer.functionCatalogue.result(
            call.name(),
            call.form(),
            reading,
            arguments
        );
    }

    /**
     * Whether one call may read a bound of a range. {@code lower} and
     * {@code upper} are two functions each: of a text, which returns a text, and
     * of a range, which returns the type of its bounds.
     */
    private boolean isRangeBound(CatalogueCall call, Analysis analysis, Scope scope) {
        return RANGE_BOUND_FUNCTIONS.contains(call.name())
            && call.arguments().size() == 1
            && mayBeRange(call.arguments().get(0), analysis, scope);
    }

    /**
     * The bound of one range, and {@code null} where the expression names none
     * of PostgreSQL's own range types. A range without that bound and an empty
     * range read {@code NULL}, so it is always nullable.
     */
    private FunctionCatalogue.Result rangeBoundResult(Node range, Analysis analysis, Scope scope) {
        String type = null;
        ColumnRef column = analyzer.sources.directColumn(range);

        if (column != null) {
            type = analyzer.sources.resolveColumn(column, scope).column().unsupportedType();
        } else if (range instanceof TypeCast cast) {
            type = analysis.placeholders().castType(cast).unsupportedType();
        } else if (range instanceof FuncCall function) {
            type = unqualifiedName(function, scope.scanned());
        }

        ColumnType bound = type == null
            ? null
            : RANGE_BOUND_TYPES.get(type.toLowerCase(Locale.ROOT));

        return bound == null
            ? null
            : new FunctionCatalogue.Result(new FunctionCatalogue.ResultType(bound), false);
    }

    /**
     * Whether one expression may be a range: a column or a cast of a type sqlcj
     * does not map and PostgreSQL does not read as a text, an element of an
     * array of one, a call that builds a range, or an operator, a
     * {@code COALESCE}, a {@code NULLIF}, a {@code GREATEST}, a {@code CASE}, or
     * a subquery over one of these. Any other expression of no known type is
     * still read as a text.
     */
    private boolean mayBeRange(Node expression, Analysis analysis, Scope scope) {
        ColumnRef column = analyzer.sources.directColumn(expression);

        if (column != null) {
            return analyzer.sources.lookupColumn(column, scope)
                .map(resolved -> resolved.column().unsupportedType())
                .filter(this::mayBeRangeType)
                .isPresent();
        }

        if (expression instanceof TypeCast cast) {
            String type = analysis.placeholders().castType(cast).unsupportedType();

            return type != null && mayBeRangeType(type);
        }

        if (expression instanceof FuncCall function) {
            String name = unqualifiedName(function, scope.scanned());

            return name != null && RANGE_FUNCTIONS.contains(name);
        }

        if (expression instanceof A_Expr operation && operation.kind() == A_Expr_Kind.AEXPR_OP) {
            return operation.lexpr() != null
                && (mayBeRange(operation.lexpr(), analysis, scope)
                    || mayBeRange(operation.rexpr(), analysis, scope));
        }

        if (expression instanceof A_Expr nullif && nullif.kind() == A_Expr_Kind.AEXPR_NULLIF) {
            return mayBeRange(nullif.lexpr(), analysis, scope);
        }

        if (expression instanceof A_Indirection element) {
            ColumnRef array = analyzer.sources.directColumn(element.arg());

            return array != null
                && analyzer.sources.lookupColumn(array, scope)
                    .map(resolved -> resolved.column().unsupportedType())
                    .filter(type -> type.endsWith("]"))
                    .filter(type -> mayBeRangeType(type.substring(0, type.indexOf('['))))
                    .isPresent();
        }

        if (expression instanceof SubLink subquery) {
            return subquery.subLinkType() == SubLinkType.EXPR_SUBLINK
                && selectsRange((SelectStmt) subquery.subselect(), analysis, scope);
        }

        return resultNodes(expression).stream().anyMatch(value -> mayBeRange(value, analysis, scope));
    }

    /** The parts of one expression of which it returns one, and none for any other expression. */
    private List<Node> resultNodes(Node expression) {
        if (expression instanceof CoalesceExpr coalesce) {
            return coalesce.args();
        }

        if (expression instanceof MinMaxExpr choice) {
            return choice.args();
        }

        if (!(expression instanceof CaseExpr conditional)) {
            return List.of();
        }

        List<Node> results = new ArrayList<>();

        for (Node when : conditional.args()) {
            results.add(((CaseWhen) when).result());
        }

        if (conditional.defresult() != null) {
            results.add(conditional.defresult());
        }

        return results;
    }

    /**
     * Whether a scalar subquery may select a range. Its sources are read in an
     * analysis of their own, because the query's own one types a placeholder
     * once, and a source this subset cannot read states no range.
     */
    private boolean selectsRange(SelectStmt subquery, Analysis analysis, Scope scope) {
        if (subquery.targetList().size() != 1) {
            return false;
        }

        Analysis reading = new Analysis(
            analysis.parsedSql(),
            analysis.schema(),
            analyzer.placeholderResolver.toPlaceholders(analysis.parsedSql(), analysis.schema())
        );

        try {
            Scope inner = new Scope(
                scope.scanned(),
                analyzer.sources.resolvePlainSelectSources(
                    subquery,
                    reading,
                    scope.commonTableExpressions(),
                    scope
                ),
                scope.commonTableExpressions(),
                scope
            );

            return mayBeRange(((ResTarget) subquery.targetList().get(0)).val(), reading, inner);
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Whether an unmapped type may be a range type, which a schema can define
     * under any name. An array is none, and PostgreSQL reads {@code name} and
     * {@code "char"} as a text.
     */
    private boolean mayBeRangeType(String unsupportedType) {
        return !unsupportedType.endsWith("]")
            && !TEXT_LIKE_TYPES.contains(unsupportedType.toLowerCase(Locale.ROOT));
    }

    /**
     * The call one expression writes for the catalogue to read, and
     * {@code null} for every expression that writes none.
     *
     * <p>Three calls PostgreSQL's grammar writes as syntax of their own are read
     * from the node each is, before any name is read from the query's tokens, so
     * no call the query spells with one of their names reaches them: a
     * {@code NULLIF} operation, whose operands are its arguments, the
     * {@code CURRENT_DATE} value function, which writes no argument, and the
     * {@code EXTRACT} PostgreSQL stores as {@code pg_catalog.extract} in its own
     * SQL-syntax form, whose arguments are the field's string constant and the
     * source.
     *
     * <p>A plain call the query writes with {@code VARIADIC} passes one array as
     * the arguments themselves, so it is read as the form it is.
     */
    CatalogueCall catalogueCall(Node expression, ScannedQuery scanned) {
        if (expression instanceof CoalesceExpr coalesce) {
            return writtenCall("coalesce", FunctionCatalogue.Form.PLAIN, coalesce.args());
        }

        if (expression instanceof MinMaxExpr choice) {
            return writtenCall(
                choice.op() == MinMaxOp.IS_GREATEST
                    ? "greatest"
                    : "least",
                FunctionCatalogue.Form.PLAIN,
                choice.args()
            );
        }

        if (expression instanceof A_Expr operation && operation.kind() == A_Expr_Kind.AEXPR_NULLIF) {
            return operation.lexpr() == null || operation.rexpr() == null
                ? null
                : writtenCall(
                    "nullif",
                    FunctionCatalogue.Form.SYNTAX,
                    List.of(operation.lexpr(), operation.rexpr())
                );
        }

        if (expression instanceof SQLValueFunction value) {
            String name = currentTimeName(value);

            return name == null
                ? null
                : writtenCall(name, FunctionCatalogue.Form.SYNTAX, List.of());
        }

        if (!(expression instanceof FuncCall function)) {
            return null;
        }

        if (isExtract(function)) {
            return writtenCall("extract", FunctionCatalogue.Form.SYNTAX, function.args());
        }

        String name = unqualifiedName(function, scanned);

        if (name == null || function.aggDistinct() || !function.aggOrder().isEmpty()) {
            return null;
        }

        if (function.over() != null) {
            return function.aggFilter() == null && !function.aggStar()
                ? writtenCall(name, FunctionCatalogue.Form.WINDOW, function.args())
                : null;
        }

        return function.aggFilter() == null && !function.aggStar()
            ? writtenCall(name, plainForm(function), function.args())
            : null;
    }

    /**
     * The name PostgreSQL gives one current date or time, whose precision, as in
     * {@code current_timestamp(3)}, changes no type, and {@code null} for a
     * {@code current_time}, whose type sqlcj does not map, and for every value
     * that is no time.
     */
    private String currentTimeName(SQLValueFunction value) {
        return switch (value.op()) {
            case SVFOP_CURRENT_DATE -> "current_date";
            case SVFOP_CURRENT_TIMESTAMP, SVFOP_CURRENT_TIMESTAMP_N -> "current_timestamp";
            case SVFOP_LOCALTIMESTAMP, SVFOP_LOCALTIMESTAMP_N -> "localtimestamp";
            case SVFOP_LOCALTIME, SVFOP_LOCALTIME_N -> "localtime";
            default -> null;
        };
    }

    /**
     * The form one plain call is written in, which is the variadic form where
     * the query writes {@code VARIADIC} before its last argument.
     */
    private FunctionCatalogue.Form plainForm(FuncCall function) {
        return function.funcVariadic()
            ? FunctionCatalogue.Form.VARIADIC
            : FunctionCatalogue.Form.PLAIN;
    }

    /**
     * Reports whether one call is the {@code EXTRACT} PostgreSQL's grammar
     * writes, which the tree reports in its own SQL-syntax form under the
     * {@code pg_catalog.extract} name it stores the function under. A call the
     * query writes as {@code pg_catalog.extract(...)} itself is an explicit call
     * of a qualified name, so it is read as the qualified call it is.
     */
    private boolean isExtract(FuncCall function) {
        List<Node> name = function.funcname();

        return function.funcformat() == CoercionForm.COERCE_SQL_SYNTAX
            && name.size() == 2
            && name.get(0) instanceof StringValue schema
            && schema.sval().equals("pg_catalog")
            && name.get(1) instanceof StringValue called
            && called.sval().equals("extract");
    }

    /**
     * The name one call writes, in lower case, and {@code null} for a call the
     * query qualifies.
     *
     * <p>PostgreSQL reports a function the grammar spells with its own keywords,
     * such as {@code trim} or {@code extract}, under the name it stores in
     * {@code pg_catalog}, which the query never wrote. The name is therefore read
     * from the query's own tokens, so a call the query writes unqualified states
     * the name it wrote and a call it writes as {@code pg_catalog.lower} states
     * none at all, as a qualified call always did.
     */
    private String unqualifiedName(FuncCall function, ScannedQuery scanned) {
        List<String> written = WrittenNames.parts(scanned, function.location());

        if (written.size() != 1) {
            return null;
        }

        return written.get(0).toLowerCase(Locale.ROOT);
    }

    /**
     * One call of the given arguments, and {@code null} where an argument is
     * one no catalogue call writes: a {@code *}, which PostgreSQL admits for no
     * function of the catalogue, and a named argument, which states no position.
     */
    private CatalogueCall writtenCall(
        String name,
        FunctionCatalogue.Form form,
        List<Node> arguments
    ) {
        boolean positional = arguments.stream()
            .noneMatch(argument -> argument instanceof NamedArgExpr);

        return positional
            ? new CatalogueCall(name, form, arguments)
            : null;
    }

    /**
     * The facts one argument of a catalogue call states: the type it has, where
     * this analysis knows one, and whether it reads no {@code NULL}.
     *
     * <p>A direct column resolves against the levels in scope exactly as a
     * selected column does, so an unknown or an ambiguous reference is rejected
     * there, and it carries its mapped type, its enum type, and its array and
     * blank-padded spellings, or no type where the schema recorded none. It
     * reads no {@code NULL} under the rule a cast operand follows: a
     * {@code NOT NULL} column of a source no join null-extends.
     *
     * <p>A cast carries the type it states, mapped as a schema column's
     * declared type is, and reads no {@code NULL} exactly where its operand
     * does by these same rules and by the rule a cast projection's operand
     * follows. The operand itself reaches the database as written, as a cast
     * projection's operand does, so it is read for its nullness alone and
     * nothing in it is required to resolve: a reference no source has, such as
     * {@code xmin}, and an aggregate of such a reference leave the cast
     * nullable rather than reject the query. A nested catalogue call and a
     * projected aggregate carry their own result and nullness, and an aggregate
     * of a column the schema recorded without a mapped type has no type here
     * rather than rejecting the query, because PostgreSQL rather than sqlcj
     * states what it returns.
     *
     * <p>A placeholder takes the type its position states, and reads no
     * {@code NULL} unless the query tests its logical parameter for null, at
     * this or at any other occurrence, because such a parameter is non-null and
     * so fails before the statement runs. An integer literal is the narrowest
     * integer type that holds it, a literal written with a decimal point or an
     * exponent is {@code numeric}, {@code TRUE} and {@code FALSE} are
     * {@code boolean}, and a string literal and {@code NULL} are untyped
     * literals, which take the type their position or the other arguments
     * state. Every other argument has no type and is read as nullable.
     */
    FunctionCatalogue.Argument argumentFact(
        Node argument,
        Analysis analysis,
        Scope scope
    ) {
        return argumentFact(argument, analysis, scope, true);
    }

    /**
     * The type of an expression a placeholder is compared with, and {@code null}
     * where none is known. It types no parameter and requires no reference to
     * resolve.
     */
    FunctionCatalogue.ResultType comparedType(Node expression, Analysis analysis, Scope scope) {
        return comparedFact(expression, analysis, scope).type();
    }

    /**
     * The facts one expression states for {@link #comparedType} alone, at every
     * depth of the calls the catalogue holds. {@code ->}, {@code #>}, and a few
     * functions of text have a type here and nowhere else, so they type no result
     * and no parameter.
     *
     * <p>{@code lower}, {@code upper}, and {@code trim} of an argument of no known
     * type have none, because PostgreSQL may read a bound of a range or a
     * {@code bytea} there.
     */
    private FunctionCatalogue.Argument comparedFact(Node expression, Analysis analysis, Scope scope) {
        if (expression instanceof A_Expr element && isJsonElementAccess(element)) {
            FunctionCatalogue.ResultType document = comparedType(element.lexpr(), analysis, scope);

            return document != null && !document.array() && document.type() == ColumnType.JSONB
                ? FunctionCatalogue.Argument.typed(document, false)
                : FunctionCatalogue.Argument.untyped();
        }

        CatalogueCall call = catalogueCall(expression, scope.scanned());

        if (
            call != null
                && call.form() == FunctionCatalogue.Form.PLAIN
                && COMPARED_TEXT_FUNCTIONS.contains(call.name())
        ) {
            return FunctionCatalogue.Argument.typed(new FunctionCatalogue.ResultType(ColumnType.TEXT), false);
        }

        if (
            call == null
                || !analyzer.functionCatalogue.holds(call.name(), call.form(), FunctionCatalogue.Reading.ALL)
        ) {
            return argumentFact(expression, analysis, scope, false);
        }

        List<FunctionCatalogue.Argument> arguments = call.arguments().stream()
            .map(argument -> comparedFact(argument, analysis, scope))
            .toList();

        if (
            OVERLOADED_TEXT_FUNCTIONS.contains(call.name())
                && arguments.stream().anyMatch(argument -> argument.kind() == FunctionCatalogue.Kind.UNTYPED)
        ) {
            return FunctionCatalogue.Argument.untyped();
        }

        FunctionCatalogue.Result result = analyzer.functionCatalogue.result(
            call.name(),
            call.form(),
            FunctionCatalogue.Reading.ALL,
            arguments
        );

        return result == null
            ? FunctionCatalogue.Argument.untyped()
            : FunctionCatalogue.Argument.typed(result.type(), result.nonNull());
    }

    /**
     * The facts one argument states, resolving its references as
     * {@code resolving} requires: a directly written argument resolves them, as
     * a selected column does, and a cast operand resolves none, because the
     * cast states the type and the operand is read for its nullness alone.
     */
    private FunctionCatalogue.Argument argumentFact(
        Node argument,
        Analysis analysis,
        Scope scope,
        boolean resolving
    ) {
        return argumentFact(
            argument,
            analysis,
            scope,
            resolving,
            FunctionCatalogue.Reading.ALL,
            false
        );
    }

    /**
     * The facts one argument states in one reading of the catalogue's functions,
     * where {@code rows} states that the position takes the whole row of a
     * source as well.
     *
     * <p>A nested call is read in the readings up to the one this argument is
     * read in, so the added functions stay unread beneath a call the earlier ones
     * type. Only the inferring reading reads an expression such as arithmetic.
     *
     * <p>At a position that takes a whole row, a one-part reference no level in
     * scope exposes as a column but that names a source in scope is that
     * source's row, which states no type here, because PostgreSQL rather than
     * sqlcj states what the call returns for it. Every other reference resolves
     * as a catalogue argument's does, so an unknown one is still rejected.
     */
    private FunctionCatalogue.Argument argumentFact(
        Node argument,
        Analysis analysis,
        Scope scope,
        boolean resolving,
        FunctionCatalogue.Reading reading,
        boolean rows
    ) {
        ColumnRef column = analyzer.sources.directColumn(argument);

        if (column != null) {
            return rows && readsRow(column, scope)
                ? FunctionCatalogue.Argument.untyped()
                : columnFact(column, scope, resolving);
        }

        if (argument instanceof TypeCast cast) {
            ColumnTypeMapping.MappedType type = analysis.placeholders().castType(cast);

            return typedFact(
                type.type(),
                type.enumType(),
                type.array(),
                type.blankPadded(),
                operandReadsNoNull(cast.arg(), analysis, scope, reading)
                    && !isLeftOut(cast, scope)
                    && !readsJsonNull(cast, analysis.placeholders(), scope)
                    && !(isJsonScalar(type)
                        && isJsonbOperand(argumentFact(cast.arg(), analysis, scope, false, reading, false)))
            );
        }

        FunctionCatalogue.Result nested = catalogueResult(
            argument,
            analysis,
            scope,
            resolving,
            reading
        );

        if (nested != null) {
            return FunctionCatalogue.Argument.typed(
                nested.type(),
                nested.nonNull() && !isLeftOut(argument, scope)
            );
        }

        if (
            argument instanceof FuncCall function
                && isPlainCall(function)
                && !leavesAggregateUntyped(function, scope, resolving)
        ) {
            org.sqlcj.schema.Column aggregate = aggregateColumn(
                function,
                null,
                scope,
                false,
                resolving && reading == FunctionCatalogue.Reading.INFERRED ? analysis : null
            );

            if (aggregate != null) {
                return typedFact(aggregate, !aggregate.nullable());
            }
        }

        if (argument instanceof ParamRef placeholder) {
            return FunctionCatalogue.Argument.placeholder(!testsNull(placeholder, analysis));
        }

        FunctionCatalogue.Argument inferred = resolving && reading == FunctionCatalogue.Reading.INFERRED
            ? inferredFact(argument, analysis, scope)
            : null;

        return inferred == null
            ? literalFact(argument)
            : inferred;
    }

    /**
     * Reports whether one reference reads the whole row of a source rather than
     * a column of one: a one-part reference no level in scope exposes as a
     * column that names a source in scope, which PostgreSQL reads as that
     * source's composite row. A reference a source exposes as a column is that
     * column, as PostgreSQL reads it.
     */
    private boolean readsRow(ColumnRef column, Scope scope) {
        if (analyzer.sources.qualifier(column, scope) != null) {
            return false;
        }

        return analyzer.sources.lookupColumn(column, scope).isEmpty()
            && analyzer.sources.lookupSource(
                scope,
                analyzer.sources.columnName(column, scope)
            )
                .isPresent();
    }

    /**
     * Reports whether the operand of one cast argument reads no {@code NULL},
     * which is the only fact that operand states, because the cast states the
     * type.
     *
     * <p>The operand reads none where these argument rules state it — a
     * placeholder whose parameter the query does not test for null, a literal
     * other than {@code NULL}, a catalogue call that reads none, and a
     * {@code NOT NULL} column of a source no join null-extends — and where the
     * rule a cast projection's operand follows states it, which adds a
     * {@code COUNT} however its own argument is written. Nothing here is
     * required to resolve, so an operand this analysis cannot read is nullable
     * rather than rejected.
     *
     * <p>The operand is read in the reading the cast around it is read in, so a
     * call the earlier functions type beneath a cast keeps the nullness it
     * stated before the added ones.
     */
    private boolean operandReadsNoNull(
        Node operand,
        Analysis analysis,
        Scope scope,
        FunctionCatalogue.Reading reading
    ) {
        return argumentFact(operand, analysis, scope, false, reading, false).nonNull()
            || readsNoNull(operand, analysis.placeholders(), scope);
    }

    /**
     * The facts one column reference states as an argument of a catalogue call:
     * its mapped type, its enum type, and its array and blank-padded spellings,
     * or no type where the schema recorded none, and no {@code NULL} where it is
     * a {@code NOT NULL} column of a source no join null-extends.
     *
     * <p>A directly written argument resolves as a selected column does, so an
     * unknown or an ambiguous reference is rejected there. A reference of a cast
     * operand resolves against the levels in scope where it can and states no
     * type where it cannot, because such an operand reaches the database as
     * written.
     */
    private FunctionCatalogue.Argument columnFact(
        ColumnRef column,
        Scope scope,
        boolean resolving
    ) {
        Optional<ResolvedColumn> resolved = resolving
            ? Optional.of(analyzer.sources.resolveColumn(column, scope))
            : analyzer.sources.lookupColumn(column, scope);

        return resolved
            .map(
                found -> typedFact(
                    found.column(),
                    !found.column().nullable() && !found.source().nullable()
                )
            )
            .orElseGet(FunctionCatalogue.Argument::untyped);
    }

    /**
     * Reports whether the aggregate rule states no type for one function
     * argument that it would reject instead of typing.
     *
     * <p>An aggregate of a column the schema recorded without a mapped type
     * states no type here, because the result of the call around it is either
     * independent of the argument or left untyped, which the projection itself
     * reports; a {@code COUNT} never reads its argument's type, so it is typed
     * over such a column as it is anywhere.
     *
     * <p>Where nothing is required to resolve, which is the operand of a cast,
     * an aggregate of a reference that resolves against no source and a
     * {@code COUNT} of a qualifier no source exposes state no type either,
     * because such an operand is read for its nullness alone and is never
     * rejected. A directly written aggregate still rejects them, as it does
     * when the projection writes it on its own.
     */
    boolean leavesAggregateUntyped(FuncCall function, Scope scope, boolean resolving) {
        String name = unqualifiedName(function, scope.scanned());
        List<Node> arguments = function.args();

        if (name == null || arguments.size() != 1) {
            return false;
        }

        Node argument = arguments.get(0);
        boolean counted = name.equals("count");
        String qualifier = qualifiedWildcard(argument, scope.scanned());

        if (qualifier != null) {
            return !resolving && analyzer.sources.lookupSource(scope, qualifier).isEmpty();
        }

        ColumnRef column = analyzer.sources.directColumn(argument);

        if (column == null) {
            return false;
        }

        Optional<ResolvedColumn> resolved = analyzer.sources.lookupColumn(column, scope);

        return resolved.isEmpty()
            ? !resolving
            : !counted && resolved.get().column().type() == null;
    }

    /**
     * One argument of the given type and nullness, and one of no type where the
     * type is unmapped, which is read as nullable wherever the result does not
     * depend on it.
     */
    private FunctionCatalogue.Argument typedFact(
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded,
        boolean nonNull
    ) {
        return type == null
            ? FunctionCatalogue.Argument.untyped()
            : FunctionCatalogue.Argument.typed(
                new FunctionCatalogue.ResultType(type, enumType, array, blankPadded),
                nonNull
            );
    }

    /** One argument of the type of a resolved column; see {@link #typedFact}. */
    private FunctionCatalogue.Argument typedFact(org.sqlcj.schema.Column column, boolean nonNull) {
        return column.type() == null
            ? FunctionCatalogue.Argument.untyped()
            : FunctionCatalogue.Argument.typed(
                new FunctionCatalogue.ResultType(
                    column.type(),
                    column.enumType(),
                    column.array(),
                    column.blankPadded(),
                    column.elementDomain()
                ),
                nonNull
            );
    }

    /**
     * The facts one literal argument states, and no type for every other
     * expression. An integer literal written with a leading sign states the
     * signed value's own type, so {@code -1} is an {@code integer} as {@code 1}
     * is.
     */
    private FunctionCatalogue.Argument literalFact(Node argument) {
        if (argument instanceof A_Expr signed) {
            return signedFact(signed);
        }

        if (!(argument instanceof A_Const constant)) {
            return FunctionCatalogue.Argument.untyped();
        }

        if (constant.isnull()) {
            return FunctionCatalogue.Argument.literal(false);
        }

        if (constant.val() instanceof IntegerValue integer) {
            return integerFact(BigInteger.valueOf(integer.ival()));
        }

        if (constant.val() instanceof FloatValue number) {
            return integralFact(number.fval());
        }

        if (constant.val() instanceof BooleanValue) {
            return typedFact(ColumnType.BOOLEAN, null, false, false, true);
        }

        return constant.val() instanceof StringValue
            ? FunctionCatalogue.Argument.literal(true)
            : FunctionCatalogue.Argument.untyped();
    }

    /**
     * The facts one signed literal states, and no type for any other operand.
     *
     * <p>PostgreSQL folds a leading {@code -} into the constant it signs, so only
     * a leading {@code +} reaches here as an operator of its own.
     */
    private FunctionCatalogue.Argument signedFact(A_Expr signed) {
        if (
            signed.kind() != A_Expr_Kind.AEXPR_OP
                || signed.lexpr() != null
                || !isSign(signed)
        ) {
            return FunctionCatalogue.Argument.untyped();
        }

        return literalFact(signed.rexpr());
    }

    /** Reports whether one prefix operator signs the value it is written on. */
    private boolean isSign(A_Expr signed) {
        List<Node> name = signed.name();

        if (name.size() != 1 || !(name.get(0) instanceof StringValue operator)) {
            return false;
        }

        return "+".equals(operator.sval()) || "-".equals(operator.sval());
    }

    /**
     * The facts one literal states that PostgreSQL reports outside the range of
     * its own integer node: an integral spelling is the narrowest integer type
     * that holds it, as a smaller integer literal is, and every other spelling,
     * such as one written with a decimal point or an exponent, is
     * {@code numeric}.
     *
     * <p>PostgreSQL stores an integer node as a 32-bit value, so a literal past
     * that range reaches here as a written number rather than as an integer.
     */
    private FunctionCatalogue.Argument integralFact(String written) {
        return typedFact(integralType(written), null, false, false, true);
    }

    /**
     * The type of one literal PostgreSQL reports outside the range of its own
     * integer node, by the rule {@link #integralFact} states, which reads the
     * decimal spelling of an integer alone: a catalogue argument written with a
     * radix prefix or with digit separators keeps the {@code numeric} this rule
     * states for it, which is the type a projected literal of that spelling is
     * read by {@link #numberType} for instead.
     */
    private ColumnType integralType(String written) {
        try {
            return integerType(new BigInteger(written));
        } catch (NumberFormatException notIntegral) {
            return ColumnType.DECIMAL;
        }
    }

    /**
     * The facts one integer literal states, which is the narrowest integer type
     * PostgreSQL 16 reads it as: an {@code integer} within {@code int4}, a
     * {@code bigint} within {@code int8}, and a {@code numeric} beyond.
     */
    private FunctionCatalogue.Argument integerFact(BigInteger value) {
        return typedFact(integerType(value), null, false, false, true);
    }

    /**
     * The type of one integer literal, by the rule {@link #integerFact} states.
     */
    private ColumnType integerType(BigInteger value) {
        if (value.bitLength() < Integer.SIZE) {
            return ColumnType.INTEGER;
        }

        return value.bitLength() < Long.SIZE
            ? ColumnType.BIGINT
            : ColumnType.DECIMAL;
    }

    /**
     * Reports whether the query tests the logical parameter of one placeholder
     * for null, at this or at any other occurrence of that parameter, which
     * gives a {@code null} bound at it a meaning and so leaves an argument
     * written as the placeholder nullable.
     */
    private boolean testsNull(ParamRef placeholder, Analysis analysis) {
        int index = analysis.placeholders().of(placeholder).index();

        return analysis.parsedSql().placeholders().stream()
            .filter(PlaceholderOccurrence::nullTested)
            .anyMatch(
                occurrence -> analysis.placeholders()
                    .of(occurrence.placeholder())
                    .index() == index
            );
    }

    /**
     * Resolves a cast projection into its single result column, which is named
     * after its alias and typed by the cast, as a cast types a placeholder. A
     * cast reads {@code NULL} exactly where its operand does, so the column is
     * non-null where the operand is one this analysis knows to read none and
     * nullable wherever that is unknown.
     *
     * <p>The alias is required wherever the projection names the result
     * columns, so a branch of a set operation other than the leftmost may write
     * a cast without one, which takes the cast as the query writes it as a name
     * of its own.
     *
     * <p>The operand itself reaches the database as written, as a non-binding
     * write value does, so PostgreSQL rather than sqlcj checks it. It is read
     * for its nullness alone, after the alias and the cast type are checked, so
     * no operand is rejected here and none is required to resolve.
     */
    org.sqlcj.schema.Column castColumn(
        TypeCast cast,
        ItemAlias alias,
        Placeholders placeholders,
        Scope scope,
        boolean namesResultColumns
    ) {
        if (alias == null && namesResultColumns) {
            throw new UnsupportedOperationException(
                "A cast projection requires a result alias, such as SUM(amount)::numeric AS total."
            );
        }

        String name = alias == null
            ? scope.scanned().writtenGroup(cast)
            : alias.written();

        ColumnTypeMapping.MappedType type = placeholders.castType(cast);

        if (!type.mapped()) {
            throw new UnsupportedOperationException(
                "Result column '%s' has unsupported cast type %s"
                    .formatted(name, type.unsupportedType())
            );
        }

        return new org.sqlcj.schema.Column(
            name,
            type.type(),
            readsJsonNull(cast, placeholders, scope) || !readsNoNull(cast.arg(), placeholders, scope),
            null,
            type.enumType(),
            type.array(),
            type.blankPadded(),
            aliasSqlName(alias, name),
            type.domain(),
            placeholders.domainOverride(type)
        );
    }

    /**
     * Reports whether one cast operand is an expression this analysis knows
     * reads no {@code NULL}, so that a cast of it is a non-null result column.
     * Every other operand, including one that resolves against no source, is
     * unknown here and leaves the cast nullable rather than rejected.
     *
     * <p>A direct column reads no {@code NULL} when it resolves through the
     * levels in scope to a non-null column of a source no join null-extends,
     * which is the rule a selected column of its own carries. Its type is never
     * read, so a column of an unmapped type states its nullness too.
     *
     * <p>An unqualified case-insensitive {@code COUNT} of one argument reads no
     * {@code NULL}, written plainly or with {@code FILTER (WHERE ...)}, because
     * {@code count} counts {@code 0} rows rather than none.
     * {@code COUNT(...) OVER (...)} and a qualified name such as
     * {@code pg_catalog.count(*)} are typed by no rule here.
     *
     * <p>A cast of such an operand reads no {@code NULL} either, so a cast
     * chain is read through to the operand it finally casts.
     */
    private boolean readsNoNull(Node operand, Placeholders placeholders, Scope scope) {
        ColumnRef column = analyzer.sources.directColumn(operand);

        if (column != null) {
            return analyzer.sources.lookupColumn(column, scope)
                .filter(resolved -> !resolved.column().nullable())
                .filter(resolved -> !resolved.source().nullable())
                .isPresent();
        }

        if (operand instanceof FuncCall function) {
            String name = unqualifiedName(function, scope.scanned());

            return name != null
                && name.equals("count")
                && function.over() == null
                && countedArgumentCount(function) == 1;
        }

        return operand instanceof TypeCast cast
            && !isLeftOut(cast, scope)
            && !readsJsonNull(cast, placeholders, scope)
            && readsNoNull(cast.arg(), placeholders, scope);
    }

    /**
     * Reports whether one cast may read a JSON {@code null}, which is a value of
     * a {@code NOT NULL} column, as {@code NULL}: a cast of a {@code jsonb}
     * column, or of a cast to {@code jsonb}, to one of {@link #JSON_SCALAR_TYPES}.
     */
    private boolean readsJsonNull(TypeCast cast, Placeholders placeholders, Scope scope) {
        ColumnTypeMapping.MappedType target = placeholders.castType(cast);

        if (!isJsonScalar(target)) {
            return false;
        }

        ColumnRef column = analyzer.sources.directColumn(cast.arg());

        if (column != null) {
            return analyzer.sources.lookupColumn(column, scope)
                .filter(resolved -> resolved.column().type() == ColumnType.JSONB)
                .filter(resolved -> !resolved.column().array())
                .isPresent();
        }

        if (!(cast.arg() instanceof TypeCast inner)) {
            return false;
        }

        ColumnTypeMapping.MappedType source = placeholders.castType(inner);

        return source.type() == ColumnType.JSONB && !source.array();
    }

    private static boolean isJsonScalar(ColumnTypeMapping.MappedType type) {
        return !type.array() && type.type() != null && JSON_SCALAR_TYPES.contains(type.type());
    }

    /**
     * Reports the table whose complete row a read returns, which is the table
     * of the one source a lone wildcard covers: {@code *} over a single source,
     * and {@code qualifier.*} beside any number of other sources. Every other
     * projection returns a result of its own, so it reports {@code null}.
     *
     * <p>The name is the schema's own spelling of the table, so a query-side
     * alias or spelling never splits one row identity.
     *
     * <p>A derived source names no table, so a read over one returns a result
     * specific to its own query even when the source is named like a table, and
     * a null-extended source's row may be absent, so a lone wildcard of one
     * returns a result of its own holding that row as one nullable component.
     */
    String resolveSelectRowTable(
        SelectStmt plainSelect,
        List<Source> sources,
        ScannedQuery scanned
    ) {
        List<Node> selectItems = plainSelect.targetList();

        if (selectItems.size() != 1) {
            return null;
        }

        Node expression = ((ResTarget) selectItems.get(0)).val();
        String qualifier = qualifiedWildcard(expression, scanned);

        if (qualifier != null) {
            return wildcardRowTable(analyzer.sources.findSource(sources, qualifier));
        }

        return isBareWildcard(expression) && sources.size() == 1
            ? wildcardRowTable(sources.get(0))
            : null;
    }

    /**
     * The table whose complete row a wildcard of one source returns, and
     * {@code null} for a source whose wildcard is read as a result of its own.
     */
    private String wildcardRowTable(Source source) {
        return returnsRow(source)
            ? source.rowTable()
            : null;
    }

    /**
     * The analyzed result columns of one query, which carry the facts code
     * generation reads from a selected column.
     */
    List<QueryColumn> toQueryColumns(List<org.sqlcj.schema.Column> columns, Schema schema) {
        return columns.stream()
            .map(column -> toQueryColumn(column, schema))
            .toList();
    }

    /**
     * The analyzed result column of one selected column, which carries the
     * override of the column's value; see
     * {@link Schema#override(org.sqlcj.schema.Column)}.
     */
    QueryColumn toQueryColumn(org.sqlcj.schema.Column column, Schema schema) {
        return new QueryColumn(
            column.name(),
            column.type(),
            column.nullable(),
            column.enumType(),
            column.array(),
            schema.override(column)
        );
    }

    /**
     * The column one directly read column resolves to, in a projection and in a
     * {@code RETURNING} clause alike. It is nullable where the schema column or
     * its source is, because an unmatched row of a null-extended source reads it
     * as {@code NULL}.
     */
    org.sqlcj.schema.Column selectedColumn(ItemAlias alias, ResolvedColumn resolved) {
        org.sqlcj.schema.Column schemaColumn = resolved.column();

        return new org.sqlcj.schema.Column(
            selectedColumnName(alias, schemaColumn),
            analyzer.sources.requireSupportedType(schemaColumn),
            schemaColumn.nullable() || resolved.source().nullable(),
            null,
            schemaColumn.enumType(),
            schemaColumn.array(),
            schemaColumn.blankPadded(),
            selectedColumnSqlName(alias, schemaColumn),
            schemaColumn.domain(),
            schemaColumn.override(),
            schemaColumn.elementDomain()
        );
    }

    /**
     * Names a selected direct column after its explicit alias when the
     * projection declares one, so the alias reaches Java naming. The column's
     * type still comes from the schema column, and its nullability from the
     * schema column and its source.
     */
    private String selectedColumnName(ItemAlias alias, org.sqlcj.schema.Column schemaColumn) {
        return alias == null
            ? schemaColumn.name()
            : alias.written();
    }

    /**
     * The name PostgreSQL stores for one selected direct column, which is the
     * explicit alias of the projection where it declares one and the stored
     * name of the schema column otherwise.
     */
    private String selectedColumnSqlName(ItemAlias alias, org.sqlcj.schema.Column schemaColumn) {
        return aliasSqlName(alias, schemaColumn.sqlName());
    }

    /**
     * The name PostgreSQL stores for one result column an alias names, and
     * {@code storedName} for a column written without one, which only a
     * projection that names no result column may write.
     */
    private String aliasSqlName(ItemAlias alias, String storedName) {
        return alias == null
            ? storedName
            : alias.stored();
    }
}
