package org.sqlcj.analysis;

import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryType;
import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.A_Expr;
import org.sqlcj.pgparser.nodes.A_Expr_Kind;
import org.sqlcj.pgparser.nodes.A_Star;
import org.sqlcj.pgparser.nodes.BoolExpr;
import org.sqlcj.pgparser.nodes.CaseExpr;
import org.sqlcj.pgparser.nodes.CaseWhen;
import org.sqlcj.pgparser.nodes.CoalesceExpr;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.NullTest;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.SubLink;
import org.sqlcj.pgparser.nodes.SubLinkType;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.ColumnTypeMapping;
import org.sqlcj.sql.NodeWalk;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.PlaceholderOccurrence;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.type.TypeOverride;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Resolves the placeholders one query binds: it checks the placeholder forms
 * the query writes, types the placeholders of each clause against the columns
 * and casts around them, resolves each placeholder occurrence to its logical
 * parameter, and assembles the parameters of the analyzed query. It reads the
 * analyzer it belongs to for the facts the rest of one query's analysis
 * resolves.
 */
final class PlaceholderResolver {

    private static final String MIXED_PLACEHOLDER_REJECTION = """
        Indexed '$N' and named ':name' placeholders must not be mixed in one query""";

    /**
     * The rejection of the JSON path operator {@code @?}, whose {@code ?} is
     * part of the operator and no placeholder.
     */
    private static final String JSON_PATH_OPERATOR_REJECTION = """
        The operator @? is not supported; call jsonb_path_exists instead, such as \
        jsonb_path_exists(data, '$.name')""";

    /** The spelling of the JSON path operator sqlcj does not support. */
    private static final String JSON_PATH_OPERATOR = "@?";

    /**
     * The rejection of an uncast pattern of a negated {@code LIKE}, which is
     * written with the placeholder as the query spells it.
     */
    private static final String NEGATED_LIKE_REJECTION = """
        The pattern of a negated LIKE needs a cast, such as %s::text""";

    /**
     * What to write where two uses of one placeholder have different types,
     * which is written with the placeholder as the query spells it.
     */
    private static final String CONFLICTING_TYPES_REMEDY = """
        ; write the same cast at every use, such as %s::<type>, or use two placeholders""";

    /**
     * The rejection of a placeholder compared with a literal that is no value of
     * the type another use states, which PostgreSQL would fail to read on every
     * call.
     */
    private static final String INVALID_LITERAL_REJECTION = """
        Placeholder %1$s is compared with %2$s, which is no value of its type %3$s; \
        pass null and test %1$s IS NULL instead, or write %1$s::text at every use, \
        such as %1$s::text::%3$s""";

    /**
     * The rejection of a placeholder whose type from another use PostgreSQL
     * compares with no value of the type on the other side, which would fail on
     * every call.
     */
    private static final String INCOMPARABLE_TYPE_REJECTION = """
        Placeholder %s has the type %s from another use, but is compared with %s, which is %s""";

    /**
     * The remedy where one parameter can bind both types. A cast at one use
     * alone would state the type of the other use as well. A blank-padded type
     * takes two placeholders instead, because sqlcj reads no cast to
     * {@code bpchar}, and {@code char} alone is one character.
     */
    private static final String CAST_BOTH_USES_REMEDY = """
        ; write both casts: %1$s::%2$s here and %1$s::%3$s at the other use""";

    /**
     * The rejection of a placeholder that would take its type from an array of a
     * domain. PostgreSQL has no operator for it beside an array of the base type,
     * which is what the runtime binds. Both sides take the cast, because a cast
     * operand states no type for a placeholder beside it.
     */
    private static final String DOMAIN_ARRAY_REJECTION = """
        %1$s is an array of the domain %2$s, which PostgreSQL does not compare with the array that \
        %3$s binds; cast both to an array of the base type, such as %4$s::%5$s[] and %3$s::%5$s[]""";

    /**
     * The types of which an empty string is a value. PostgreSQL reads one as no
     * value of any other type sqlcj maps.
     */
    static final Set<ColumnType> TYPES_WITH_EMPTY_VALUE = Set.of(
        ColumnType.TEXT,
        ColumnType.VARCHAR,
        ColumnType.CITEXT,
        ColumnType.BYTEA
    );

    /** The types PostgreSQL reads a bound {@code varchar} or {@code text} as. */
    private static final Set<ColumnType> CHARACTER_TYPES = Set.of(
        ColumnType.TEXT,
        ColumnType.VARCHAR,
        ColumnType.CITEXT
    );

    /**
     * The scalar types PostgreSQL compares with each other. It compares every
     * other type only with itself.
     */
    private static final List<Set<ColumnType>> COMPARABLE_TYPES = List.of(
        Set.of(
            ColumnType.SMALLINT,
            ColumnType.INTEGER,
            ColumnType.BIGINT,
            ColumnType.DECIMAL,
            ColumnType.REAL,
            ColumnType.DOUBLE_PRECISION
        ),
        CHARACTER_TYPES,
        Set.of(ColumnType.DATE, ColumnType.TIMESTAMP, ColumnType.TIMESTAMP_WITH_TIME_ZONE),
        Set.of(ColumnType.TIME, ColumnType.INTERVAL),
        Set.of(ColumnType.INET, ColumnType.CIDR)
    );

    /** The operators that compare two values of one type. */
    private static final Set<String> COMPARISON_OPERATORS = Set.of("=", "<>", "<", "<=", ">", ">=");

    /**
     * The rejection of a parameter group placeholder in a {@code :batchexec}
     * query, which is written with the placeholder as the query spells it and
     * with the plain named placeholder of its field.
     */
    private static final String BATCH_PARAMETER_GROUP_REJECTION = """
        A :batchexec query cannot use the parameter group placeholder %s, because a batch already \
        takes one record per row; write a plain named placeholder, such as %s""";

    /**
     * The rejection of a parameter group placeholder in a query that carries the
     * {@code params} option, which is written with the placeholder as the query
     * spells it and with the plain named placeholder of its field.
     */
    private static final String PARAMETER_RECORD_GROUP_REJECTION = """
        A query with the option 'params' cannot use the parameter group placeholder %s, because \
        its parameters are already one record; write a plain named placeholder, such as %s""";

    /**
     * The rejection of the {@code params} option on a query that binds no
     * parameter, which has no parameter to make a record of.
     */
    private static final String PARAMETER_RECORD_WITHOUT_PARAMETER_REJECTION = """
        The query option 'params' has no effect on a query that binds no parameter; remove it""";

    /**
     * The rejection of a placeholder that no clause of the query types and no
     * cast states the type of, which names the placeholder as the query spells
     * it and where the query writes it. The suggested cast names no type of its
     * own and writes {@code <type>} for the user to fill in, because sqlcj
     * infers no type for such a placeholder and must not name a wrong one.
     */
    private static final String UNTYPED_PLACEHOLDER_REJECTION = """
        Cannot infer the type of %s in %s; state it with a cast, such as %s::<type>""";

    /** The parameter name of a {@code LIMIT} row count placeholder. */
    private static final String LIMIT_PARAMETER_NAME = "limit";

    /** The parameter name of an {@code OFFSET} value placeholder. */
    private static final String OFFSET_PARAMETER_NAME = "offset";

    /**
     * The prefix of the name an indexed placeholder takes where no column of
     * the query names it, which a cast types wherever it appears.
     */
    private static final String INDEXED_PARAMETER_NAME_PREFIX = "param";

    /**
     * The JSONB key-existence operator that tests one key, whose right operand
     * is a single key rather than a list of them.
     */
    private static final String JSON_KEY_OPERATOR = "?";

    /**
     * The JSONB key-existence operators, written as PostgreSQL names them:
     * {@code ?} tests one key, {@code ?|} tests any of a list of keys, and
     * {@code ?&} tests all of them.
     */
    private static final List<String> JSON_KEY_OPERATORS = List.of(JSON_KEY_OPERATOR, "?|", "?&");

    /**
     * The comparison operators whose operand is a value of the compared column's
     * type, as PostgreSQL names them. {@code !=} is stored as {@code <>}, so one
     * name states both spellings.
     */
    private static final List<String> COLUMN_TYPED_OPERATORS = List.of(
        "=",
        "<>",
        ">",
        ">=",
        "<",
        "<="
    );

    /**
     * The regular-expression match operators, which compare one column value
     * with a pattern of the column's own type.
     */
    private static final List<String> MATCH_OPERATORS = List.of("~", "~*", "!~", "!~*");

    /**
     * The operators whose right operand is a pattern the left value is matched
     * with rather than a value of the left operand's type: the
     * regular-expression matches, the operators {@code LIKE} and {@code ILIKE}
     * are written as, and the JSON path match of a {@code jsonb} value.
     */
    private static final List<String> PATTERN_OPERATORS = List.of(
        "~",
        "~*",
        "!~",
        "!~*",
        "~~",
        "~~*",
        "!~~",
        "!~~*",
        "@@"
    );

    /**
     * The arithmetic operators that type a placeholder from the column it is
     * written beside. {@code %} is none of them, because the decision names
     * exactly the four operators PostgreSQL was probed with.
     */
    private static final List<String> ARITHMETIC_OPERATORS = List.of("+", "-", "*", "/");

    /**
     * The JSON path operators whose result is {@code text}, written as the
     * parser reports them: {@code ->>} reads one key or one element and
     * {@code #>>} reads one path. Both always return {@code text}, so a
     * placeholder compared with such a result needs no cast, while {@code ->}
     * and {@code #>} return {@code json} or {@code jsonb} and type nothing.
     */
    private static final List<String> JSON_TEXT_OPERATORS = List.of("->>", "#>>");

    /**
     * Compares parameter occurrences by their Java type, which decides whether
     * a repeated placeholder index can share one generated parameter.
     */
    private final ParameterGroups parameterGroups = new ParameterGroups();

    /** The analysis whose query these placeholders are resolved for. */
    private final QueryAnalyzer analyzer;

    PlaceholderResolver(QueryAnalyzer analyzer) {
        this.analyzer = analyzer;
    }

