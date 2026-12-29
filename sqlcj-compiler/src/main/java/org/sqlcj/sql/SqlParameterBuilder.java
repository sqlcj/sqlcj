package org.sqlcj.sql;

import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.A_Expr;
import org.sqlcj.pgparser.nodes.A_Expr_Kind;
import org.sqlcj.pgparser.nodes.A_Star;
import org.sqlcj.pgparser.nodes.CoalesceExpr;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NodeList;
import org.sqlcj.pgparser.nodes.NullTest;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeCast;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds the parameters of one read query source from the source itself and the
 * placeholder pass that wrote it, and reports the placeholder and the wildcard
 * occurrences PostgreSQL's tree states.
 *
 * <p>Every placeholder the source writes, whether as a {@code $N} of its own or
 * as a {@code :name} the pass wrote a {@code $n} for, becomes one JDBC
 * {@code ?} of its own, and every other character is copied from the source, so
 * placeholder text inside a string literal, a quoted identifier, a comment, and
 * an identifier stays byte-for-byte unchanged. The built SQL ends at the
 * semicolon that ends the statement; see {@link #statementEnd()}.
 *
 * <p>The JSONB key-existence operators {@code ?}, {@code ?|}, and {@code ?&} are
 * written doubled, which is the escape the JDBC driver reads as the operator
 * itself rather than as a placeholder. A {@code ?} is one of those operators
 * exactly when PostgreSQL read it as a binary operator of that spelling, so a
 * {@code ?} written anywhere else stays an anonymous placeholder.
 */
final class SqlParameterBuilder {

    /** The JSONB key-existence operators, which are written doubled. */
    private static final Set<String> JSON_KEY_OPERATORS = Set.of("?", "?|", "?&");

    /** The character of an anonymous placeholder and of those operators. */
    private static final char ANONYMOUS_PARAMETER = '?';

    /** The token that ends a statement. */
    private static final String STATEMENT_END = ";";

    /** The parameter number of a span that writes no {@code ?} at all. */
    private static final int NO_PARAMETER = -1;

    /**
     * The clause keywords whose own word names the clause a placeholder stands
     * alone in, compared ignoring case and written in upper case.
     */
    private static final List<String> CLAUSE_KEYWORDS = List.of(
        "WHERE",
        "HAVING",
        "LIMIT",
        "OFFSET",
        "FETCH",
        "SELECT",
        "VALUES",
        "SET",
        "RETURNING"
    );

    /**
     * The nodes that state an expression a placeholder stands inside, which are
     * the nodes a diagnostic names a placeholder's surroundings by. Every other
     * node opens the clause the placeholder stands in.
     */
    private static final Set<String> EXPRESSION_NODES = Set.of(
        "A_ArrayExpr",
        "A_Expr",
        "A_Indirection",
        "BoolExpr",
        "BooleanTest",
        "CaseExpr",
        "CaseWhen",
        "CoalesceExpr",
        "CollateClause",
        "CurrentOfExpr",
        "FuncCall",
        "GroupingFunc",
        "MinMaxExpr",
        "NamedArgExpr",
        "NullTest",
        "RowExpr",
        "SQLValueFunction",
        "SubLink",
        "TypeCast",
        "XmlExpr",
        "XmlSerialize"
    );

    /** The query source, as the user wrote it. */
    private final String source;

    /** The source after the placeholder pass. */
    private final PlaceholderPass.PassedSql passed;

    /** The source as PostgreSQL's scanner read it. */
    private final ScannedQuery scanned;

    /** The statement PostgreSQL's grammar read. */
    private final Node statement;

    /** The node each node of the statement stands under. */
    private final Map<Node, Node> parents = new IdentityHashMap<>();

    SqlParameterBuilder(
        String source,
        PlaceholderPass.PassedSql passed,
        ScannedQuery scanned,
        Node statement
    ) {
        this.source = source;
        this.passed = passed;
        this.scanned = scanned;
        this.statement = statement;

        collectParents(statement);
    }

    /**
     * Builds the parameters of the source, collecting its placeholder
     * occurrences into {@code placeholders}, in the textual order of the
     * {@code ?} positions of the built SQL, and its wildcard select items into
     * {@code wildcards}, each with the span it takes in that same SQL.
     */
    SqlParameters build(
        List<PlaceholderOccurrence> placeholders,
        List<WildcardOccurrence> wildcards
    ) {
        List<Edit> edits = edits();

        StringBuilder executableSql = new StringBuilder();
        List<Integer> indexes = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        int copied = 0;

        for (Edit edit : edits) {
            executableSql.append(source, copied, edit.begin());

            if (edit.index() != NO_PARAMETER) {
                indexes.add(edit.index());
                offsets.add(executableSql.length());
            }

            executableSql.append(edit.text());

            copied = edit.end();
        }

        executableSql.append(source, copied, statementEnd());

        collectPlaceholders(placeholders);
        collectWildcards(wildcards, edits);

        return new SqlParameters(
            executableSql.toString(),
            indexes,
            offsets,
            passed.names(),
            PlaceholderDiagnostics.unsupportedPlaceholders(scanned, statement, passed),
            hasPositionalParameter(),
            PlaceholderDiagnostics.hasAnonymousPlaceholder(scanned, statement, passed)
        );
    }

    /**
     * One span of the source the built SQL writes its own text at: a placeholder
     * the source writes, which becomes one {@code ?}, and a JSONB key-existence
     * operator, which is written doubled.
     *
     * @param begin the offset of the span in the source
     * @param end   the offset in the source directly after it
     * @param text  the text the built SQL writes there
     * @param index the logical parameter number of the {@code ?} this span
     *              writes, and {@link #NO_PARAMETER} where it writes none,
     *              because {@code $0} is a number a query may write
     */
    private record Edit(int begin, int end, String text, int index) {
    }

    /** The spans of the source the built SQL writes its own text at, in order. */
    private List<Edit> edits() {
        List<Edit> edits = new ArrayList<>();

        for (PlaceholderPass.WrittenPlaceholder placeholder : passed.placeholders()) {
            edits.add(
                new Edit(
                    placeholder.sourceStart(),
                    placeholder.sourceEnd(),
                    "?",
                    Integer.parseInt(placeholder.parameter().substring(1))
                )
            );
        }

        for (int token = 0; token < scanned.tokens().size(); token++) {
            String word = scanned.tokens().get(token);

            if (word.length() > 1 && word.charAt(0) == '$' && isDigits(word)) {
                edits.add(
                    new Edit(
                        scanned.charStart(token),
                        scanned.charEnd(token),
                        "?",
                        Integer.parseInt(word.substring(1))
                    )
                );
            }
        }

        for (int token : jsonKeyOperatorTokens()) {
            edits.add(
                new Edit(
                    scanned.charStart(token),
                    scanned.charStart(token),
                    String.valueOf(ANONYMOUS_PARAMETER),
                    NO_PARAMETER
                )
            );
        }

        edits.sort(Comparator.comparingInt(Edit::begin));

        return List.copyOf(edits);
    }

    /**
     * The offset in the source the built SQL ends at: directly after the
     * semicolon that ends the statement, or the end of a source that writes
     * none there or only white space after it. The driver would run whatever follows that semicolon, even a
     * comment alone, as a statement of its own. Only comments, white space, and
     * empty statements can follow it, because a source is one statement.
     */
    private int statementEnd() {
        int end = source.length();

        for (int token = scanned.tokens().size() - 1; token >= 0; token--) {
            if (!scanned.tokens().get(token).equals(STATEMENT_END)) {
                break;
            }

            end = scanned.charEnd(token);
        }

        return source.substring(end).isBlank() ? source.length() : end;
    }

    private boolean isDigits(String word) {
        for (int index = 1; index < word.length(); index++) {
            if (!Character.isDigit(word.charAt(index))) {
                return false;
            }
        }

        return word.length() <= 10;
    }

    /** Whether the source itself writes a {@code $N} placeholder. */
    private boolean hasPositionalParameter() {
        for (String word : scanned.tokens()) {
            if (word.length() > 1 && word.charAt(0) == '$' && isDigits(word)) {
                return true;
            }
        }

        return false;
    }

    /**
     * The tokens of the source that write a JSONB key-existence operator, which
     * are the operators PostgreSQL read as a binary {@code ?}, {@code ?|}, or
     * {@code ?&}. A {@code ?} the tree states no binary operator for is an
     * anonymous placeholder, which is rejected rather than written doubled.
     */
    private List<Integer> jsonKeyOperatorTokens() {
        List<Integer> tokens = new ArrayList<>();

        NodeWalk.walk(statement, node -> {
            if (
                node instanceof A_Expr expression
                    && expression.kind() == A_Expr_Kind.AEXPR_OP
                    && expression.lexpr() != null
                    && expression.rexpr() != null
                    && JSON_KEY_OPERATORS.contains(operatorName(expression))
            ) {
                int token = scanned.tokenIndexAt(expression.location());

                if (token >= 0) {
                    tokens.add(token);
                }
            }
        });

        return tokens;
    }

    /** The operator one expression names, and the empty text for none. */
    static String operatorName(A_Expr expression) {
        List<Node> name = expression.name();

        return name.size() == 1 && name.get(0) instanceof StringValue operator
            ? operator.sval()
            : "";
    }

    /**
     * Collects the placeholder occurrences of the statement in textual order,
     * each with the cast that casts it, with where it stands as the source
     * writes it, with whether the source tests it for null, and with the call it
     * is a direct argument of.
     */
    private void collectPlaceholders(List<PlaceholderOccurrence> placeholders) {
        List<ParamRef> occurrences = new ArrayList<>();

        NodeWalk.walk(statement, node -> {
            if (node instanceof ParamRef parameter) {
                occurrences.add(parameter);
            }
        });

        occurrences.sort(Comparator.comparingInt(ParamRef::location));

        for (ParamRef occurrence : occurrences) {
            TypeCast cast = castOf(occurrence);
            Node call = callOf(occurrence);

            placeholders.add(
                new PlaceholderOccurrence(
                    occurrence,
                    cast,
                    enclosing(occurrence, cast),
                    isNullTested(occurrence),
                    call,
                    call == null
                        ? PlaceholderOccurrence.NO_ARGUMENT
                        : argumentPosition(call, occurrence)
                )
            );
        }
    }

    /**
     * The cast whose direct operand one placeholder is, which is the innermost
     * cast of a chain such as {@code :x::text::int}, and {@code null} when the
     * placeholder is not cast directly.
     */
    private TypeCast castOf(ParamRef occurrence) {
        return parents.get(occurrence) instanceof TypeCast cast
            ? cast
            : null;
    }

    /**
     * Where one placeholder stands, written as the source writes it: the
     * smallest expression the tree encloses it in, or, when the tree encloses it
     * in none, the clause it stands alone in.
     */
    private String enclosing(ParamRef occurrence, TypeCast cast) {
        Node enclosing = enclosingExpression(cast == null ? occurrence : cast);

        if (enclosing == null) {
            return clauseKeyword(occurrence);
        }

        return enclosing instanceof FuncCall call && call.over() != null
            ? scanned.writtenCall(call)
            : scanned.written(enclosing);
    }

    /**
     * The smallest expression the tree states around one node, and {@code null}
     * when the node stands alone in its clause. A node that is not an expression
     * at all, such as a select item, a sort item, or a query, opens the clause
     * the placeholder stands in.
     *
     * <p>A written list, such as the {@code (:a, :b)} of an {@code IN} predicate
     * or the two bounds of a {@code BETWEEN}, names nothing of its own, so the
     * search steps through it to the expression around it.
     */
    private Node enclosingExpression(Node node) {
        if (node instanceof TypeCast) {
            return node;
        }

        Node parent = parents.get(node);

        while (parent instanceof NodeList) {
            parent = parents.get(parent);
        }

        if (parent == null) {
            return null;
        }

        return EXPRESSION_NODES.contains(parent.getClass().getSimpleName())
            ? parent
            : null;
    }

    /**
     * The keyword of the clause one placeholder stands alone in, which is the
     * nearest clause keyword written before it at its own parenthesis depth or
     * at a depth enclosing it, in upper case.
     *
     * <p>The scan therefore forgets a keyword of a parenthesized group that
     * closed before the placeholder and keeps one written outside a group the
     * placeholder stands inside. A source whose clause no keyword of the subset
     * opens is named by the keyword that opens the statement.
     */
    private String clauseKeyword(ParamRef occurrence) {
        List<String> tokens = scanned.tokens();
        int placeholder = scanned.tokenIndexAt(occurrence.location());

        if (tokens.isEmpty()) {
            return "";
        }

        List<String> enclosingKeywords = new ArrayList<>();
        String keyword = tokens.get(0).toUpperCase(Locale.ROOT);
        String previous = null;

        for (int index = 0; index < tokens.size() && index != placeholder; index++) {
            String token = tokens.get(index);

            if ("(".equals(token)) {
                enclosingKeywords.add(keyword);
            } else if (")".equals(token)) {
                if (!enclosingKeywords.isEmpty()) {
                    keyword = enclosingKeywords.remove(enclosingKeywords.size() - 1);
                }
            } else {
                String clause = clauseKeyword(token, previous);

                if (clause != null) {
                    keyword = clause;
                }
            }

            previous = token;
        }

        return keyword;
    }

    /**
     * The clause one token opens, and {@code null} when the token opens none.
     * {@code ON} opens a join condition on its own and a distinct list after
     * {@code DISTINCT}, and {@code BY} opens the clause {@code ORDER} or
     * {@code GROUP} names.
     */
    private String clauseKeyword(String token, String previous) {
        String word = token.toUpperCase(Locale.ROOT);

        if (CLAUSE_KEYWORDS.contains(word)) {
            return word;
        }

        return switch (word) {
            case "ON" -> "DISTINCT".equalsIgnoreCase(previous)
                ? "DISTINCT ON"
                : "ON";
            case "BY" -> byKeyword(previous);
            default -> null;
        };
    }

    /** The clause a {@code BY} keyword opens, which the token before it names. */
    private String byKeyword(String previous) {
        if ("ORDER".equalsIgnoreCase(previous)) {
            return "ORDER BY";
        }

        return "GROUP".equalsIgnoreCase(previous)
            ? "GROUP BY"
            : null;
    }

    /**
     * Reports whether the source tests one placeholder for null, which gives a
     * {@code null} bound at it a meaning of its own: it is the operand of
     * {@code IS [NOT] NULL}, either side of {@code IS [NOT] DISTINCT FROM}, or
     * an argument of an unqualified {@code COALESCE} or {@code NULLIF}.
     *
     * <p>The placeholder itself and a cast chain of it count as that operand or
     * argument, while an occurrence inside any other expression, such as the
     * {@code lower(:x)} of {@code lower(:x) IS NULL}, does not. PostgreSQL's
     * tree states no parenthesis of an expression, so a parenthesized operand is
     * the operand itself.
     */
    private boolean isNullTested(ParamRef occurrence) {
        Node operand = occurrence;
        Node parent = parents.get(operand);

        while (parent instanceof TypeCast) {
            operand = parent;
            parent = parents.get(operand);
        }

        if (parent instanceof NullTest nullTest) {
            return nullTest.arg() == operand;
        }

        if (parent instanceof CoalesceExpr coalesce) {
            return contains(coalesce.args(), operand);
        }

        if (parent instanceof A_Expr expression) {
            return expression.kind() == A_Expr_Kind.AEXPR_DISTINCT
                || expression.kind() == A_Expr_Kind.AEXPR_NOT_DISTINCT
                || expression.kind() == A_Expr_Kind.AEXPR_NULLIF;
        }

        return false;
    }

    private boolean contains(List<Node> nodes, Node node) {
        for (Node element : nodes) {
            if (element == node) {
                return true;
            }
        }

        return false;
    }

    /**
     * The call one placeholder is a direct argument of, and {@code null} when it
     * is the direct argument of none: a cast argument states the argument
     * itself, and a window's {@code PARTITION BY} or {@code ORDER BY} expression
     * is no argument of the call.
     */
    private Node callOf(ParamRef occurrence) {
        Node parent = parents.get(occurrence);

        return parent instanceof FuncCall call && contains(call.args(), occurrence)
            ? parent
            : null;
    }

    /**
     * The zero-based position one placeholder takes among the arguments its call
     * writes.
     */
    private int argumentPosition(Node call, ParamRef occurrence) {
        List<Node> arguments = ((FuncCall) call).args();

        for (int position = 0; position < arguments.size(); position++) {
            if (arguments.get(position) == occurrence) {
                return position;
            }
        }

        return PlaceholderOccurrence.NO_ARGUMENT;
    }

    /**
     * Collects the wildcard select items of the statement, each with the span
     * the whole item takes in the built SQL, its qualifier and any alias
     * included, so that a later stage can write the columns one wildcard selects
     * at its own span without reading the source again.
     */
    private void collectWildcards(List<WildcardOccurrence> wildcards, List<Edit> edits) {
        List<ResTarget> items = new ArrayList<>();

        NodeWalk.walk(statement, node -> {
            if (node instanceof ResTarget item && isWildcard(item)) {
                items.add(item);
            }
        });

        items.sort(Comparator.comparingInt(ResTarget::location));

        for (ResTarget item : items) {
            int[] span = scanned.span(item);

            if (span == null) {
                continue;
            }

            wildcards.add(
                new WildcardOccurrence(
                    item,
                    builtOffset(scanned.charStart(span[0]), edits),
                    builtOffset(scanned.charEnd(span[1]), edits)
                )
            );
        }
    }

    /**
     * Reports whether one select item writes a wildcard, which is a {@code *} or
     * a {@code qualifier.*}, in a select list or in a {@code RETURNING} clause.
     */
    static boolean isWildcard(ResTarget item) {
        if (!(item.val() instanceof ColumnRef reference)) {
            return false;
        }

        List<Node> fields = reference.fields();

        return !fields.isEmpty() && fields.get(fields.size() - 1) instanceof A_Star;
    }

    /**
     * The offset one offset of the source stands at in the built SQL, which
     * accounts for every span the built SQL wrote its own text at before it.
     */
    private int builtOffset(int offset, List<Edit> edits) {
        int built = offset;

        for (Edit edit : edits) {
            if (edit.begin() >= offset) {
                break;
            }

            built += edit.text().length() - (edit.end() - edit.begin());
        }

        return built;
    }

    private void collectParents(Node node) {
        for (Node child : NodeWalk.children(node)) {
            parents.put(child, node);
            collectParents(child);
        }
    }

    /** The constant one node states, for a rule that reads a written value. */
    static String constantText(Node node) {
        return node instanceof A_Const constant && constant.val() instanceof StringValue text
            ? text.sval()
            : null;
    }
}
