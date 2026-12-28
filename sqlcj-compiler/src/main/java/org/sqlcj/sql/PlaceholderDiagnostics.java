package org.sqlcj.sql;

import org.sqlcj.pgparser.PgParser;
import org.sqlcj.pgparser.PgParserException;
import org.sqlcj.pgparser.nodes.A_Expr;
import org.sqlcj.pgparser.nodes.A_Expr_Kind;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.StringValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The placeholder forms sqlcj rejects itself, found in a query PostgreSQL read
 * and in one it rejected.
 *
 * <p>sqlcj states the diagnostic of an anonymous {@code ?} placeholder and of an
 * unsupported named placeholder itself, because neither is a syntax error of
 * PostgreSQL's: a {@code ?} is an operator of PostgreSQL's own, and a
 * {@code :name} is sqlcj's syntax rather than PostgreSQL's. Both are reported
 * here, from PostgreSQL's tokens and tree, so the analysis rejects them before
 * every rule of its own.
 *
 * <p>In a query PostgreSQL read, an operator whose spelling holds a {@code ?} is
 * the JSONB key-existence operator only where PostgreSQL read it as a binary
 * {@code ?}, {@code ?|}, or {@code ?&}, and any other is an anonymous
 * placeholder; a prefix {@code &} with a name written directly after it is the
 * named placeholder {@code &name}, and a placeholder name the source continues
 * with a further {@code .name} is the named placeholder of that whole chain.
 *
 * <p>In a query PostgreSQL rejected, an operator token holding a {@code ?} is an
 * anonymous placeholder when PostgreSQL's grammar reads further with that
 * {@code ?} written as a parameter: the passed text is read again with the
 * {@code ?} written as a fresh {@code $n} and the operator's other characters
 * kept, and the {@code ?} is a placeholder when that read succeeds or stops
 * later than the original failure did. The operators are tried in the order the
 * source writes them, and the first that qualifies decides. An error at a
 * {@code :} the pass left outside a subscript, with a name written after it, is
 * that named placeholder. Any other error is PostgreSQL's own, which keeps the
 * message of a query that writes a binary {@code ?} and then fails somewhere
 * else.
 *
 * <p>Whether a {@code ?} stands where a value belongs is a fact of the grammar
 * rather than of the token before it, so the grammar is asked. The extra read
 * runs only for a query PostgreSQL already rejected, once per {@code ?}
 * operator.
 */
final class PlaceholderDiagnostics {

    /** The JSONB key-existence operators, which are not placeholders. */
    private static final Set<String> JSON_KEY_OPERATORS = Set.of("?", "?|", "?&");

    /**
     * The JSON path operator written with a {@code ?}, which is no placeholder
     * either. The analysis rejects it as an operator of its own.
     */
    private static final String JSON_PATH_OPERATOR = "@?";

    /** The character of an anonymous placeholder. */
    private static final char ANONYMOUS_PARAMETER = '?';

    /**
     * One parameter a text writes, whose number is read so that a retried read
     * writes a parameter of its own. The digits are bounded, because a longer
     * run is no parameter PostgreSQL's grammar reads.
     */
    private static final Pattern WRITTEN_PARAMETER = Pattern.compile("\\$([0-9]{1,5})");

    /** The character that opens an unsupported named placeholder. */
    private static final String AMPERSAND = "&";

    private PlaceholderDiagnostics() {
    }

    /**
     * Reports whether one query PostgreSQL read writes an anonymous {@code ?}
     * placeholder, which is an operator holding a {@code ?} that PostgreSQL read
     * as anything but a binary JSONB key-existence or JSON path operator.
     */
    static boolean hasAnonymousPlaceholder(
        ScannedQuery scanned,
        Node statement,
        PlaceholderPass.PassedSql passed
    ) {
        List<Integer> operators = binaryOperatorTokens(scanned, statement);

        for (PlaceholderPass.AnonymousOperator operator : passed.operators()) {
            int token = scanned.tokenAtCharOffset(
                passed.sourceOffset(operator.start())
            );

            if (!operators.contains(token)) {
                return true;
            }
        }

        return false;
    }