    /**
     * Resolves the parameter occurrences of one query in the textual order of
     * the placeholder occurrences the SQL parser reported, which is the JDBC
     * binding order of the generated {@code ?} positions.
     *
     * <p>An occurrence a clause of the query typed is that clause's parameter.
     * An occurrence no clause typed is typed by the cast it is the direct
     * operand of, wherever in the statement it stands, and is named after its
     * own placeholder. An occurrence neither of them typed, of a parameter
     * neither of them typed anywhere in the query, is typed by the catalogue
     * call it is a direct argument of, where that position states a placeholder
     * type, and is named after its own placeholder as a cast-typed one is; and
     * an occurrence of a parameter no such position typed either is typed by
     * the aggregate a {@code HAVING} comparison compares it with, and is named
     * after that aggregate's own column; and an occurrence of a parameter no
     * such comparison typed either is typed by the array column a {@code = ANY}
     * or {@code <> ALL} comparison compares it with, and is named after that
     * column.
     * Every remaining occurrence takes the parameter of the first occurrence of
     * its own logical parameter, in textual order, that one of the five typed,
     * wherever both stand, and sqlcj writes that parameter's type at it. A
     * logical parameter no occurrence types has no type to write, so the query
     * is rejected with one message for each such parameter, which names where
     * the query first writes it.
     *
     * <p>An occurrence the query tests for null is nullable wherever its
     * parameter's type comes from, because the test gives a {@code null} bound
     * at it a meaning, so the guard of a criteria query is nullable both where
     * it states its own cast and where another occurrence types it.
     */
    ResolvedOccurrences resolveOccurrences(Analysis analysis) {
        ParsedSql parsedSql = analysis.parsedSql();
        Placeholders placeholders = analysis.placeholders();
        List<PlaceholderOccurrence> reported = parsedSql.placeholders();
        List<QueryParameter> occurrences = new ArrayList<>(Collections.nCopies(reported.size(), null));
        Map<Integer, QueryParameter> firstTyped = new LinkedHashMap<>();

        for (int position = 0; position < reported.size(); position++) {
            PlaceholderOccurrence occurrence = reported.get(position);
            QueryParameter typed = placeholders.typed(occurrence.placeholder());

            if (typed == null) {
                CastPlaceholder cast = placeholders.ofCast(occurrence.cast());

                typed = cast == null
                    ? null
                    : toCastParameter(
                        cast,
                        indexedParameterName(cast.placeholder()),
                        false,
                        placeholders
                    );
            }

            if (typed != null) {
                occurrences.set(position, typed);
                firstTyped.putIfAbsent(typed.index(), typed);
            }
        }

        placeholders.requireReportedOccurrences();

        typeCallArguments(reported, placeholders, occurrences, firstTyped, parsedSql.scanned());
        typeHavingComparisons(reported, placeholders, occurrences, firstTyped);
        typeArrayComparisons(reported, placeholders, occurrences, firstTyped);

        List<Integer> writtenTypes = new ArrayList<>();

        for (int position = 0; position < reported.size(); position++) {
            if (occurrences.get(position) != null) {
                continue;
            }

            PlaceholderOccurrence occurrence = reported.get(position);
            QueryParameter parameter = firstTyped.get(
                placeholders.of(occurrence.placeholder()).index()
            );

            if (parameter == null) {
                analysis.missingTypes()
                    .addParameter(
                        occurrence.placeholder().number(),
                        untypedPlaceholder(occurrence, parsedSql.parameters().names())
                    );

                continue;
            }

            occurrences.set(position, parameter);
            writtenTypes.add(position);
        }

        if (!analysis.missingTypes().isEmpty()) {
            throw analysis.missingTypes().rejection();
        }

        requireReadableLiterals(analysis, occurrences, writtenTypes);
        requireComparableTypes(analysis, occurrences, writtenTypes);

        Map<Integer, QueryParameter> textLists = textLists(reported, placeholders, occurrences, firstTyped);

        firstTyped.putAll(textLists);
        writeDifferingTypes(reported, placeholders, occurrences, firstTyped, writtenTypes);

        for (int position = 0; position < reported.size(); position++) {
            if (reported.get(position).nullTested()) {
                occurrences.set(position, occurrences.get(position).asNullable());
            }
        }

        return new ResolvedOccurrences(occurrences, writtenTypes, textLists);
    }

    /**
     * Adds each occurrence a clause typed differently from its parameter where
     * PostgreSQL does not read the value as the parameter binds it, so that the
     * executable SQL writes the occurrence's own type at it. Without that type,
     * {@code body = :b} fails on every call where an earlier {@code note = :b}
     * binds the value as {@code varchar}. An occurrence the query casts itself
     * states its type already.
     */
    private void writeDifferingTypes(
        List<PlaceholderOccurrence> reported,
        Placeholders placeholders,
        List<QueryParameter> occurrences,
        Map<Integer, QueryParameter> bound,
        List<Integer> writtenTypes
    ) {
        for (int position = 0; position < reported.size(); position++) {
            QueryParameter occurrence = occurrences.get(position);

            if (
                reported.get(position).cast() == null
                    && !writtenTypes.contains(position)
                    && !readsBoundValue(
                        bound.get(occurrence.index()),
                        occurrence,
                        placeholders.isAssigned(reported.get(position).placeholder())
                    )
            ) {
                writtenTypes.add(position);
            }
        }

        Collections.sort(writtenTypes);
    }

    /**
     * Reports whether PostgreSQL reads the value one parameter binds at an
     * occurrence of another type. Text bound as a character type is no value of
     * a type such as {@code jsonb}, while a value of such a type is bound
     * without a declared type, which the occurrence then states. An array is
     * bound with its element type, which {@link #textLists} makes text where
     * needed. A column of text takes an array of any type assigned to it.
     */
    private boolean readsBoundValue(QueryParameter parameter, QueryParameter occurrence, boolean assigned) {
        boolean bindsText = CHARACTER_TYPES.contains(parameter.type());

        if (bindsText == CHARACTER_TYPES.contains(occurrence.type())) {
            return true;
        }

        return parameter.array()
            ? !bindsText && assigned
            : parameter.type().isUntypedText();
    }

    /**
     * The occurrence each list is bound as where it is not the first one: a list
     * of another type that an uncast occurrence reads as text. It is bound with
     * its element type, and text becomes every other type as it was given, while
     * an {@code inet} becomes the text {@code 10.0.0.1/32}.
     *
     * <p>PostgreSQL itself converts the list where the query casts every use, or
     * assigns the list to a column of text, so the first use decides there, and
     * the stored text stays the one it stores.
     */
    private Map<Integer, QueryParameter> textLists(
        List<PlaceholderOccurrence> reported,
        Placeholders placeholders,
        List<QueryParameter> occurrences,
        Map<Integer, QueryParameter> firstTyped
    ) {
        Map<Integer, QueryParameter> textLists = new LinkedHashMap<>();

        for (int position = 0; position < reported.size(); position++) {
            QueryParameter occurrence = occurrences.get(position);

            if (
                occurrence.array()
                    && reported.get(position).cast() == null
                    && !placeholders.isAssigned(reported.get(position).placeholder())
                    && CHARACTER_TYPES.contains(occurrence.type())
                    && !CHARACTER_TYPES.contains(firstTyped.get(occurrence.index()).type())
            ) {
                textLists.putIfAbsent(occurrence.index(), occurrence);
            }
        }

        return textLists;
    }

    /**
     * Requires that every string literal compared with an occurrence sqlcj
     * writes a type at is a value of that type. PostgreSQL alone would read such
     * an occurrence as text, so {@code :s = ''} is valid SQL beside
     * {@code status = :s::status}, but the written type makes PostgreSQL read
     * the literal as a {@code status} too, which fails on every call.
     *
     * <p>Only what is certain is rejected: a literal that is no label of an enum
     * type, and an empty one of a type that has no empty value. An occurrence
     * the query casts itself is left to the database, as its literal is.
     */
    private void requireReadableLiterals(
        Analysis analysis,
        List<QueryParameter> occurrences,
        List<Integer> writtenTypes
    ) {
        if (writtenTypes.isEmpty()) {
            return;
        }

        ParsedSql parsedSql = analysis.parsedSql();
        Map<Integer, QueryParameter> written = new LinkedHashMap<>();

        for (int position : writtenTypes) {
            written.put(parsedSql.placeholders().get(position).location(), occurrences.get(position));
        }

        NodeWalk.walk(parsedSql.statement(), node -> {
            for (List<Node> compared : comparedOperands(node)) {
                for (Node operand : compared) {
                    QueryParameter parameter = operand instanceof ParamRef placeholder
                        ? written.get(placeholder.location())
                        : null;

                    if (parameter != null) {
                        compared.forEach(
                            other -> requireReadableLiteral(other, parameter, analysis)
                        );
                    }
                }
            }
        });
    }

    private void requireReadableLiteral(Node operand, QueryParameter parameter, Analysis analysis) {
        if (
            operand instanceof A_Const constant
                && constant.val() instanceof StringValue literal
                && !isValue(literal.sval(), parameter, analysis.schema())
        ) {
            throw new UnsupportedOperationException(
                INVALID_LITERAL_REJECTION.formatted(
                    describePlaceholder(parameter.index(), analysis.parsedSql().parameters().names()),
                    "'" + literal.sval().replace("'", "''") + "'",
                    analyzer.sqlTypeName(parameter)
                )
            );
        }
    }

    /**
     * Reports whether one string literal may be a value of a parameter's type,
     * which sqlcj decides for an enum type's labels and for an empty literal
     * alone.
     */
    private boolean isValue(String literal, QueryParameter parameter, Schema schema) {
        if (parameter.array()) {
            return !literal.isEmpty();
        }

        if (parameter.type() == ColumnType.ENUM) {
            return schema.enums().stream()
                .filter(type -> type.name().equalsIgnoreCase(parameter.enumType()))
                .allMatch(type -> type.labels().contains(literal));
        }

        return !literal.isEmpty() || TYPES_WITH_EMPTY_VALUE.contains(parameter.type());
    }

    /**
     * Requires that PostgreSQL compares the type of each occurrence typed from
     * another one with the expression beside it, because the type sqlcj writes
     * there would otherwise fail on every call. An expression of no known type
     * is left to the database.
     */
    private void requireComparableTypes(
        Analysis analysis,
        List<QueryParameter> occurrences,
        List<Integer> writtenTypes
    ) {
        for (int position : writtenTypes) {
            QueryParameter parameter = occurrences.get(position);
            ParamRef placeholder = analysis.parsedSql().placeholders().get(position).placeholder();

            for (ComparedOperand operand : analysis.placeholders().compared(placeholder)) {
                FunctionCatalogue.ResultType type = analyzer.projectionResolver.comparedType(
                    operand.expression(),
                    analysis,
                    operand.scope()
                );

                if (type != null && !isComparable(parameter, type)) {
                    throw incomparableTypeRejection(parameter, operand, type, analysis);
                }
            }
        }
    }

    private UnsupportedOperationException incomparableTypeRejection(
        QueryParameter parameter,
        ComparedOperand operand,
        FunctionCatalogue.ResultType type,
        Analysis analysis
    ) {
        QueryParameter compared = new QueryParameter(
            parameter.index(),
            parameter.name(),
            type.type(),
            type.enumType(),
            type.array(),
            type.blankPadded(),
            parameter.nullable(),
            parameter.group(),
            analysis.placeholders().override(type.type(), type.enumType(), type.blankPadded())
        );

        String spelled = describePlaceholder(parameter.index(), analysis.parsedSql().parameters().names());
        String inherited = analyzer.sqlTypeName(parameter);
        String stated = analyzer.sqlTypeName(compared);
        boolean castable = parameterGroups.isSameType(parameter, compared)
            && !parameter.blankPadded()
            && !compared.blankPadded();

        return new UnsupportedOperationException(
            INCOMPARABLE_TYPE_REJECTION.formatted(
                spelled,
                inherited,
                operand.scope().scanned().written(operand.expression()),
                stated
            )
                + (castable
                    ? CAST_BOTH_USES_REMEDY.formatted(spelled, stated, inherited)
                    : "; use two placeholders")
        );
    }

