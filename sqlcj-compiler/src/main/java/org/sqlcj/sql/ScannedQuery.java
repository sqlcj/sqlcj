package org.sqlcj.sql;

import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.BoolTestType;
import org.sqlcj.pgparser.nodes.BooleanTest;
import org.sqlcj.pgparser.nodes.CaseExpr;
import org.sqlcj.pgparser.nodes.FloatValue;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.IntegerValue;
import org.sqlcj.pgparser.nodes.KeywordKind;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NullTest;
import org.sqlcj.pgparser.nodes.NullTestType;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SQLValueFunction;
import org.sqlcj.pgparser.nodes.SQLValueFunctionOp;
import org.sqlcj.pgparser.nodes.ScanToken;
import org.sqlcj.pgparser.nodes.SortBy;
import org.sqlcj.pgparser.nodes.TypeCast;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * One query source as PostgreSQL's scanner read it, and the text the source
 * writes for the parts of the tree PostgreSQL's grammar read from it.
 *
 * <p>PostgreSQL's grammar reads the text the placeholder pass wrote, so every
 * location of the tree is a byte offset into that text. A location is converted
 * to a character offset of that text and then mapped back to the source through
 * the placeholder the pass wrote there, so a diagnostic quotes the query as the
 * user wrote it rather than the {@code $n} this compiler wrote; see
 * {@link PlaceholderPass.PassedSql#sourceOffset(int)}.
 *
 * <p>The tree carries only where a node begins, for an operator only where the
 * operator itself stands, and for a numeric constant PostgreSQL signed only
 * where its sign stands, so a node's span is the tokens between the first and
 * the last location anywhere below it, widened through the number of such a
 * constant, until every bracket opened inside it is closed, and until the
 * trailing words of its own form — a call's argument list, a {@code FILTER} or
 * {@code OVER} clause, an {@code IS NULL}, a value function's precision, and a
 * {@code CASE} expression's {@code END} — are included. The words of a null or
 * boolean test, of a {@code CASE} expression, and of a cast's declared type the
 * node writes inside itself are included too, because the tree states no
 * location for them either.
 */
public final class ScannedQuery implements ScannedStatement {

    /** The number of bytes PostgreSQL stores of a name. */
    private static final int LONGEST_NAME = 63;

    /** The words that close an {@code IS [NOT] NULL} test. */
    private static final Set<String> NULL_TEST_WORDS = Set.of("IS", "NOT", "NULL", "ISNULL", "NOTNULL");

    /** The words that close an {@code IS [NOT] TRUE} and its siblings. */
    private static final Set<String> BOOLEAN_TEST_WORDS = Set.of(
        "IS",
        "NOT",
        "TRUE",
        "FALSE",
        "UNKNOWN"
    );

    /** The words that close an ordering item. */
    private static final Set<String> SORT_WORDS = Set.of(
        "ASC",
        "DESC",
        "USING",
        "NULLS",
        "FIRST",
        "LAST"
    );

    /** The value functions the grammar writes a parenthesized precision after. */
    private static final Set<SQLValueFunctionOp> PRECISION_VALUE_FUNCTIONS = Set.of(
        SQLValueFunctionOp.SVFOP_CURRENT_TIME_N,
        SQLValueFunctionOp.SVFOP_CURRENT_TIMESTAMP_N,
        SQLValueFunctionOp.SVFOP_LOCALTIME_N,
        SQLValueFunctionOp.SVFOP_LOCALTIMESTAMP_N
    );

    /** PostgreSQL's reserved keyword that opens the {@code TABLE t} command. */
    private static final String TABLE_KEYWORD = "TABLE";

    /**
     * The sign PostgreSQL's grammar folds into the numeric constant written
     * after it, which it then reports the constant's location as.
     */
    private static final String FOLDED_SIGN = "-";

    /**
     * The word a null or boolean test written as words begins at, which its own
     * location states, as against the one-word {@code ISNULL} and
     * {@code NOTNULL} forms, which write no word after themselves.
     */
    private static final String IS_KEYWORD = "IS";

    /**
     * The boolean tests that write {@code NOT} between {@code IS} and the value
     * they test for, so that their words are one longer than the others'.
     */
    private static final Set<BoolTestType> NEGATED_BOOLEAN_TESTS = Set.of(
        BoolTestType.IS_NOT_TRUE,
        BoolTestType.IS_NOT_FALSE,
        BoolTestType.IS_NOT_UNKNOWN
    );

    /** The tokens that open a nested group. */
    private static final Set<String> OPENING = Set.of("(", "[");

    /** The tokens that close such a group. */
    private static final Set<String> CLOSING = Set.of(")", "]");

    /** The query source, as the user wrote it. */
    private final String source;

    /** The source after the placeholder pass, which PostgreSQL's grammar read. */
    private final PlaceholderPass.PassedSql passed;

    /** The positions of the passed text, which the tree's locations index. */
    private final SourcePositions passedPositions;

    /** The text of each non-comment token of the source, in order. */
    private final List<String> tokens;

    /** The character offset in the source each token begins at. */
    private final int[] charStarts;

    /** The character offset in the source directly after each token. */
    private final int[] charEnds;

    /** Whether each token is a keyword PostgreSQL reserves. */
    private final boolean[] reserved;

    /** Whether PostgreSQL's grammar reads one text as the whole of one expression. */
    private final BiPredicate<String, Node> reads;

    ScannedQuery(
        String source,
        PlaceholderPass.PassedSql passed,
        BiPredicate<String, Node> reads
    ) {
        this.source = source;
        this.reads = reads;
        this.passed = passed;
        this.passedPositions = new SourcePositions(passed.text());

        SourcePositions positions = new SourcePositions(source);
        List<ScanToken> words = passed.words();
        List<String> words0 = new ArrayList<>(words.size());

        this.charStarts = new int[words.size()];
        this.charEnds = new int[words.size()];
        this.reserved = new boolean[words.size()];

        for (int index = 0; index < words.size(); index++) {
            ScanToken token = words.get(index);

            charStarts[index] = positions.charOffset(token.start());
            charEnds[index] = positions.charOffset(token.end());
            reserved[index] = token.keywordKind() == KeywordKind.RESERVED_KEYWORD;

            words0.add(source.substring(charStarts[index], charEnds[index]));
        }

        this.tokens = List.copyOf(words0);
    }

    @Override
    public List<String> tokens() {
        return tokens;
    }

    /**
     * The tokens at which the source writes PostgreSQL's reserved {@code TABLE}
     * keyword, in the order it writes them.
     *
     * <p>The keyword is reserved, so a statement PostgreSQL reads as a read or a
     * write never writes it as a name: it opens the {@code TABLE t} command, or
     * it is one result alias, which is the one position the grammar takes a
     * reserved keyword as a label in. A quoted {@code "table"}, a {@code table}
     * written inside a literal, and one written in a comment are no keyword
     * token at all.
     */
    public List<Integer> tableKeywordTokens() {
        List<Integer> written = new ArrayList<>();

        for (int index = 0; index < tokens.size(); index++) {
            if (reserved[index] && TABLE_KEYWORD.equalsIgnoreCase(tokens.get(index))) {
                written.add(index);
            }
        }

        return List.copyOf(written);
    }

    /**
     * The index of the token one location of the tree stands at, which is the
     * token of the source that location maps back to, or {@code -1} for a
     * location the source writes no token for.
     */
    @Override
    public int tokenIndexAt(int location) {
        if (location < 0) {
            return -1;
        }

        return tokenAtCharOffset(sourceOffsetOf(location));
    }

    @Override
    public String text(int fromToken, int toToken) {
        if (fromToken < 0 || toToken < fromToken || toToken >= charStarts.length) {
            return "";
        }

        StringBuilder text = new StringBuilder();

        for (int index = fromToken; index <= toToken; index++) {
            if (index > fromToken && charStarts[index] > charEnds[index - 1]) {
                text.append(' ');
            }

            text.append(source, charStarts[index], charEnds[index]);
        }

        return text.toString();
    }

    /**
     * The index of the token one character offset of the source stands in, or
     * {@code -1} when the source writes no token there.
     */
    int tokenAtCharOffset(int charOffset) {
        int found = Arrays.binarySearch(charStarts, charOffset);
        int index = found >= 0
            ? found
            : -found - 2;

        return index >= 0 && charOffset < charEnds[index]
            ? index
            : -1;
    }

    /**
     * The index of the token one character offset of the source stands in, or
     * else of the next one, or {@code -1} when no token follows.
     */
    int tokenFrom(int charOffset) {
        for (int index = 0; index < charEnds.length; index++) {
            if (charOffset < charEnds[index]) {
                return index;
            }
        }

        return -1;
    }

    /** The character offset in the source one token begins at. */
    public int charStart(int token) {
        return charStarts[token];
    }

    /** The character offset in the source directly after one token. */
    public int charEnd(int token) {
        return charEnds[token];
    }

    /** The offset in the source one location of the tree stands at. */
    public int sourceOffsetOf(int location) {
        return passed.sourceOffset(passedPositions.charOffset(location));
    }

    /**
     * One node as the query writes it, on one line, and the empty text for a
     * node the source writes no token for.
     */
    public String written(Node node) {
        int[] span = span(node);

        return span == null
            ? ""
            : text(span[0], span[1]);
    }

    /**
     * One node as the query writes it, with the parentheses the query writes
     * around all of it, which is how a clause item such as a select item is
     * written: PostgreSQL's tree states no parenthesis of an expression, while a
     * diagnostic naming one item quotes the item as the query writes it.
     *
     * <p>An expression written inside a larger one keeps its own text instead,
     * because the parentheses there belong to the expression around it.
     *
     * <p>The tree states no location for the last words of some expressions, such
     * as the collation of {@code name COLLATE "C"}, nor for the parentheses of
     * {@code (u).name}. The text is therefore parsed again, and extended until
     * PostgreSQL reads the whole expression in it.
     */
    public String writtenGroup(Node node) {
        int[] span = span(node);

        if (span == null) {
            return "";
        }

        int[] widened = enclosingParentheses(span[0], span[1]);
        int[] read = readSpan(node, widened);

        return text(read[0], read[1]);
    }

    /**
     * The smallest span around {@code written} that PostgreSQL reads as the whole
     * of one expression, with the parentheses around it, and {@code written}
     * itself where it reads none so.
     */
    private int[] readSpan(Node node, int[] written) {
        for (int first = written[0]; first >= 0; first--) {
            if (first < written[0] && !OPENING.contains(tokens.get(first))) {
                break;
            }

            int depth = 0;

            for (int last = first; last < tokens.size() && depth >= 0; last++) {
                depth += bracketDepth(tokens.get(last));

                if (last >= written[1] && depth == 0 && reads.test(text(first, last), node)) {
                    return enclosingParentheses(first, last);
                }
            }
        }

        return written;
    }

    /**
     * The tokens one node spans, as {@code {first, last}}, or {@code null} when
     * the source writes none for it.
     */
    public int[] span(Node node) {
        int first = Integer.MAX_VALUE;
        int last = -1;

        List<Node> subtree = new ArrayList<>();

        NodeWalk.walk(node, subtree::add);

        for (Node part : subtree) {
            for (int location : NodeWalk.locations(part)) {
                int token = tokenIndexAt(location);

                if (token < 0) {
                    continue;
                }

                first = Math.min(first, token);
                last = Math.max(
                    last,
                    Math.max(placeholderEnd(location, token), numberEnd(part, token))
                );
            }
        }

        if (last < 0) {
            return null;
        }

        first = Math.min(first, openedBrackets(first, last));
        last = Math.max(last, dottedChain(last));
        last = Math.max(last, closedBrackets(first, last));
        last = Math.max(last, nestedTestWords(subtree, last));
        last = Math.max(last, nestedFormWords(subtree));
        last = Math.max(last, trailingWords(node, first, last));
        last = Math.max(last, closedBrackets(first, last));

        return new int[] { first, last };
    }

    /**
     * The last token of the placeholder one location stands in, because the pass
     * wrote one {@code $n} for a {@code :name} the source writes as several
     * tokens, so the whole placeholder is the one token of the tree.
     */
    private int placeholderEnd(int location, int token) {
        PlaceholderPass.WrittenPlaceholder placeholder = passed.placeholderAtSource(sourceOffsetOf(location));

        return placeholder == null
            ? token
            : Math.max(token, tokenAtCharOffset(placeholder.sourceEnd() - 1));
    }

    /**
     * The last token of the null and boolean tests one node writes inside
     * itself, which PostgreSQL's tree states no location for their words at all,
     * so that a span ending at such a test's own operator reaches the words that
     * close it — the {@code NULL} of an {@code a AND b IS NULL}, where the node
     * itself is the {@code AND} rather than the test.
     *
     * <p>Each test states where its own words begin and which words they are, so
     * the end is read from the test itself rather than from the words written
     * after the node: an expression written around such a test, as
     * {@code b IS NULL = c} is, keeps its own end, and the words of a test
     * written around the node belong to that test instead.
     */
    private int nestedTestWords(List<Node> subtree, int last) {
        int index = last;

        for (Node part : subtree) {
            index = Math.max(index, testEnd(part));
        }

        return index;
    }

    /**
     * The last token of one null or boolean test, and {@code -1} for every other
     * node.
     *
     * <p>PostgreSQL states the test's location at the word its own words begin
     * at and states which test it is, so the words that follow that location
     * are the ones the test writes: one for {@code IS NULL}, {@code IS TRUE},
     * and their siblings, and two for the negated forms, which write
     * {@code NOT} between. {@code ISNULL} and {@code NOTNULL} state the same
     * test as one word of their own, so each ends at its own location.
     */
    private int testEnd(Node part) {
        if (part instanceof NullTest test) {
            boolean negated = test.nulltesttype() == NullTestType.IS_NOT_NULL;

            return testEnd(test.location(), testedWords(negated));
        }

        if (part instanceof BooleanTest test) {
            boolean negated = NEGATED_BOOLEAN_TESTS.contains(test.booltesttype());

            return testEnd(test.location(), testedWords(negated));
        }

        return -1;
    }

    /**
     * The last token of the {@code CASE} expressions, the casts, and the calls
     * one node writes inside itself, whose own trailing words PostgreSQL's tree
     * states no location for, so that a span ending at such a form reaches the
     * words that close it — the {@code END} of an {@code a || CASE ... END}, the
     * second word of an {@code a || b::character varying}, and the parentheses
     * of an {@code a < now()}, where the node itself is the operator rather than
     * the form written at its end.
     *
     * <p>Each form states where it begins, so its end is read from the form
     * itself rather than from the words written after the node: a {@code CASE}
     * or a cast written around the node closes after the node's own end and
     * belongs to that form instead, and one written before the node's end ends
     * before it.
     */
    private int nestedFormWords(List<Node> subtree) {
        int index = -1;

        for (Node part : subtree) {
            if (part instanceof CaseExpr conditional) {
                index = Math.max(index, nestedCaseEnd(conditional));
            } else if (part instanceof TypeCast cast) {
                index = Math.max(index, nestedCastEnd(cast));
            } else if (part instanceof FuncCall call) {
                index = Math.max(index, nestedCallEnd(call));
            }
        }

        return index;
    }

    /**
     * The {@code END} of one {@code CASE} expression written inside a node,
     * which is read from the {@code CASE} its own location stands at, and
     * {@code -1} where the source writes no token there.
     */
    private int nestedCaseEnd(CaseExpr conditional) {
        int token = tokenIndexAt(conditional.location());

        return token < 0
            ? -1
            : caseEnd(token, -1);
    }

    /**
     * The last token of one call written inside a node, its argument list and
     * the clauses after it included, and {@code -1} where the source writes no
     * token there.
     */
    private int nestedCallEnd(FuncCall call) {
        int token = tokenIndexAt(call.location());

        return token < 0
            ? -1
            : callSuffix(callArguments(token, token));
    }

    /**
     * The last token of the declared type of one cast written inside a node,
     * which is the whole type spelling and the array bounds written after it,
     * and {@code -1} where the source writes no token for that type.
     */
    private int nestedCastEnd(TypeCast cast) {
        int[] type = SqlTokens.typeSpellingSpan(this, cast.typeName());

        return type == null
            ? -1
            : arrayBounds(type[1]);
    }

    /**
     * The number of words one test writes after the {@code IS} its location
     * states: the value it tests for, and the {@code NOT} a negated test writes
     * before that value.
     */
    private int testedWords(boolean negated) {
        return negated
            ? 2
            : 1;
    }

    /**
     * The last token of one test whose words begin at {@code location} and whose
     * own form writes {@code words} words after that one, and the location's own
     * token for a test written as the one word {@code ISNULL} or
     * {@code NOTNULL}, which writes no word after itself.
     */
    private int testEnd(int location, int words) {
        int token = tokenIndexAt(location);

        if (token < 0 || !IS_KEYWORD.equalsIgnoreCase(tokens.get(token))) {
            return token;
        }

        return Math.min(token + words, tokens.size() - 1);
    }

    /**
     * The last token of one numeric constant PostgreSQL's grammar folded a
     * leading {@code -} into, which it reports the location of that sign for
     * rather than the location of the number, so that a span over such a
     * constant reaches the number itself and a diagnostic quotes the constant
     * whole.
     *
     * <p>Only an integer and a number PostgreSQL states as written are folded,
     * so a constant of any other value and every other node stand at the token
     * their own location states. A {@code -} written on such a constant several
     * times leaves one constant too, so the number is the first token after the
     * signs.
     */
    private int numberEnd(Node part, int token) {
        if (!(part instanceof A_Const constant) || !isNumber(constant)) {
            return token;
        }

        int index = token;

        while (index + 1 < tokens.size() && FOLDED_SIGN.equals(tokens.get(index))) {
            index++;
        }

        return index;
    }

    /**
     * Reports whether one constant holds a number, which is the integer
     * PostgreSQL reads within its own integer node and the number it states as
     * written beyond that range.
     */
    private boolean isNumber(A_Const constant) {
        return constant.val() instanceof IntegerValue || constant.val() instanceof FloatValue;
    }

    /**
     * The last token of the dotted name chain that ends one span, because
     * PostgreSQL's tree states only where a qualified reference begins.
     */
    private int dottedChain(int last) {
        int index = last;

        while (
            index + 2 < tokens.size()
                && ".".equals(tokens.get(index + 1))
                && (SqlTokens.isName(tokens.get(index + 2)) || "*".equals(tokens.get(index + 2)))
        ) {
            index += 2;
        }

        return index;
    }

    /**
     * The first token of one span after every bracket it closes is opened, so an
     * expression PostgreSQL's tree states no parenthesis of reaches the
     * parenthesis its own closing bracket belongs to.
     */
    private int openedBrackets(int first, int last) {
        int depth = 0;

        for (int index = last; index >= first; index--) {
            depth -= bracketDepth(tokens.get(index));
        }

        int index = first;

        while (depth > 0 && index > 0) {
            index--;
            depth -= bracketDepth(tokens.get(index));
        }

        return index;
    }

    /**
     * The last token of one span after every bracket it opens is closed, so a
     * node whose last location stands inside a group reaches that group's own
     * closing bracket.
     */
    private int closedBrackets(int first, int last) {
        int depth = 0;

        for (int index = first; index <= last; index++) {
            depth += bracketDepth(tokens.get(index));
        }

        int index = last;

        while (depth > 0 && index + 1 < tokens.size()) {
            index++;
            depth += bracketDepth(tokens.get(index));
        }

        return index;
    }

    private int bracketDepth(String token) {
        if (OPENING.contains(token)) {
            return 1;
        }

        return CLOSING.contains(token)
            ? -1
            : 0;
    }

    /**
     * The last token of one node after the trailing words of its own form,
     * which the tree states no location for: the argument list and the
     * {@code WITHIN GROUP}, {@code FILTER}, and {@code OVER} clauses of a call,
     * the words that close a null or boolean test, and the {@code END} of a
     * {@code CASE} expression.
     */
    private int trailingWords(Node node, int first, int last) {
        if (node instanceof FuncCall) {
            return callSuffix(callArguments(first, last));
        }

        if (node instanceof NullTest) {
            return words(last, NULL_TEST_WORDS);
        }

        if (node instanceof BooleanTest) {
            return words(last, BOOLEAN_TEST_WORDS);
        }

        if (node instanceof CaseExpr) {
            return caseEnd(first, last);
        }

        if (node instanceof TypeCast cast) {
            int[] type = SqlTokens.typeSpellingSpan(this, cast.typeName());

            return arrayBounds(
                type == null
                    ? last
                    : Math.max(last, type[1])
            );
        }

        if (node instanceof SortBy) {
            return words(last, SORT_WORDS);
        }

        if (node instanceof SQLValueFunction value) {
            return precision(value, last);
        }

        if (node instanceof ResTarget item) {
            int value = item.val() == null
                ? last
                : valueEnd(item.val(), last);

            return item.name() == null || item.name().isEmpty()
                ? value
                : alias(value, item.name());
        }

        return last;
    }

    /**
     * The last token of the precision one value function writes, which
     * PostgreSQL states in the node's {@code typmod} rather than as a location,
     * so the parenthesized group written after the keyword is read from the
     * tokens. Only the four forms the grammar takes a precision for read one, so
     * {@code current_date} is the keyword alone.
     */
    private int precision(SQLValueFunction value, int last) {
        if (!PRECISION_VALUE_FUNCTIONS.contains(value.op())) {
            return last;
        }

        int closing = group(last + 1);

        return closing < 0
            ? last
            : closing;
    }

    /**
     * The last token of one call's own argument list, which the tree states no
     * location for at all when the call writes {@code *} or no argument.
     */
    private int callArguments(int first, int last) {
        int opening = afterName(first);

        if (opening < 0 || opening >= tokens.size() || !"(".equals(tokens.get(opening))) {
            return last;
        }

        int closing = SqlTokens.closingParenthesis(this, opening, tokens.size());

        return closing < 0
            ? last
            : Math.max(last, closing);
    }

    /**
     * The index after the possibly qualified name that begins at {@code from},
     * or {@code -1} when the tokens state no such name.
     */
    private int afterName(int from) {
        int index = from;

        while (true) {
            if (index < 0 || index >= tokens.size() || !SqlTokens.isName(tokens.get(index))) {
                return -1;
            }

            index++;

            if (index >= tokens.size() || !".".equals(tokens.get(index))) {
                return index;
            }

            index++;
        }
    }

    /**
     * The last token of the {@code WITHIN GROUP}, {@code FILTER}, and
     * {@code OVER} clauses one call writes after its argument list, each of
     * which states its own parenthesized group or, for a named window, one
     * name.
     */
    private int callSuffix(int last) {
        int index = last;

        while (index + 1 < tokens.size()) {
            String word = tokens.get(index + 1).toUpperCase(Locale.ROOT);

            if ("WITHIN".equals(word) && isWord(index + 2, "GROUP")) {
                int closing = group(index + 3);

                if (closing < 0) {
                    return index;
                }

                index = closing;
            } else if ("FILTER".equals(word)) {
                int closing = group(index + 2);

                if (closing < 0) {
                    return index;
                }

                index = closing;
            } else if ("OVER".equals(word)) {
                int closing = group(index + 2);

                if (closing >= 0) {
                    index = closing;
                } else if (index + 2 < tokens.size() && SqlTokens.isName(tokens.get(index + 2))) {
                    index += 2;
                } else {
                    return index;
                }
            } else {
                return index;
            }
        }

        return index;
    }

    /**
     * The closing parenthesis of the group the token at {@code opening} opens,
     * or {@code -1} when that token opens none.
     */
    private int group(int opening) {
        if (opening >= tokens.size() || !"(".equals(tokens.get(opening))) {
            return -1;
        }

        return SqlTokens.closingParenthesis(this, opening, tokens.size());
    }

    private boolean isWord(int index, String word) {
        return index < tokens.size() && word.equalsIgnoreCase(tokens.get(index));
    }

    /**
     * The last of the run of words of {@code accepted} that follows one span,
     * which closes a test the tree states only the position of its operator
     * for.
     */
    private int words(int last, Set<String> accepted) {
        int index = last;

        while (
            index + 1 < tokens.size()
                && accepted.contains(tokens.get(index + 1).toUpperCase(Locale.ROOT))
        ) {
            index++;
        }

        return index;
    }

    /**
     * The last token of one select item's own value, which is the value's whole
     * span, so the alias is looked for after a call's argument list and after a
     * declared type's array bounds rather than inside them.
     */
    private int valueEnd(Node value, int last) {
        int[] span = span(value);

        return span == null
            ? last
            : Math.max(last, span[1]);
    }

    /**
     * The last token of one select item's own alias, which the tree states as
     * the name it stores rather than as a location. Words of the item that the
     * tree states no location for, such as the precision of
     * {@code current_timestamp(3)}, may stand before it.
     *
     * <p>{@code AS} is reserved, so outside every bracket the name after it is
     * the alias. An alias without it is the first name that PostgreSQL stores as
     * the tree states it.
     */
    private int alias(int last, String stored) {
        int depth = 0;

        for (int index = last + 1; index < tokens.size(); index++) {
            String token = tokens.get(index);

            depth += bracketDepth(token);

            if (depth < 0 || depth == 0 && (",".equals(token) || ";".equals(token))) {
                break;
            }

            if (depth > 0 || !SqlTokens.isName(token)) {
                continue;
            }

            if ("AS".equalsIgnoreCase(token)) {
                return index + 1 < tokens.size() && SqlTokens.isName(tokens.get(index + 1))
                    ? index + 1
                    : last;
            }

            if (isStoredAs(token, stored)) {
                return index;
            }
        }

        return last + 1 < tokens.size() && SqlTokens.isName(tokens.get(last + 1))
            ? last + 1
            : last;
    }

    /**
     * Reports whether PostgreSQL stores one written name as {@code stored},
     * which is only the beginning of a name longer than 63 bytes. A character of
     * several bytes is not cut, so the stored name may be up to three shorter.
     */
    private static boolean isStoredAs(String name, String stored) {
        String whole = StoredName.of(name);

        return whole.equals(stored)
            || whole.startsWith(stored)
                && stored.getBytes(StandardCharsets.UTF_8).length >= LONGEST_NAME - 3;
    }

    /**
     * The last token of the array bounds written after a declared type, which
     * PostgreSQL states in the type's own {@code arrayBounds} rather than as a
     * location, so each {@code []} is read from the tokens.
     */
    private int arrayBounds(int last) {
        int index = last;

        while (index + 1 < tokens.size() && "[".equals(tokens.get(index + 1))) {
            int closing = index + 2;

            while (closing < tokens.size() && !"]".equals(tokens.get(closing))) {
                closing++;
            }

            if (closing >= tokens.size()) {
                return index;
            }

            index = closing;
        }

        return index;
    }

    /**
     * One call as the query writes it up to its own argument list, leaving out
     * the {@code FILTER} and {@code OVER} clauses written after it.
     *
     * <p>A placeholder written as an argument of a window call stands in the
     * call itself rather than in its window, so a diagnostic naming where it
     * stands quotes the call alone.
     */
    public String writtenCall(FuncCall call) {
        int[] span = span(call);

        if (span == null) {
            return "";
        }

        return text(span[0], callArguments(span[0], span[0]));
    }

    /**
     * The {@code END} that closes the {@code CASE} expression beginning at
     * {@code first}, counting the {@code CASE} expressions written inside it.
     */
    private int caseEnd(int first, int last) {
        int depth = 0;

        for (int index = first; index < tokens.size(); index++) {
            String word = tokens.get(index).toUpperCase(Locale.ROOT);

            if ("CASE".equals(word)) {
                depth++;
            } else if ("END".equals(word)) {
                depth--;

                if (depth == 0) {
                    return index;
                }
            }
        }

        return last;
    }

    /**
     * One span widened over the parentheses the query writes around all of it,
     * because PostgreSQL's tree states no parenthesis of an expression and a
     * diagnostic quotes the expression as the query writes it.
     *
     * <p>A parenthesis that belongs to what stands before it — a call's argument
     * list, a subscript, or another group that already closed — is not one of
     * this expression's own, so the widening stops at it.
     */
    private int[] enclosingParentheses(int first, int last) {
        int from = first;
        int to = last;

        while (
            from > 0
                && to + 1 < tokens.size()
                && "(".equals(tokens.get(from - 1))
                && ")".equals(tokens.get(to + 1))
                && !belongsToPrevious(from - 1)
        ) {
            from--;
            to++;
        }

        return new int[] { from, to };
    }

    /**
     * Reports whether the parenthesis at {@code opening} belongs to what the
     * query writes before it, which is an argument list where a name that may
     * name a function stands before it and a subscript where a closing bracket
     * does.
     *
     * <p>A keyword PostgreSQL reserves, such as the {@code SELECT} of a
     * projection or the {@code WHERE} of a predicate, names no function, so a
     * parenthesis after one opens a group of the expression itself.
     */
    private boolean belongsToPrevious(int opening) {
        if (opening == 0) {
            return false;
        }

        String previous = tokens.get(opening - 1);

        if (CLOSING.contains(previous)) {
            return true;
        }

        return SqlTokens.isName(previous) && !reserved[opening - 1];
    }
}