    /**
     * The named placeholders one query PostgreSQL read writes that sqlcj does
     * not support, written as the source spells them, each reported once in the
     * order the source writes them.
     */
    static List<String> unsupportedPlaceholders(
        ScannedQuery scanned,
        Node statement,
        PlaceholderPass.PassedSql passed
    ) {
        List<String> unsupported = new ArrayList<>();

        for (PlaceholderPass.UnwrittenColon colon : passed.colons()) {
            add(unsupported, colon.spelling());
        }

        for (String placeholder : chainedPlaceholders(scanned, passed)) {
            add(unsupported, placeholder);
        }

        for (String placeholder : ampersandPlaceholders(scanned, statement)) {
            add(unsupported, placeholder);
        }

        return List.copyOf(unsupported);
    }

    private static void add(List<String> unsupported, String placeholder) {
        if (!unsupported.contains(placeholder)) {
            unsupported.add(placeholder);
        }
    }

    /**
     * The placeholders whose name the source continues with a further
     * {@code .name}, such as {@code :a.b.c}, which names no parameter group, so
     * the whole chain is an unsupported named placeholder.
     */
    private static List<String> chainedPlaceholders(
        ScannedQuery scanned,
        PlaceholderPass.PassedSql passed
    ) {
        List<String> chained = new ArrayList<>();

        for (PlaceholderPass.WrittenPlaceholder placeholder : passed.placeholders()) {
            int next = scanned.tokenAtCharOffset(placeholder.sourceEnd());

            if (next < 0 || !".".equals(scanned.tokens().get(next))) {
                continue;
            }

            StringBuilder spelled = new StringBuilder(placeholder.written());
            int index = next;

            while (
                index + 1 < scanned.tokens().size()
                    && ".".equals(scanned.tokens().get(index))
                    && SqlTokens.isName(scanned.tokens().get(index + 1))
            ) {
                spelled.append('.').append(scanned.tokens().get(index + 1));
                index += 2;
            }

            chained.add(spelled.toString());
        }

        return chained;
    }

    /**
     * The {@code &name} placeholders the source writes, which PostgreSQL reads
     * as a prefix operator applied to a name. Only a name written directly after
     * the {@code &} is one, because a space there writes an operator of
     * PostgreSQL's own.
     */
    private static List<String> ampersandPlaceholders(ScannedQuery scanned, Node statement) {
        List<String> placeholders = new ArrayList<>();

        NodeWalk.walk(statement, node -> {
            if (
                !(node instanceof A_Expr expression)
                    || expression.kind() != A_Expr_Kind.AEXPR_OP
                    || expression.lexpr() != null
                    || !AMPERSAND.equals(operatorName(expression))
            ) {
                return;
            }

            int operator = scanned.tokenIndexAt(expression.location());

            if (operator < 0 || operator + 1 >= scanned.tokens().size()) {
                return;
            }

            String name = scanned.tokens().get(operator + 1);

            if (
                SqlTokens.isName(name)
                    && scanned.charEnd(operator) == scanned.charStart(operator + 1)
            ) {
                placeholders.add(AMPERSAND + name);
            }
        });

        return placeholders;
    }

    /**
     * The tokens of one query that write a binary JSONB key-existence or JSON
     * path operator, which are the only {@code ?} spellings that are not
     * placeholders.
     */
    private static List<Integer> binaryOperatorTokens(ScannedQuery scanned, Node statement) {
        List<Integer> tokens = new ArrayList<>();

        NodeWalk.walk(statement, node -> {
            if (
                node instanceof A_Expr expression
                    && expression.kind() == A_Expr_Kind.AEXPR_OP
                    && expression.lexpr() != null
                    && expression.rexpr() != null
                    && (JSON_KEY_OPERATORS.contains(operatorName(expression))
                        || JSON_PATH_OPERATOR.equals(operatorName(expression)))
            ) {
                tokens.add(scanned.tokenIndexAt(expression.location()));
            }
        });

        return tokens;
    }

    private static String operatorName(A_Expr expression) {
        List<Node> name = expression.name();

        return name.size() == 1 && name.get(0) instanceof StringValue operator
            ? operator.sval()
            : "";
    }