    /**
     * Reports whether PostgreSQL compares a value of a parameter's type with an
     * expression of the given type, which is never {@code json}: PostgreSQL
     * compares no {@code json}, so that comparison is left to the database.
     */
    static boolean isComparable(QueryParameter parameter, FunctionCatalogue.ResultType type) {
        if (type.type() == ColumnType.JSON) {
            return true;
        }

        if (parameter.array() != type.array()) {
            return false;
        }

        if (parameter.type() != type.type()) {
            return !parameter.array()
                && COMPARABLE_TYPES.stream()
                    .anyMatch(types -> types.contains(parameter.type()) && types.contains(type.type()));
        }

        if (parameter.type() == ColumnType.ENUM) {
            return parameter.enumType().equalsIgnoreCase(type.enumType());
        }

        return !parameter.array() || parameter.blankPadded() == type.blankPadded();
    }

    /**
     * Records what each direct placeholder of one comparison is compared with.
     * An {@code IN} list and a {@code BETWEEN} compare the tested value with each
     * item, and no item with another.
     */
    private void recordComparedOperands(A_Expr comparison, Scope scope, Analysis analysis) {
        if (
            comparison.kind() == A_Expr_Kind.AEXPR_NULLIF
                || !isBetween(comparison) && !comparesValues(comparison)
        ) {
            return;
        }

        Node tested = comparison.lexpr();
        List<Node> others = new ArrayList<>();

        addOperands(comparison.rexpr(), others);

        for (Node other : others) {
            if (tested instanceof ParamRef placeholder) {
                analysis.placeholders().recordCompared(placeholder, new ComparedOperand(other, scope));
            }

            if (other instanceof ParamRef placeholder) {
                analysis.placeholders().recordCompared(placeholder, new ComparedOperand(tested, scope));
            }
        }
    }

    /**
     * The operands of one expression that PostgreSQL reads as values of one
     * type: those of a comparison, an {@code IN} list, a {@code NULLIF}, and a
     * {@code COALESCE}, and the values a {@code CASE} compares. A
     * {@code BETWEEN} compares its value with each bound on its own, so it has
     * two such groups. Every other expression has none.
     */
    private List<List<Node>> comparedOperands(Node node) {
        List<Node> operands = new ArrayList<>();

        if (node instanceof A_Expr expression && isBetween(expression)) {
            return ((NodeList) expression.rexpr()).items()
                .stream()
                .map(bound -> List.of(expression.lexpr(), bound))
                .toList();
        }

        if (node instanceof A_Expr expression && comparesValues(expression)) {
            addOperands(expression.lexpr(), operands);
            addOperands(expression.rexpr(), operands);
        } else if (node instanceof CoalesceExpr coalesce) {
            operands.addAll(coalesce.args());
        } else if (node instanceof CaseExpr conditional && conditional.arg() != null) {
            operands.add(conditional.arg());
            conditional.args().forEach(when -> operands.add(((CaseWhen) when).expr()));
        }

        return List.of(operands);
    }

    private void addOperands(Node side, List<Node> operands) {
        if (side instanceof NodeList list) {
            operands.addAll(list.items());
        } else if (side != null) {
            operands.add(side);
        }
    }

    private boolean comparesValues(A_Expr expression) {
        return switch (expression.kind()) {
            case AEXPR_OP -> COMPARISON_OPERATORS.contains(operatorName(expression));
            case AEXPR_DISTINCT, AEXPR_NOT_DISTINCT, AEXPR_IN, AEXPR_NULLIF -> true;
            default -> false;
        };
    }

    private boolean isBetween(A_Expr expression) {
        return switch (expression.kind()) {
            case AEXPR_BETWEEN, AEXPR_NOT_BETWEEN, AEXPR_BETWEEN_SYM, AEXPR_NOT_BETWEEN_SYM -> true;
            default -> false;
        };
    }

    /**
     * The rejection of a query whose analysis ends before its parameters are
     * resolved, with a message for each parameter that types a collected item
     * and that nothing can type. A parameter the query writes outside these
     * items may take its type there, so it is left out.
     */
    MissingTypesException unfinishedRejection(Analysis analysis) {
        ParsedSql parsedSql = analysis.parsedSql();
        Map<Integer, PlaceholderOccurrence> untyped = new LinkedHashMap<>();
        Set<Integer> typing = analysis.missingTypes()
            .typingPlaceholders()
            .stream()
            .map(ParamRef::location)
            .collect(Collectors.toSet());

        for (PlaceholderOccurrence occurrence : parsedSql.placeholders()) {
            if (typing.contains(occurrence.location())) {
                untyped.putIfAbsent(occurrence.placeholder().number(), occurrence);
            }
        }

        for (PlaceholderOccurrence occurrence : parsedSql.placeholders()) {
            if (
                !typing.contains(occurrence.location())
                    || occurrence.cast() != null
                    || analysis.placeholders().isTyped(occurrence.placeholder())
                    || argumentPlaceholderType(occurrence, parsedSql.scanned()) != null
            ) {
                untyped.remove(occurrence.placeholder().number());
            }
        }

        untyped.forEach(
            (index, occurrence) -> analysis.missingTypes()
                .addParameter(index, untypedPlaceholder(occurrence, parsedSql.parameters().names()))
        );

        return analysis.missingTypes().rejection();
    }

    /**
     * Types each remaining occurrence that is a direct argument of a catalogue
     * call at a position that states a placeholder type, which PostgreSQL 16
     * infers there, so such an occurrence executes as a bare {@code ?}.
     *
     * <p>A call types a parameter only where no clause and no cast typed any
     * occurrence of it, so a query that compiles without this rule keeps the
     * parameter it has: the occurrence of such a parameter takes that
     * parameter, as it does today, with its type written at it. The first
     * occurrence typed here is the one a later uncast occurrence elsewhere
     * takes, and two positions of one parameter that state different types are
     * rejected as conflicting, as two clause-typed occurrences are.
     */
    private void typeCallArguments(
        List<PlaceholderOccurrence> reported,
        Placeholders placeholders,
        List<QueryParameter> occurrences,
        Map<Integer, QueryParameter> firstTyped,
        ScannedQuery scanned
    ) {
        Set<Integer> stated = new HashSet<>(firstTyped.keySet());

        for (int position = 0; position < reported.size(); position++) {
            if (occurrences.get(position) != null) {
                continue;
            }

            PlaceholderOccurrence occurrence = reported.get(position);
            Placeholder placeholder = placeholders.of(occurrence.placeholder());

            if (stated.contains(placeholder.index())) {
                continue;
            }

            ColumnType type = argumentPlaceholderType(occurrence, scanned);

            if (type == null) {
                continue;
            }

            QueryParameter typed = toParameter(
                placeholder,
                indexedParameterName(placeholder),
                type,
                null,
                false,
                false,
                false,
                placeholders.override(type, null, false)
            );

            occurrences.set(position, typed);
            firstTyped.putIfAbsent(placeholder.index(), typed);
        }
    }

    /**
     * Types each remaining occurrence one {@code HAVING} comparison typed from
     * the aggregate it compares, which executes as a bare {@code ?}, because
     * the comparison itself states the type to PostgreSQL.
     *
     * <p>Such a comparison types a parameter only where no clause, no cast, and
     * no catalogue argument position typed any occurrence of it, so it is read
     * after every one of them and a query that compiles without this rule keeps
     * the parameter it has: the occurrence standing in {@code HAVING} takes that
     * parameter, as it does today, with its type written at it. The first
     * comparison in textual order is the one a later uncast occurrence
     * elsewhere takes, and two comparisons of one parameter that state
     * different types are rejected as conflicting, as two catalogue positions
     * are.
     */
    private void typeHavingComparisons(
        List<PlaceholderOccurrence> reported,
        Placeholders placeholders,
        List<QueryParameter> occurrences,
        Map<Integer, QueryParameter> firstTyped
    ) {
        Set<Integer> stated = new HashSet<>(firstTyped.keySet());

        for (int position = 0; position < reported.size(); position++) {
            if (occurrences.get(position) != null) {
                continue;
            }

            PlaceholderOccurrence occurrence = reported.get(position);
            Placeholder placeholder = placeholders.of(occurrence.placeholder());

            if (stated.contains(placeholder.index())) {
                continue;
            }

            QueryParameter typed = placeholders.deferred(occurrence.placeholder());

            if (typed == null) {
                continue;
            }

            occurrences.set(position, typed);
            firstTyped.putIfAbsent(placeholder.index(), typed);
        }
    }

    /**
     * Types each remaining occurrence one {@code = ANY} or {@code <> ALL}
     * comparison typed from the array column it compares, which executes as a
     * bare {@code ?}, because PostgreSQL types the bound value from that array
     * itself.
     *
     * <p>Such a comparison types a parameter only where no clause, no cast, no
     * catalogue argument position, and no {@code HAVING} comparison typed any
     * occurrence of it, so it is read after every one of them and a query that
     * compiles without this rule keeps the parameter and the written cast it
     * has. The first comparison in textual order is the one a later uncast
     * occurrence elsewhere takes, and two comparisons of one parameter that
     * state different element types are rejected as conflicting, as two
     * catalogue positions are.
     */
    private void typeArrayComparisons(
        List<PlaceholderOccurrence> reported,
        Placeholders placeholders,
        List<QueryParameter> occurrences,
        Map<Integer, QueryParameter> firstTyped
    ) {
        Set<Integer> stated = new HashSet<>(firstTyped.keySet());

        for (int position = 0; position < reported.size(); position++) {
            if (occurrences.get(position) != null) {
                continue;
            }

            PlaceholderOccurrence occurrence = reported.get(position);
            Placeholder placeholder = placeholders.of(occurrence.placeholder());

            if (stated.contains(placeholder.index())) {
                continue;
            }

            QueryParameter typed = placeholders.arrayElement(occurrence.placeholder());

            if (typed == null) {
                continue;
            }

            occurrences.set(position, typed);
            firstTyped.putIfAbsent(placeholder.index(), typed);
        }
    }

    /**
     * The type the catalogue states for one occurrence at its own argument
     * position, and {@code null} for an occurrence that is the direct argument
     * of no call, of a call the catalogue does not hold or does not read, such
     * as a qualified or a {@code DISTINCT} one, and of a position that states
     * no placeholder type.
     */
    private ColumnType argumentPlaceholderType(
        PlaceholderOccurrence occurrence,
        ScannedQuery scanned
    ) {
        if (occurrence.call() == null) {
            return null;
        }

        CatalogueCall call = analyzer.projectionResolver.catalogueCall(occurrence.call(), scanned);

        return call == null
            ? null
            : analyzer.functionCatalogue.placeholderType(
                call.name(),
                call.form(),
                call.arguments().size(),
                occurrence.argument()
            );
    }

    /**
     * The message about one placeholder occurrence no clause of the query typed
     * and no cast states the type of, which the SQL parser reported together
     * with where the query writes it.
     */
    String untypedPlaceholder(
        PlaceholderOccurrence occurrence,
        List<String> names
    ) {
        String spelled = spelledPlaceholder(occurrence.placeholder(), names);

        return UNTYPED_PLACEHOLDER_REJECTION.formatted(spelled, occurrence.enclosing(), spelled);
    }

    /**
     * One placeholder expression as the query spells it, which is its own name
     * for a named placeholder and its index for an indexed one. Every other
     * placeholder form is already rejected before a placeholder is spelled.
     */
    private String spelledPlaceholder(ParamRef placeholder, List<String> names) {
        int index = placeholder.number();

        return index >= 1 && index <= names.size()
            ? QueryAnalyzer.NAME_PREFIX + names.get(index - 1)
            : "$" + index;
    }

    /**
     * The occurrence the SQL parser reported for one placeholder expression of
     * the parsed source, which every placeholder of that source has.
     */
    PlaceholderOccurrence occurrenceOf(ParsedSql parsedSql, ParamRef placeholder) {
        return parsedSql.placeholders().stream()
            .filter(occurrence -> occurrence.location() == placeholder.location())
            .findFirst()
            .orElseThrow(
                () -> new IllegalStateException(
                    "A placeholder is not a reported placeholder occurrence."
                )
            );
    }

    /**
     * Requires that the occurrences resolved against the schema are exactly the
     * placeholder tokens the SQL parser reported, in the same textual order, so
     * that every executable {@code ?} position has one typed binding source.
     */
    List<Integer> requireAccountedOccurrences(ParsedSql parsedSql, List<QueryParameter> occurrences) {
        List<Integer> analyzed = occurrences.stream()
            .map(QueryParameter::index)
            .toList();

        List<Integer> compiled = parsedSql.parameters().indexes();
        List<String> names = parsedSql.parameters().names();

        if (!analyzed.equals(compiled)) {
            throw new UnsupportedOperationException(
                "SQL placeholders %s are not the analyzed parameters %s; a placeholder is in an unsupported location"
                    .formatted(
                        describePlaceholders(compiled, names),
                        describePlaceholders(analyzed, names)
                    )
            );
        }

        return analyzed;
    }

    /**
     * Writes a list of logical parameter numbers as the query spells its
     * placeholders, which is {@code :name} for a named query and the number
     * itself for an indexed one.
     */
    private String describePlaceholders(List<Integer> indexes, List<String> names) {
        if (names.isEmpty()) {
            return indexes.toString();
        }

        return indexes.stream()
            .map(index -> describePlaceholder(index, names))
            .collect(Collectors.joining(", ", "[", "]"));
    }

    /** Writes one logical parameter as the query spells its placeholder. */
    String describePlaceholder(int index, List<String> names) {
        return names.isEmpty()
            ? "$" + index
            : QueryAnalyzer.NAME_PREFIX + names.get(index - 1);
    }

    /**
     * Retains one parameter per placeholder index in logical index order. A
     * repeated index keeps the name and type of its first occurrence, except
     * that a list takes the type {@link #textLists} binds it as, and is
     * accepted only when every occurrence resolves to the same Java type. It is
     * nullable when any of its occurrences is, because a {@code null} argument
     * is bound at every position of the index and one position giving it a
     * meaning is enough, and it counts rows when any of its occurrences does.
     */
    List<QueryParameter> toParameters(
        List<QueryParameter> occurrences,
        Map<Integer, QueryParameter> textLists,
        List<String> names
    ) {
        Map<Integer, QueryParameter> parametersByIndex = new LinkedHashMap<>();

        for (QueryParameter occurrence : occurrences) {
            QueryParameter parameter = parametersByIndex.putIfAbsent(occurrence.index(), occurrence);

            if (parameter != null) {
                requireSameParameterType(parameter, occurrence, names);

                if (occurrence.nullable()) {
                    parameter = parameter.asNullable();
                }

                if (occurrence.rowCount()) {
                    parameter = parameter.asRowCount();
                }

                parametersByIndex.put(parameter.index(), parameter);
            }
        }

        textLists.forEach(
            (index, occurrence) -> parametersByIndex.computeIfPresent(
                index,
                (key, parameter) -> parameter.asTypeOf(occurrence)
            )
        );

        List<QueryParameter> parameters = parametersByIndex.values().stream()
            .sorted(Comparator.comparingInt(QueryParameter::index))
            .toList();

        requireContiguousIndexes(parameters);

        return parameters;
    }

    /**
     * Requires two occurrences of one placeholder index to have the same type.
     * An enum occurrence is the same type only as an occurrence of the same
     * enum type, because each enum type generates a Java type of its own; every
     * other occurrence is compared by the Java type it resolves to. An array
     * occurrence is a list of its element's Java type, so it is never the same
     * type as an occurrence of that element.
     */
    private void requireSameParameterType(
        QueryParameter parameter,
        QueryParameter occurrence,
        List<String> names
    ) {
        if (parameterGroups.isSameType(parameter, occurrence)) {
            return;
        }

        String spelled = describePlaceholder(parameter.index(), names);
        String remedy = CONFLICTING_TYPES_REMEDY.formatted(spelled);

        if (!names.isEmpty()) {
            throw new UnsupportedOperationException(
                "Placeholder %s has conflicting types: %s and %s"
                    .formatted(
                        spelled,
                        parameterGroups.describeType(parameter),
                        parameterGroups.describeType(occurrence)
                    ) + remedy
            );
        }

        throw new UnsupportedOperationException(
            "Placeholder $%d has conflicting types: %s from '%s' and %s from '%s'"
                .formatted(
                    parameter.index(),
                    parameterGroups.describeType(parameter),
                    parameter.name(),
                    parameterGroups.describeType(occurrence),
                    occurrence.name()
                ) + remedy
        );
    }

    private void requireContiguousIndexes(List<QueryParameter> parameters) {
        for (int index = 0; index < parameters.size(); index++) {
            if (parameters.get(index).index() != index + 1) {
                throw new UnsupportedOperationException(
                    "Placeholder indexes must start at $1 without gaps, but were %s"
                        .formatted(
                            parameters.stream()
                                .map(QueryParameter::index)
                                .toList()
                        )
                );
            }
        }
    }

    /**
     * Resolves the parameters the clauses of a read type over its whole level,
     * which are the {@code WHERE} parameters, the {@code HAVING} parameters,
     * and the pagination parameters. Each join condition types its own
     * placeholders over its join group where its sources are resolved, and
     * binding order comes from the textual placeholder order the parser
     * reported, not from the order the clauses are analyzed in. The level is also
     * searched for {@link RepeatedPlaceholders}.
     */
    void resolveBindingParameters(
        SelectStmt plainSelect,
        Scope scope,
        Analysis analysis
    ) {
        if (plainSelect.whereClause() != null) {
            resolveParameters(
                plainSelect.whereClause(),
                scope,
                analysis
            );
        }

        if (plainSelect.havingClause() != null) {
            resolveHavingParameters(
                plainSelect.havingClause(),
                scope,
                analysis
            );
        }

        resolvePaginationParameters(plainSelect, analysis.placeholders());

        analysis.repeatedPlaceholders().find(analyzer, plainSelect, scope);
    }

    /**
     * Resolves the parameters a {@code HAVING} predicate types from the
     * aggregates it compares, over the level the predicate stands in. The rules
     * descend through {@code AND}, {@code OR}, and {@code NOT} as the predicate
     * rules of a {@code WHERE} clause do, and every other expression of the
     * clause reaches the database as written, so PostgreSQL rather than sqlcj
     * checks it.
     */
    private void resolveHavingParameters(
        Node expression,
        Scope scope,
        Analysis analysis
    ) {
        if (expression instanceof BoolExpr predicate) {
            for (Node argument : predicate.args()) {
                resolveHavingParameters(argument, scope, analysis);
            }

            return;
        }

        if (!(expression instanceof A_Expr comparison)) {
            return;
        }

        recordComparedOperands(comparison, scope, analysis);

        if (
            comparison.kind() == A_Expr_Kind.AEXPR_OP
                && COLUMN_TYPED_OPERATORS.contains(operatorName(comparison))
        ) {
            resolveHavingComparison(comparison, scope, analysis);
        }
    }

    /**
     * The operator one expression names, as PostgreSQL stores it, and the empty
     * text for an expression that names none, which the projection rules read
     * too, so that one expression's operator is read the same way wherever it
     * stands.
     */
    String operatorName(A_Expr expression) {
        List<Node> name = expression.name();

        return name.size() == 1 && name.get(0) instanceof StringValue operator
            ? operator.sval()
            : "";
    }

    /**
     * Resolves the parameter one {@code HAVING} comparison types, which is an
     * uncast placeholder written on either side of a typed aggregate: it takes
     * that aggregate's type and its column name, as a placeholder compared with
     * a column does, and is non-null for the same reason. The six comparisons
     * {@link #isColumnTypedComparison} names that the parser reports as
     * comparison operators compare one aggregated value this way; every other
     * operator of the clause states no such value.
     *
     * <p>The parameter is deferred rather than recorded, because a clause or a
     * cast elsewhere in the query may state the type sqlcj writes at every
     * occurrence of it, as a catalogue argument position is deferred.
     */
    private void resolveHavingComparison(
        A_Expr comparison,
        Scope scope,
        Analysis analysis
    ) {
        Placeholders placeholders = analysis.placeholders();

        Node left = comparison.lexpr();
        Node right = comparison.rexpr();

        Placeholder leftPlaceholder = placeholders.of(left);

        if (leftPlaceholder != null) {
            deferHavingAggregateParameter(leftPlaceholder, left, right, scope, analysis);
            return;
        }

        Placeholder rightPlaceholder = placeholders.of(right);

        if (rightPlaceholder != null) {
            deferHavingAggregateParameter(rightPlaceholder, right, left, scope, analysis);
        }
    }

    /**
     * Defers the parameter of one uncast placeholder compared with an
     * aggregate in {@code HAVING}, where that aggregate is one the projection
     * rules type a result column of. An aggregate they type none of — a
     * {@code MIN} or {@code MAX} of a type PostgreSQL defines neither for, an
     * {@code array_agg}, a grouped column, and arithmetic — states no type, so
     * such a placeholder keeps needing a cast.
     */
    private void deferHavingAggregateParameter(
        Placeholder placeholder,
        Node value,
        Node aggregate,
        Scope scope,
        Analysis analysis
    ) {
        Placeholders placeholders = analysis.placeholders();
        org.sqlcj.schema.Column column = havingAggregateColumn(aggregate, scope);

        if (column == null) {
            return;
        }

        requireNoDomainArray(aggregate, column, List.of(value), scope, analysis);

        placeholders.recordDeferred(
            placeholder,
            toParameter(
                placeholder,
                column.name(),
                column.type(),
                column.enumType(),
                column.array(),
                column.blankPadded(),
                false,
                placeholders.override(column)
            )
        );
    }