    /**
     * The placeholder form one query PostgreSQL rejected writes, and
     * {@code null} where it writes none, in which case the caller reports
     * PostgreSQL's own message.
     *
     * @param parser  PostgreSQL's own parser, which reads the text again
     * @param passed  the source after the placeholder pass
     * @param failure PostgreSQL's own failure
     */
    static Rejected rejected(
        PgParser parser,
        PlaceholderPass.PassedSql passed,
        PgParserException failure
    ) {
        int cursor = SourcePositions.charOffsetOfCodePoint(
            passed.text(),
            failure.cursorPosition()
        );

        for (PlaceholderPass.AnonymousOperator operator : passed.operators()) {
            if (readsFurtherAsAParameter(parser, passed, operator, cursor)) {
                return Rejected.ANONYMOUS;
            }
        }

        for (PlaceholderPass.UnwrittenColon colon : passed.colons()) {
            if (cursor == colon.offset() && colon.spelling().length() > 1) {
                return new Rejected(null, colon.spelling());
            }
        }

        return null;
    }

    /**
     * Reports whether PostgreSQL's grammar reads further with one {@code ?} of
     * an operator written as a parameter, which is what makes that {@code ?} an
     * anonymous placeholder rather than part of an operator of PostgreSQL's own.
     *
     * <p>The passed text is read again with the operator's first {@code ?}
     * written as a parameter no other placeholder of the text uses and its other
     * characters kept, and the {@code ?} is a placeholder when that read
     * succeeds or stops later in the text than the original failure did. A
     * {@code ?} the grammar needs a value at, such as a row count or a window
     * frame's bound, lets the whole statement be read; a binary key-existence
     * operator stops the read at its own left operand instead, which is at or
     * before where the original failure stood.
     */
    private static boolean readsFurtherAsAParameter(
        PgParser parser,
        PlaceholderPass.PassedSql passed,
        PlaceholderPass.AnonymousOperator operator,
        int cursor
    ) {
        String text = passed.text();
        int marker = operator.spelling().indexOf(ANONYMOUS_PARAMETER);

        if (marker < 0) {
            return false;
        }

        int written = operator.start() + marker;
        String parameter = "$" + freshParameterOf(text);
        String retried = text.substring(0, written)
            + parameter
            + text.substring(written + 1);

        try {
            parser.parse(retried);

            return true;
        } catch (PgParserException retry) {
            return stopOf(retried, retry, written, parameter.length()) > cursor;
        }
    }

    /**
     * The offset of one retried read's failure in the passed text, which is its
     * own offset shifted back by the characters the parameter added, and the
     * start of that parameter for a failure inside it.
     */
    private static int stopOf(String retried, PgParserException retry, int written, int length) {
        int stop = SourcePositions.charOffsetOfCodePoint(retried, retry.cursorPosition());

        if (stop <= written) {
            return stop;
        }

        return Math.max(written, stop - (length - 1));
    }

    /**
     * The number of a parameter no placeholder of one text uses, which is one
     * past the highest it writes, so that the retried read states a parameter of
     * its own rather than another occurrence of one the query wrote.
     */
    private static int freshParameterOf(String text) {
        int highest = 0;
        Matcher parameters = WRITTEN_PARAMETER.matcher(text);

        while (parameters.find()) {
            highest = Math.max(highest, Integer.parseInt(parameters.group(1)));
        }

        return highest + 1;
    }

    /**
     * One placeholder form a rejected query writes: the anonymous {@code ?},
     * which names no placeholder of its own, or one named placeholder as the
     * source spells it.
     *
     * @param anonymous {@code ""} for an anonymous placeholder and {@code null}
     *                  for a named one
     * @param named     the named placeholder as the source spells it, and
     *                  {@code null} for an anonymous one
     */
    record Rejected(String anonymous, String named) {

        /** The anonymous placeholder, which has no spelling of its own. */
        static final Rejected ANONYMOUS = new Rejected("", null);

        /** Whether this is the anonymous placeholder. */
        boolean isAnonymous() {
            return anonymous != null;
        }
    }
}