    /**
     * The result column one compared aggregate of a {@code HAVING} predicate
     * states, and {@code null} for every expression the projection rules type
     * none of.
     *
     * <p>The aggregate's own references are read as the operand of a cast is,
     * not as a projection's are: the clause reaches the database as written, so
     * nothing in it is required to resolve. A reference the level in scope has
     * states its column, while one no source of it exposes — a whole-row
     * reference such as {@code count(u)}, a system column such as
     * {@code count(xmin)}, an ambiguous reference, and the qualifier of
     * {@code count(x.*)} no source exposes — states no type, as a column the
     * schema recorded without a mapped type does. Such a comparison therefore
     * types nothing rather than rejecting a query PostgreSQL itself accepts.
     *
     * <p>The aggregate is read without an alias and as a projection that names
     * its result columns reads it, so the column it states carries the name
     * PostgreSQL gives it, which an indexed placeholder takes as its parameter
     * name.
     */
    private org.sqlcj.schema.Column havingAggregateColumn(Node aggregate, Scope scope) {
        if (!(aggregate instanceof FuncCall call)) {
            return null;
        }

        if (call.aggFilter() != null && call.over() == null) {
            return leavesFilteredCountUntyped(call, scope)
                ? null
                : analyzer.projectionResolver.filteredCountColumn(call, null, scope, true);
        }

        if (call.aggFilter() != null || call.over() != null) {
            return null;
        }

        return analyzer.projectionResolver.leavesAggregateUntyped(call, scope, false)
            ? null
            : analyzer.projectionResolver.aggregateColumn(call, null, scope, true, null);
    }

    /**
     * Reports whether the filtered-{@code COUNT} rule states no type for one
     * compared analytic expression, which is a count of a reference the level
     * in scope does not have, read as {@link ProjectionResolver#leavesAggregateUntyped} reads the
     * same reference of a plain call written where nothing must resolve.
     *
     * <p>A {@code COUNT} never reads its argument's type, so only the reference
     * decides here, and an argument that is no reference at all reaches the
     * database as written, as a plain {@code COUNT}'s does.
     */
    private boolean leavesFilteredCountUntyped(FuncCall analytic, Scope scope) {
        if (analytic.args().isEmpty()) {
            return false;
        }

        Node argument = analytic.args().get(0);

        if (
            argument instanceof ColumnRef reference
                && !reference.fields().isEmpty()
                && reference.fields().get(reference.fields().size() - 1) instanceof A_Star
        ) {
            return analyzer.sources
                .lookupSource(scope, WrittenNames.qualifier(scope.scanned(), reference))
                .isEmpty();
        }

        ColumnRef column = analyzer.sources.directColumn(argument);

        return column != null && analyzer.sources.lookupColumn(column, scope).isEmpty();
    }

    /**
     * Resolves the pagination parameters, which are the {@code LIMIT} row count
     * and the {@code OFFSET} value. Either value binds one parameter named after
     * its own clause, or after the placeholder when the placeholder is named.
     * PostgreSQL stores {@code OFFSET a LIMIT b} exactly like
     * {@code LIMIT b OFFSET a}, so the two bind in the order the parser reported
     * their placeholders, not in the order they are resolved here.
     *
     * <p>The clauses page a plain {@code SELECT} and the result of a set
     * operation by the same rules, so either query states them.
     */
    void resolvePaginationParameters(SelectStmt select, Placeholders placeholders) {
        resolvePaginationValue(select.limitCount(), LIMIT_PARAMETER_NAME, placeholders);
        resolvePaginationValue(select.limitOffset(), OFFSET_PARAMETER_NAME, placeholders);
    }

    /**
     * Resolves one pagination value: a placeholder, which counts rows and is
     * therefore an {@code INTEGER} no type override applies to, or a cast
     * placeholder, which states its own type and keeps its clause's name. Every
     * other value reaches the database as written.
     */
    private void resolvePaginationValue(
        Node value,
        String name,
        Placeholders placeholders
    ) {
        Placeholder placeholder = placeholders.of(value);

        if (placeholder != null) {
            placeholders.record(
                placeholder,
                toParameter(
                    placeholder,
                    name,
                    ColumnType.INTEGER,
                    null,
                    false,
                    false,
                    false,
                    null
                ).asRowCount()
            );

            return;
        }

        CastPlaceholder cast = placeholders.ofCast(value);

        if (cast != null) {
            addCastParameter(cast, name, placeholders);
        }
    }

    /**
     * Resolves the parameters one predicate types, over the level the predicate
     * stands in. A negated predicate states the same operands as the predicate
     * it negates, so the rules descend through {@code NOT} as they do through
     * {@code AND}, {@code OR}, and parentheses.
     *
     * <p>A subquery of {@code EXISTS}, which {@code NOT EXISTS} negates, is
     * analyzed as the level inside this one.
     */
    void resolveParameters(
        Node expression,
        Scope scope,
        Analysis analysis
    ) {
        if (expression instanceof BoolExpr predicate) {
            for (Node argument : predicate.args()) {
                resolveParameters(argument, scope, analysis);
            }

            return;
        }

        if (expression instanceof SubLink subquery) {
            resolveSubLink(subquery, scope, analysis);

            return;
        }

        if (expression instanceof NullTest isNull) {
            resolveIsNullExpression(isNull, scope);

            return;
        }

        if (!(expression instanceof A_Expr predicate)) {
            return;
        }

        recordComparedOperands(predicate, scope, analysis);

        switch (predicate.kind()) {
            case AEXPR_IN -> resolveInExpression(predicate, scope, analysis);
            case AEXPR_LIKE, AEXPR_ILIKE -> resolveLikeExpression(predicate, scope, analysis);
            case AEXPR_BETWEEN, AEXPR_NOT_BETWEEN, AEXPR_BETWEEN_SYM, AEXPR_NOT_BETWEEN_SYM ->
                resolveBetweenExpression(predicate, scope, analysis);
            case AEXPR_OP_ANY -> resolveAnyComparison(predicate, scope, analysis);
            case AEXPR_OP_ALL -> resolveAllComparison(predicate, scope, analysis);
            case AEXPR_DISTINCT, AEXPR_NOT_DISTINCT ->
                resolveParameterComparison(predicate, scope, analysis);
            case AEXPR_OP -> {
                if (JSON_KEY_OPERATORS.contains(operatorName(predicate))) {
                    resolveJsonKeyExistence(predicate, scope, analysis);
                } else {
                    resolveParameterComparison(predicate, scope, analysis);
                }
            }
            default -> {
            }
        }
    }

    /**
     * Resolves one predicate written with a subquery, which is the level inside
     * the level the predicate stands in.
     *
     * <p>An {@code IN (SELECT ...)} predicate states its tested value beside the
     * subquery, so a direct column there resolves against the level the
     * predicate stands in, as a comparison's operand does. Every other subquery
     * predicate states the rows of its own query alone.
     */
    private void resolveSubLink(SubLink subquery, Scope scope, Analysis analysis) {
        if (subquery.subLinkType() == SubLinkType.ANY_SUBLINK) {
            ColumnRef column = analyzer.sources.directColumn(subquery.testexpr());

            if (column != null) {
                analyzer.sources.resolveColumn(column, scope);
            }
        }

        if (subquery.subselect() instanceof SelectStmt select) {
            analyzer.analyzePredicateSubquery(select, scope, analysis);
        }
    }

    /**
     * Resolves one JSONB key-existence predicate, written {@code ?},
     * {@code ?|}, or {@code ?&}. A direct column on either side resolves
     * against the level the predicate stands in, as a comparison's operand
     * does.
     *
     * <p>PostgreSQL fixes the key type of each operator, so an uncast
     * placeholder written as the right operand binds {@code text} for
     * {@code ?} and {@code text[]} for {@code ?|} and {@code ?&}, named after
     * itself when named and after its own index otherwise. Every other operand
     * keeps the rules of the expression it is, so a cast placeholder states its
     * own type.
     */
    private void resolveJsonKeyExistence(
        A_Expr json,
        Scope scope,
        Analysis analysis
    ) {
        Placeholders placeholders = analysis.placeholders();

        ColumnRef leftColumn = analyzer.sources.directColumn(json.lexpr());

        if (leftColumn != null) {
            analyzer.sources.resolveColumn(leftColumn, scope);
        }

        Node right = json.rexpr();
        ColumnRef rightColumn = analyzer.sources.directColumn(right);

        if (rightColumn != null) {
            analyzer.sources.resolveColumn(rightColumn, scope);
        }

        Placeholder placeholder = placeholders.of(right);

        if (placeholder != null) {
            addParameter(
                placeholder,
                indexedParameterName(placeholder),
                ColumnType.TEXT,
                null,
                !JSON_KEY_OPERATOR.equals(operatorName(json)),
                false,
                false,
                placeholders.override(ColumnType.TEXT, null, false),
                placeholders
            );
        }
    }

    /**
     * Resolves one {@code IN} or {@code NOT IN} predicate over a written list. A
     * tested direct column resolves against the level the predicate stands in,
     * and each listed value is typed from it.
     *
     * <p>PostgreSQL states a membership query as a subquery predicate of its
     * own, which {@link #resolveSubLink} analyzes as the level inside this one.
     */
    private void resolveInExpression(A_Expr in, Scope scope, Analysis analysis) {
        ColumnRef column = analyzer.sources.directColumn(in.lexpr());

        if (column == null) {
            return;
        }

        org.sqlcj.schema.Column schemaColumn = analyzer.sources.resolveColumn(column, scope).column();

        Node rightExpression = in.rexpr();

        if (rightExpression instanceof NodeList expressionList) {
            requireNoDomainArray(in.lexpr(), schemaColumn, expressionList.items(), scope, analysis);

            for (Node expression : expressionList.items()) {
                resolveColumnValue(expression, schemaColumn, analysis.placeholders());
            }

            return;
        }

        resolveInExpression(
            rightExpression,
            schemaColumn,
            scope,
            analysis
        );
    }

    private void resolveInExpression(
        Node expression,
        org.sqlcj.schema.Column schemaColumn,
        Scope scope,
        Analysis analysis
    ) {
        Placeholders placeholders = analysis.placeholders();

        Placeholder placeholder = placeholders.of(expression);

        if (placeholder != null) {
            addParameter(placeholder, schemaColumn, placeholders);
            return;
        }

        if (expression instanceof BoolExpr predicate) {
            for (Node argument : predicate.args()) {
                resolveInExpression(argument, schemaColumn, scope, analysis);
            }

            return;
        }

        CastPlaceholder cast = placeholders.ofCast(expression);

        if (cast != null) {
            addCastParameter(cast, schemaColumn.name(), placeholders);
        }
    }

    /**
     * Resolves the pattern parameter of {@code <column> LIKE $N} or
     * {@code <column> ILIKE $N}, typed from the tested text column. A pattern
     * that binds no placeholder reaches the database as written, so a literal
     * pattern stays unanalyzed.
     *
     * <p>A cast pattern states its own type, so the pattern shape and the
     * tested column's type restrict only an uncast pattern, which takes the
     * tested column's type. A cast pattern keeps the tested column's name only
     * in the shape that accepts an uncast pattern, because only there would an
     * uncast pattern be named after that column; in every other shape it is
     * named after its own placeholder.
     */
    private void resolveLikeExpression(
        A_Expr like,
        Scope scope,
        Analysis analysis
    ) {
        Placeholders placeholders = analysis.placeholders();

        Node left = like.lexpr();
        Node right = like.rexpr();

        if (placeholders.of(left) != null) {
            throw new UnsupportedOperationException(
                "A LIKE placeholder must be the pattern, not the tested value."
            );
        }

        Placeholder pattern = placeholders.of(right);

        if (pattern != null) {
            if (isNegatedMatch(like)) {
                throw new UnsupportedOperationException(
                    NEGATED_LIKE_REJECTION.formatted(pattern.spelled())
                );
            }

            ColumnRef testedColumn = analyzer.sources.directColumn(left);

            if (testedColumn == null) {
                return;
            }

            org.sqlcj.schema.Column schemaColumn = analyzer.sources.resolveColumn(testedColumn, scope).column();

            analyzer.sources.requireSupportedType(schemaColumn);

            addPlainParameter(
                pattern,
                requireTextColumn(schemaColumn),
                placeholders
            );

            return;
        }

        CastPlaceholder castPattern = placeholders.ofCast(right);
        ColumnRef testedColumn = analyzer.sources.directColumn(left);

        if (
            castPattern != null
                && !isNegatedMatch(like)
                && testedColumn != null
        ) {
            addCastParameter(
                castPattern,
                analyzer.sources.resolveColumn(testedColumn, scope).column().name(),
                placeholders
            );
        }
    }

    /**
     * Whether a {@code LIKE} expression is negated, whose uncast pattern this
     * subset does not type and whose cast pattern is not named after the tested
     * column.
     *
     * <p>PostgreSQL names a negated match with a {@code !} operator, so the
     * operator itself states the negation. Every other shape states no pattern
     * this subset could type at all: an {@code ESCAPE} clause and
     * {@code SIMILAR TO} wrap their pattern in a call of PostgreSQL's own, and
     * {@code LIKE BINARY} casts it, so none of them writes a placeholder here
     * and each keeps the rejection its own form states.
     */
    private boolean isNegatedMatch(A_Expr like) {
        return operatorName(like).startsWith("!");
    }

    /**
     * Requires a text column, because the pattern parameter takes the tested
     * column's type and only a character type makes that type a pattern.
     * {@code citext} is one, so a pattern of one matches case-insensitively
     * as PostgreSQL's own {@code citext} {@code LIKE} does.
     */
    private org.sqlcj.schema.Column requireTextColumn(org.sqlcj.schema.Column column) {
        boolean text = column.type() == ColumnType.VARCHAR
            || column.type() == ColumnType.TEXT
            || column.type() == ColumnType.CITEXT;

        if (!text || column.array()) {
            throw new UnsupportedOperationException(
                ("A LIKE pattern placeholder requires a VARCHAR, TEXT, or CITEXT column,"
                    + " but %s is %s.")
                    .formatted(
                        column.name(),
                        column.array()
                            ? column.type() + "[]"
                            : column.type()
                    )
            );
        }

        return column;
    }

    /**
     * Resolves the tested column of {@code IS NULL} and {@code IS NOT NULL}
     * against the query analyzer.sources. The predicate names no parameter after its
     * tested value, so a tested value that is not a direct column is left to
     * the cast that types its own placeholder.
     */
    private void resolveIsNullExpression(NullTest isNull, Scope scope) {
        ColumnRef tested = analyzer.sources.directColumn(isNull.arg());

        if (tested != null) {
            analyzer.sources.resolveColumn(tested, scope);
        }
    }

    /**
     * Resolves the bounds of {@code <column> BETWEEN $a AND $b} and its
     * negation, typing each placeholder bound from the tested column and adding
     * the start bound before the end bound. A bound that binds no placeholder
     * reaches the database as written, so a range of literal bounds stays
     * unanalyzed.
     */
    private void resolveBetweenExpression(
        A_Expr between,
        Scope scope,
        Analysis analysis
    ) {
        Placeholders placeholders = analysis.placeholders();

        if (!(between.rexpr() instanceof NodeList bounds) || bounds.items().size() != 2) {
            return;
        }

        Node left = between.lexpr();
        Node start = bounds.items().get(0);
        Node end = bounds.items().get(1);

        if (placeholders.of(left) != null) {
            return;
        }

        ColumnRef testedColumn = analyzer.sources.directColumn(left);

        if (testedColumn != null && (bindsValue(start, placeholders) || bindsValue(end, placeholders))) {
            org.sqlcj.schema.Column schemaColumn = analyzer.sources.resolveColumn(testedColumn, scope).column();

            requireNoDomainArray(left, schemaColumn, bounds.items(), scope, analysis);

            resolveColumnValue(start, schemaColumn, placeholders);
            resolveColumnValue(end, schemaColumn, placeholders);
        }
    }

    /**
     * Resolves the operands of one comparison, which names a parameter after
     * the column it compares. A placeholder compared with a column takes that
     * column's type, and a cast placeholder states its own type and keeps the
     * column's name. A placeholder inside the {@code = ANY(p)} form takes a
     * list of the compared column's values. Every other operand contributes
     * only the parameters its own cast placeholders state.
     *
     * <p>An operand that is a subquery states its own value rather than a
     * column's, so it is analyzed as the level inside the one the comparison
     * stands in and types no parameter of this comparison.
     *
     * <p>Arithmetic inside either operand types the placeholders it writes
     * beside a numeric column, which the comparison's own rules never reach.
     *
     * <p>{@code IS [NOT] DISTINCT FROM} and the regular-expression matches
     * {@code ~}, {@code ~*}, {@code !~}, and {@code !~*} compare one column
     * value as a comparison does and so are resolved by these same rules.
     *
     * <p>PostgreSQL states {@code <column> = ANY(p)} as an operator of its own,
     * so {@link #resolveAnyComparison} resolves the list it looks a value up in.
     */
    private void resolveParameterComparison(
        A_Expr comparison,
        Scope scope,
        Analysis analysis
    ) {
        Placeholders placeholders = analysis.placeholders();

        Node left = comparison.lexpr();
        Node right = comparison.rexpr();

        resolveArithmeticParameters(left, scope, placeholders);
        resolveArithmeticParameters(right, scope, placeholders);

        if (resolveComparisonSubqueries(left, right, scope, analysis)) {
            return;
        }

        Placeholder leftPlaceholder = placeholders.of(left);
        Placeholder rightPlaceholder = placeholders.of(right);

        ColumnRef leftColumn = analyzer.sources.directColumn(left);
        ColumnRef rightColumn = analyzer.sources.directColumn(right);

        if (leftColumn != null && rightPlaceholder != null) {
            org.sqlcj.schema.Column compared = analyzer.sources.resolveColumn(leftColumn, scope).column();

            if (matchesPattern(comparison)) {
                addPlainParameter(rightPlaceholder, compared, placeholders);
            } else {
                requireNoDomainArray(left, compared, List.of(right), scope, analysis);
                addParameter(rightPlaceholder, compared, placeholders);
            }

            return;
        }

        if (leftPlaceholder != null && rightColumn != null) {
            org.sqlcj.schema.Column compared = analyzer.sources.resolveColumn(rightColumn, scope).column();

            requireNoDomainArray(right, compared, List.of(left), scope, analysis);
            addParameter(leftPlaceholder, compared, placeholders);

            return;
        }

        if (isColumnTypedComparison(comparison)) {
            if (rightPlaceholder != null && readsJsonText(left)) {
                if (matchesPattern(comparison)) {
                    addPlainParameter(
                        rightPlaceholder,
                        new org.sqlcj.schema.Column(
                            indexedParameterName(rightPlaceholder),
                            ColumnType.TEXT,
                            false
                        ),
                        placeholders
                    );
                } else {
                    addJsonTextParameter(rightPlaceholder, placeholders);
                }

                return;
            }

            if (leftPlaceholder != null && readsJsonText(right)) {
                addJsonTextParameter(leftPlaceholder, placeholders);
                return;
            }

            if (leftColumn != null) {
                CastPlaceholder cast = placeholders.ofCast(right);

                if (cast != null) {
                    addCastParameter(
                        cast,
                        analyzer.sources.resolveColumn(leftColumn, scope).column().name(),
                        placeholders
                    );
                }
            } else if (rightColumn != null) {
                CastPlaceholder cast = placeholders.ofCast(left);

                if (cast != null) {
                    addCastParameter(
                        cast,
                        analyzer.sources.resolveColumn(rightColumn, scope).column().name(),
                        placeholders
                    );
                }
            }
        }
    }

    /**
     * Rejects an array of a domain beside a value that is an uncast placeholder,
     * which would take its type. A cast placeholder states a type of its own, so
     * such a comparison is the database's to check.
     */
    private void requireNoDomainArray(
        Node expression,
        org.sqlcj.schema.Column column,
        List<Node> values,
        Scope scope,
        Analysis analysis
    ) {
        if (!column.array() || column.elementDomain() == null) {
            return;
        }

        values.stream()
            .map(analysis.placeholders()::of)
            .filter(Objects::nonNull)
            .findFirst()
            .ifPresent(placeholder -> {
                String written = scope.scanned().writtenGroup(expression);

                throw new UnsupportedOperationException(
                    DOMAIN_ARRAY_REJECTION.formatted(
                        written,
                        column.elementDomain(),
                        placeholder.spelled(),
                        analyzer.sqlParser.readsAsCastOf(written, expression)
                            ? written
                            : "(" + written + ")",
                        elementCastType(column, analysis)
                    )
                );
            });
    }

    /**
     * The element type both casts of a domain's array name. A blank-padded type is
     * {@code text}, because sqlcj reads no cast to {@code bpchar}.
     */
    private String elementCastType(org.sqlcj.schema.Column column, Analysis analysis) {
        if (column.blankPadded()) {
            return "text";
        }

        return column.type() == ColumnType.ENUM
            ? NameChecker.shown(
                new NameScope.Name(
                    column.enumType(),
                    EnumType.named(analysis.schema().enums(), column.enumType()).sqlName()
                ),
                analyzer.sqlParser
            )
            : analyzer.setOperationResolver.scalarSqlType(column);
    }

    /**
     * Reports whether one comparison matches its left operand with the pattern
     * its right operand states, whether or not it names the operator's schema.
     */
    private boolean matchesPattern(A_Expr comparison) {
        List<Node> name = comparison.name();

        return comparison.kind() == A_Expr_Kind.AEXPR_OP
            && !name.isEmpty()
            && name.get(name.size() - 1) instanceof StringValue operator
            && PATTERN_OPERATORS.contains(operator.sval());
    }

    /**
     * Records the parameter of one uncast placeholder compared with the
     * {@code text} result of a JSON path, which binds {@code text} named after
     * itself when it is named and after its own index otherwise, as a key of
     * the key-existence operators does.
     */
    private void addJsonTextParameter(Placeholder placeholder, Placeholders placeholders) {
        addParameter(
            placeholder,
            indexedParameterName(placeholder),
            ColumnType.TEXT,
            null,
            false,
            false,
            false,
            placeholders.override(ColumnType.TEXT, null, false),
            placeholders
        );
    }

    /**
     * Reports whether one operand is a JSON path whose written result is
     * {@code text}, which is a path whose last step is {@code ->>} or
     * {@code #>>}. A path whose last step is {@code ->} or {@code #>} returns
     * {@code json} or {@code jsonb}, so it types no placeholder written beside
     * it.
     *
     * <p>PostgreSQL nests each earlier step inside the operator written after
     * it, so the last step of a written path is the operator of the path's own
     * node.
     */
    boolean readsJsonText(Node operand) {
        return operand instanceof A_Expr json
            && json.kind() == A_Expr_Kind.AEXPR_OP
            && JSON_TEXT_OPERATORS.contains(operatorName(json));
    }

    /**
     * Resolves the parameters arithmetic types inside one expression of a
     * clause that reads a row. A placeholder written as a direct operand of
     * {@code +}, {@code -}, {@code *}, or {@code /} beside a direct numeric
     * column takes that column's type and name, as PostgreSQL types such a
     * placeholder from the other operand, and a named placeholder keeps its
     * own name. The rule reads through nested arithmetic and through a pair of
     * parentheses around one expression, so {@code visits + :a + 1} and
     * {@code (score + :b) * 2} type their placeholders as the innermost
     * operator writes them.
     *
     * <p>A direct placeholder or cast operand of the clause itself is none of
     * these nodes, so the clause's own rules keep typing it. Every other
     * operand, among them a signed placeholder, a function argument, and a
     * placeholder written beside a computed expression, states no column, so it
     * keeps needing a cast.
     *
     * <p>PostgreSQL's tree states no parenthesis of an expression, so a
     * parenthesized operand is the expression it encloses.
     */
    void resolveArithmeticParameters(
        Node expression,
        Scope scope,
        Placeholders placeholders
    ) {
        if (!(expression instanceof A_Expr arithmetic) || !isArithmetic(arithmetic)) {
            return;
        }

        Node left = arithmetic.lexpr();
        Node right = arithmetic.rexpr();

        resolveArithmeticOperand(left, right, scope, placeholders);
        resolveArithmeticOperand(right, left, scope, placeholders);

        resolveArithmeticParameters(left, scope, placeholders);
        resolveArithmeticParameters(right, scope, placeholders);
    }

    /**
     * Reports whether one binary expression is an arithmetic operator that
     * types a placeholder from the column it is written beside. {@code %} is
     * none of them, because the decision names exactly the four operators
     * PostgreSQL was probed with.
     */
    private boolean isArithmetic(A_Expr expression) {
        return expression.kind() == A_Expr_Kind.AEXPR_OP
            && expression.lexpr() != null
            && expression.rexpr() != null
            && ARITHMETIC_OPERATORS.contains(operatorName(expression));
    }

    /**
     * Types one operand of an arithmetic operator from the operand written
     * beside it. The column is resolved only where the operand is an uncast
     * placeholder, so arithmetic that binds nothing keeps reading its columns
     * where the clause's own rules read them, and a column of an unmapped, a
     * date, time, or interval, or an array type types nothing, which leaves the
     * placeholder to the cast that states its type.
     *
     * <p>The operand is a value of the column's type and not one the column
     * holds, such as the {@code 1} of {@code stock - 1}, so it takes the type's
     * override and not the column's own.
     */
    private void resolveArithmeticOperand(
        Node operand,
        Node sibling,
        Scope scope,
        Placeholders placeholders
    ) {
        Placeholder placeholder = placeholders.of(operand);

        if (placeholder == null) {
            return;
        }

        ColumnRef siblingColumn = analyzer.sources.directColumn(sibling);

        if (siblingColumn == null) {
            return;
        }

        org.sqlcj.schema.Column column = analyzer.sources.resolveColumn(siblingColumn, scope).column();

        if (
            column.array()
                || column.type() == null
                || !QueryAnalyzer.NUMERIC_WIDENING.contains(column.type())
        ) {
            return;
        }

        addParameter(
            placeholder,
            column.name(),
            column.type(),
            null,
            false,
            false,
            false,
            placeholders.override(column.type(), null, false),
            placeholders
        );
    }

    /**
     * Analyzes each operand of one comparison that is a subquery, as the level
     * inside the one the comparison stands in, and reports whether the
     * comparison compares one. No parameter rule of a comparison reads such an
     * operand, so a comparison with one types no parameter of its own and
     * leaves a placeholder beside it to the cast that states its type.
     */
    private boolean resolveComparisonSubqueries(
        Node left,
        Node right,
        Scope scope,
        Analysis analysis
    ) {
        return resolveComparisonSubquery(left, scope, analysis)
            | resolveComparisonSubquery(right, scope, analysis);
    }

    /**
     * Analyzes one operand that is a subquery, as the level inside the one its
     * comparison stands in, and reports whether the operand was one.
     */
    private boolean resolveComparisonSubquery(Node operand, Scope scope, Analysis analysis) {
        if (
            !(operand instanceof SubLink subquery)
                || !(subquery.subselect() instanceof SelectStmt select)
        ) {
            return false;
        }

        analyzer.analyzePredicateSubquery(select, scope, analysis);

        return true;
    }

    /**
     * Reports whether a comparison is one of the supported predicate
     * comparisons, whose operand is a value of the compared column's type and
     * therefore names its parameter after that column. Another operator the
     * parser reports as a comparison, such as the array overlap {@code &&},
     * compares something other than one column value, so a cast placeholder
     * there is named after itself.
     *
     * <p>{@code IS [NOT] DISTINCT FROM} compares one column value as
     * {@code =} does, apart from its reading of {@code NULL}, and each
     * regular-expression match compares one column value with a pattern of the
     * column's own type, so all of them are column-typed comparisons.
     */
    private boolean isColumnTypedComparison(A_Expr comparison) {
        if (
            comparison.kind() == A_Expr_Kind.AEXPR_DISTINCT
                || comparison.kind() == A_Expr_Kind.AEXPR_NOT_DISTINCT
        ) {
            return true;
        }

        if (comparison.kind() != A_Expr_Kind.AEXPR_OP) {
            return false;
        }

        String operator = operatorName(comparison);

        return COLUMN_TYPED_OPERATORS.contains(operator) || MATCH_OPERATORS.contains(operator);
    }

    /**
     * Resolves one {@code <column> = ANY(p)} comparison, which PostgreSQL states
     * as an operator of its own: the compared column is looked up in the list
     * {@code p} states.
     *
     * <p>Only the operator {@code =} looks a value up in a list this subset
     * binds, and only where the compared side is a direct column and the list is
     * itself one parameter's value, which is a placeholder or a cast of one.
     * Every other operator, and a call of a function named {@code any}, such as
     * {@code "ANY"(p)} or {@code pg_catalog.any(p)}, which PostgreSQL reads as a
     * plain call rather than as this operator, binds no list here.
     *
     * <p>Written the other way round, as {@code <placeholder> = ANY(column)},
     * the same operator compares one bound value with the elements of an array
     * column, so {@link #deferArrayElementParameter} types the placeholder from
     * that column's element type instead.
     */
    private void resolveAnyComparison(A_Expr comparison, Scope scope, Analysis analysis) {
        Placeholders placeholders = analysis.placeholders();

        Node left = comparison.lexpr();
        Node right = comparison.rexpr();

        resolveArithmeticParameters(left, scope, placeholders);
        resolveArithmeticParameters(right, scope, placeholders);

        if (!"=".equals(operatorName(comparison))) {
            return;
        }

        ColumnRef leftColumn = analyzer.sources.directColumn(left);

        if (leftColumn == null) {
            deferArrayElementParameter(left, right, scope, placeholders);

            return;
        }

        if (bindsValue(right, placeholders)) {
            resolveAnyListParameter(right, leftColumn, scope, placeholders);
        }
    }

    /**
     * Resolves the parameter one {@code <placeholder> <> ALL(column)} comparison
     * types, which is the only parameter rule of an {@code ALL} comparison:
     * PostgreSQL compares the bound value with the elements of the array column,
     * so the placeholder takes that column's element type. {@code !=} is stored
     * as {@code <>}, so one name states both spellings, and every other operator
     * leaves the placeholder needing a cast.
     */
    private void resolveAllComparison(A_Expr comparison, Scope scope, Analysis analysis) {
        if (!"<>".equals(operatorName(comparison))) {
            return;
        }

        deferArrayElementParameter(
            comparison.lexpr(),
            comparison.rexpr(),
            scope,
            analysis.placeholders()
        );
    }

    /**
     * Defers the parameter of one uncast placeholder compared with the elements
     * of an array column, written {@code :p = ANY(column)} or
     * {@code :p <> ALL(column)}: it takes the column's element type, its enum
     * type and its blank-padded spelling included, is non-null as a compared
     * value is, and is named after its own placeholder or else after the array
     * column.
     *
     * <p>The column is looked up rather than required to resolve, because the
     * comparison reaches the database as written, so a reference no level in
     * scope has, a non-array column, and a column the schema recorded without a
     * mapped type each state nothing and leave the placeholder needing a cast.
     *
     * <p>The parameter is deferred rather than recorded, because a clause, a
     * cast, a catalogue argument position, or a {@code HAVING} comparison
     * elsewhere in the query may state the type sqlcj writes at every occurrence
     * of it.
     */
    private void deferArrayElementParameter(
        Node value,
        Node array,
        Scope scope,
        Placeholders placeholders
    ) {
        Placeholder placeholder = placeholders.of(value);
        ColumnRef reference = analyzer.sources.directColumn(array);

        if (placeholder == null || reference == null) {
            return;
        }

        Optional<org.sqlcj.schema.Column> column = analyzer.sources.lookupColumn(reference, scope)
            .map(ResolvedColumn::column)
            .filter(found -> found.array() && found.type() != null);

        if (column.isEmpty()) {
            return;
        }

        org.sqlcj.schema.Column element = column.get();

        placeholders.recordArrayElement(
            placeholder,
            toParameter(
                placeholder,
                element.name(),
                element.type(),
                element.enumType(),
                false,
                element.blankPadded(),
                false,
                placeholders.override(element)
            )
        );
    }

    /**
     * Resolves the list parameter of {@code <column> = ANY(p)}, which is named
     * after the compared column and is an array of that column's type, so that
     * the generated method takes one list and the runtime binds it as one
     * server array. A null list and an empty list match no row, as PostgreSQL
     * compares a value with no element of either.
     *
     * <p>A cast argument states its own type, as a cast placeholder does
     * anywhere else, and keeps the column's name, so only the column is
     * resolved for it.
     */
    private void resolveAnyListParameter(
        Node argument,
        ColumnRef column,
        Scope scope,
        Placeholders placeholders
    ) {
        org.sqlcj.schema.Column schemaColumn = analyzer.sources.resolveColumn(column, scope).column();
        Placeholder placeholder = placeholders.of(argument);

        if (placeholder == null) {
            addCastParameter(
                placeholders.ofCast(argument),
                schemaColumn.name(),
                placeholders
            );
            return;
        }

        ColumnType type = analyzer.sources.requireSupportedType(schemaColumn);

        requireArrayElementColumn(schemaColumn);

        addParameter(
            placeholder,
            schemaColumn.name(),
            type,
            schemaColumn.enumType(),
            true,
            schemaColumn.blankPadded(),
            false,
            placeholders.override(schemaColumn),
            placeholders
        );
    }

    /**
     * Requires a column an array of whose values sqlcj binds, because the list
     * parameter of {@code = ANY} takes the compared column's type as its
     * element type. An array column's own values are not elements of its type,
     * and the element types the schema maps no array of have no array binding.
     */
    private void requireArrayElementColumn(org.sqlcj.schema.Column column) {
        if (column.array() || !analyzer.columnTypeMapping.isArrayElementType(column.type())) {
            throw new UnsupportedOperationException(
                ("An = ANY placeholder requires a non-array column of a type other than BYTEA, "
                    + "JSON, and JSONB, but %s is %s.")
                    .formatted(
                        column.name(),
                        column.array()
                            ? column.type() + "[]"
                            : column.type()
                    )
            );
        }
    }

    /**
     * Resolves one value of a clause that names its parameter after a column: a
     * placeholder typed from the column, a cast placeholder that states its own
     * type and keeps the column's name, or an expression that is neither, whose
     * own cast placeholders are typed where they stand. A {@code null} bound
     * there has no meaning of its own, as a compared value and an item of an
     * insert's {@code SELECT} are.
     */
    void resolveColumnValue(
        Node value,
        org.sqlcj.schema.Column column,
        Placeholders placeholders
    ) {
        resolveColumnValue(value, column, placeholders, false);
    }

    /**
     * Resolves one value of a clause that names its parameter after a column,
     * stating whether a {@code null} bound there has a meaning, which it has
     * where the value is written into a nullable column and stores SQL
     * {@code NULL} in it.
     */
    void resolveColumnValue(
        Node value,
        org.sqlcj.schema.Column column,
        Placeholders placeholders,
        boolean nullable
    ) {
        Placeholder placeholder = placeholders.of(value);

        if (placeholder != null) {
            addParameter(placeholder, column, placeholders, nullable);
            return;
        }

        CastPlaceholder cast = placeholders.ofCast(value);

        if (cast != null) {
            addCastParameter(cast, column.name(), placeholders, nullable);
        }
    }

    /** Resolves one value a write assigns to a column, by {@link #resolveColumnValue}. */
    void resolveAssignedValue(
        Node value,
        org.sqlcj.schema.Column column,
        Placeholders placeholders,
        boolean nullable
    ) {
        Placeholder placeholder = placeholders.of(value);

        if (placeholder != null) {
            placeholders.recordAssigned(placeholder);
        }

        resolveColumnValue(value, column, placeholders, nullable);
    }

    /**
     * Reports whether an expression is itself the value of one parameter, which
     * is a placeholder or a cast of one.
     */
    private boolean bindsValue(Node value, Placeholders placeholders) {
        return placeholders.of(value) != null || placeholders.ofCast(value) != null;
    }

    /**
     * The name an indexed placeholder takes where no column of the query names
     * it, which is the placeholder's own index. A named placeholder states its
     * name itself, so this name is used only for an indexed one.
     */
    private String indexedParameterName(Placeholder placeholder) {
        return INDEXED_PARAMETER_NAME_PREFIX + placeholder.index();
    }

    /**
     * Records one parameter occurrence a cast types in the clause that names
     * it, which names it after the column whose value it is.
     */
    private void addCastParameter(
        CastPlaceholder cast,
        String name,
        Placeholders placeholders
    ) {
        addCastParameter(cast, name, placeholders, false);
    }

    private void addCastParameter(
        CastPlaceholder cast,
        String name,
        Placeholders placeholders,
        boolean nullable
    ) {
        placeholders.record(cast.placeholder(), toCastParameter(cast, name, nullable, placeholders));
    }

    /** One parameter occurrence a cast types, under the given name. */
    private QueryParameter toCastParameter(
        CastPlaceholder cast,
        String name,
        boolean nullable,
        Placeholders placeholders
    ) {
        ColumnTypeMapping.MappedType type = cast.type();

        return toParameter(
            cast.placeholder(),
            name,
            type.type(),
            type.enumType(),
            type.array(),
            type.blankPadded(),
            nullable,
            placeholders.override(type)
        );
    }

    private void addParameter(
        Placeholder placeholder,
        org.sqlcj.schema.Column column,
        Placeholders placeholders
    ) {
        addParameter(placeholder, column, placeholders, false);
    }

    private void addParameter(
        Placeholder placeholder,
        org.sqlcj.schema.Column column,
        Placeholders placeholders,
        boolean nullable
    ) {
        addParameter(
            placeholder,
            column.name(),
            analyzer.sources.requireSupportedType(column),
            column.enumType(),
            column.array(),
            column.blankPadded(),
            nullable,
            placeholders.override(column),
            placeholders
        );
    }

    /**
     * Records one parameter occurrence a clause of the query typed, stating
     * whether a {@code null} bound at it has a meaning of its own.
     */
    private void addParameter(
        Placeholder placeholder,
        String name,
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded,
        boolean nullable,
        TypeOverride override,
        Placeholders placeholders
    ) {
        placeholders.record(
            placeholder,
            toParameter(
                placeholder,
                name,
                type,
                enumType,
                array,
                blankPadded,
                nullable,
                override
            )
        );
    }

    /**
     * Records one parameter occurrence typed from a column no type override
     * applies to, because the clause does not bind a value of the column's own
     * kind: a pattern a value is matched with.
     */
    private void addPlainParameter(
        Placeholder placeholder,
        org.sqlcj.schema.Column column,
        Placeholders placeholders
    ) {
        placeholders.record(
            placeholder,
            new QueryParameter(
                placeholder.index(),
                placeholder.nameOr(column.name()),
                analyzer.sources.requireSupportedType(column),
                column.enumType(),
                column.array(),
                column.blankPadded(),
                false,
                placeholder.group()
            )
        );
    }

    /**
     * One parameter occurrence, named after its placeholder when the placeholder
     * is named, and otherwise after the column or clause it belongs to, and
     * carrying the parameter group a group placeholder names and the override
     * of the parameter's value, if any.
     */
    private QueryParameter toParameter(
        Placeholder placeholder,
        String name,
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded,
        boolean nullable,
        TypeOverride override
    ) {
        return new QueryParameter(
            placeholder.index(),
            placeholder.nameOr(name),
            type,
            enumType,
            array,
            blankPadded,
            nullable,
            placeholder.group(),
            override
        );
    }

    /**
     * Rejects the placeholder forms an analyzed query must not contain
     * anywhere in its SQL source, including a clause this analyzer does not
     * traverse: an anonymous placeholder, which has no parameter to bind, a
     * named placeholder the compiler did not replace, which the executable SQL
     * would otherwise keep, and indexed and named placeholders in one query,
     * whose parameter order would follow two rules at once. The operator
     * {@code @?} is rejected here too, because its {@code ?} would reach the
     * JDBC driver as a parameter.
     */
    void requireSupportedPlaceholders(ParsedSql parsedSql) {
        if (parsedSql.parameters().hasAnonymousParameter()) {
            throw new UnsupportedOperationException(QueryAnalyzer.ANONYMOUS_PARAMETER_REJECTION);
        }

        List<String> uncompiled = parsedSql.parameters().uncompiledPlaceholders();

        if (!uncompiled.isEmpty()) {
            throw new UnsupportedOperationException(
                QueryAnalyzer.NAMED_PLACEHOLDER_REJECTION.formatted(uncompiled.get(0))
            );
        }

        if (parsedSql.parameters().hasPositionalParameter() && !parsedSql.parameters().names().isEmpty()) {
            throw new UnsupportedOperationException(MIXED_PLACEHOLDER_REJECTION);
        }

        NodeWalk.walk(parsedSql.statement(), node -> {
            if (
                node instanceof A_Expr expression
                    && JSON_PATH_OPERATOR.equals(operatorName(expression))
            ) {
                throw new UnsupportedOperationException(JSON_PATH_OPERATOR_REJECTION);
            }
        });
    }

    /**
     * Rejects a parameter group placeholder in a {@code :batchexec} query,
     * whose method already takes one generated record per row, so a group would
     * be a record inside that record. The first group placeholder of the source
     * is named, with the plain placeholder to write instead.
     */
    void requireNoParameterGroupInBatch(Query query, ParsedSql parsedSql) {
        if (query.type() != QueryType.BATCH_EXEC) {
            return;
        }

        for (String name : parsedSql.parameters().names()) {
            int separator = name.indexOf(QueryAnalyzer.GROUP_SEPARATOR);

            if (separator >= 0) {
                throw new UnsupportedOperationException(
                    BATCH_PARAMETER_GROUP_REJECTION.formatted(
                        QueryAnalyzer.NAME_PREFIX + name,
                        QueryAnalyzer.NAME_PREFIX + name.substring(separator + QueryAnalyzer.GROUP_SEPARATOR.length())
                    )
                );
            }
        }
    }

    /**
     * Rejects the {@code params} option where sqlcj cannot honor it: on a query
     * that uses a parameter group, whose record would stand beside the one the
     * option asks for, naming the first group placeholder of the source with
     * the plain placeholder to write instead, and on a query that binds no
     * parameter, which has no parameter to make a record of.
     */
    void requireUsableParameterRecord(Query query, ParsedSql parsedSql) {
        if (!query.parameterRecord()) {
            return;
        }

        for (String name : parsedSql.parameters().names()) {
            int separator = name.indexOf(QueryAnalyzer.GROUP_SEPARATOR);

            if (separator >= 0) {
                throw new UnsupportedOperationException(
                    PARAMETER_RECORD_GROUP_REJECTION.formatted(
                        QueryAnalyzer.NAME_PREFIX + name,
                        QueryAnalyzer.NAME_PREFIX + name.substring(separator + QueryAnalyzer.GROUP_SEPARATOR.length())
                    )
                );
            }
        }

        if (parsedSql.parameters().indexes().isEmpty()) {
            throw new UnsupportedOperationException(
                PARAMETER_RECORD_WITHOUT_PARAMETER_REJECTION
            );
        }
    }

    /**
     * The compiled placeholders of one query, against which every analyzed
     * placeholder occurrence resolves to its logical parameter.
     */
    Placeholders toPlaceholders(ParsedSql parsedSql, Schema schema) {
        return new Placeholders(
            parsedSql.parameters().names(),
            schema,
            analyzer.columnTypeMapping,
            parsedSql.scanned()
        );
    }
}
