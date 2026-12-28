package org.sqlcj.sql;

import org.sqlcj.pgparser.PgParser;
import org.sqlcj.pgparser.nodes.ScanToken;
import org.sqlcj.pgparser.nodes.Token;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * Writes the named placeholders of one query source as the positional
 * placeholders PostgreSQL reads, so that PostgreSQL's own grammar reads a
 * source sqlcj's placeholder syntax would otherwise reject.
 *
 * <p>The source is read by PostgreSQL's own scanner, so a quoted string, a
 * quoted identifier, a comment, and a dollar-quoted body are kept whole as
 * PostgreSQL keeps them and a {@code :name} written inside one of them is text.
 * A source the scanner rejects is not passed at all; its failure reaches the
 * caller as PostgreSQL stated it.
 *
 * <p>A {@code :} written directly before one name, or before one parameter
 * group and one field of it joined by a {@code .}, is written {@code $n},
 * numbered by the first occurrence of its name, so every occurrence of one name
 * is written with that name's own number. Each part is an unquoted identifier of
 * ASCII letters, digits, and underscores that does not start with a digit, taken
 * from the source text, so a part PostgreSQL reads as a keyword is a part here
 * too.
 *
 * <p>A {@code :} whose innermost open bracket is a subscript's {@code [} writes
 * an array slice rather than a placeholder and is left as written, and so is a
 * {@code :} in any other form, such as one separated from its name or followed
 * by a quoted or numeric one. An array constructor's own {@code [}, which is
 * the one written after {@code ARRAY} and the ones written for the rows of a
 * multidimensional constructor, holds expressions rather than a slice, so a
 * {@code :} inside one is read as a {@code :} inside parentheses is. A
 * {@code $N} the source itself writes is left as written as well.
 *
 * <p>A space is written before {@code $n} when the character before the
 * {@code :} would continue an identifier, so {@code ELSE:x} is written
 * {@code ELSE $1} rather than as the one name {@code ELSE$1}.
 */
final class PlaceholderPass {

    /**
     * One part of a placeholder name, which is an unquoted identifier of ASCII
     * letters, digits, and underscores that does not start with a digit. Names
     * are compared exactly as written.
     */
    private static final Pattern NAME_PART = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** The character that separates a parameter group from its field. */
    private static final char NAME_SEPARATOR = '.';

    /**
     * The character of the operator that the JDBC driver reads as an anonymous
     * placeholder, which is also the first character of the JSONB
     * key-existence operators.
     */
    private static final char ANONYMOUS_PARAMETER = '?';

    /** The open bracket recorded for a parenthesized group. */
    private static final char PARENTHESIS = '(';

    /** The open bracket recorded for a subscript, which may write a slice. */
    private static final char SUBSCRIPT = '[';

    /**
     * The open bracket recorded for an array constructor's own {@code [}, which
     * holds expressions rather than a slice. It is recorded under a character of
     * its own so that the two kinds of {@code [} are told apart.
     */
    private static final char CONSTRUCTOR = '{';

    /**
     * Writes the named placeholders of one source as {@code $n}, reading the
     * source with PostgreSQL's own scanner.
     *
     * @throws org.sqlcj.pgparser.PgParserException if PostgreSQL's scanner
     *     rejects the source
     */
    PassedSql pass(PgParser parser, String source) {
        List<ScanToken> tokens = parser.scan(source).tokens();
        SourcePositions positions = new SourcePositions(source);

        StringBuilder text = new StringBuilder();
        List<String> names = new ArrayList<>();
        List<WrittenPlaceholder> written = new ArrayList<>();
        List<AnonymousOperator> operators = new ArrayList<>();
        List<UnwrittenColon> colons = new ArrayList<>();
        StringBuilder brackets = new StringBuilder();

        int copied = 0;
        int delta = 0;

        Token previous = null;
        boolean afterConstructorBracket = false;

        for (int index = 0; index < tokens.size(); index++) {
            ScanToken token = tokens.get(index);
            int start = positions.charOffset(token.start());
            int end = positions.charOffset(token.end());

            if (
                token.token() == Token.Op
                    && source.substring(start, end).indexOf(ANONYMOUS_PARAMETER) >= 0
            ) {
                operators.add(
                    new AnonymousOperator(
                        source.substring(start, end),
                        start + delta,
                        end + delta
                    )
                );
            }

            afterConstructorBracket = trackBracket(
                source,
                start,
                end,
                brackets,
                previous,
                afterConstructorBracket
            );

            previous = token.token();

            if (token.token() != Token.ASCII_58) {
                continue;
            }

            if (isSubscript(brackets)) {
                continue;
            }

            Placeholder placeholder = placeholderAt(source, positions, tokens, index);

            if (placeholder == null) {
                colons.add(
                    new UnwrittenColon(
                        start + delta,
                        colonSpelling(source, positions, tokens, index)
                    )
                );

                continue;
            }

            text.append(source, copied, start);

            if (start > 0 && continuesName(source.charAt(start - 1))) {
                text.append(' ');
            }

            String parameter = "$" + numberOf(placeholder.name(), names);

            written.add(
                new WrittenPlaceholder(
                    source.substring(start, placeholder.end()),
                    parameter,
                    text.length(),
                    start
                )
            );

            text.append(parameter);

            delta = text.length() - placeholder.end();
            copied = placeholder.end();
            index = placeholder.lastToken();
            previous = tokens.get(index).token();
        }

        text.append(source, copied, source.length());

        return new PassedSql(
            text.toString(),
            List.copyOf(names),
            List.copyOf(written),
            List.copyOf(operators),
            List.copyOf(colons),
            words(tokens)
        );
    }

    /**
     * The tokens of one source with its comments left out, which are the words
     * the rules that read a query's own text compare.
     */
    private List<ScanToken> words(List<ScanToken> tokens) {
        return tokens.stream()
            .filter(token -> !isComment(token.token()))
            .toList();
    }

    /** Reports whether one token is a comment, which writes no word. */
    private boolean isComment(Token token) {
        return token == Token.SQL_COMMENT || token == Token.C_COMMENT;
    }

    /**
     * The placeholder one {@code :} this pass left unwritten spells, which is
     * its {@code :} followed by the name parts written after it with the
     * whitespace between them dropped, as in {@code :a.b} and {@code :"x"}, so
     * that a diagnostic quotes the form the query wrote rather than its
     * spacing.
     *
     * <p>A name here is any word a placeholder could be written with, digits
     * included, because {@code :1} names a placeholder sqlcj rejects rather than
     * a syntax error of PostgreSQL's own. A {@code :} nothing follows at all
     * spells itself alone, which names no placeholder, so the caller reports
     * PostgreSQL's own message for it.
     */
    private String colonSpelling(
        String source,
        SourcePositions positions,
        List<ScanToken> tokens,
        int index
    ) {
        StringBuilder spelled = new StringBuilder(":");

        for (int next = index + 1; next < tokens.size(); next++) {
            ScanToken token = tokens.get(next);
            String word = source.substring(
                positions.charOffset(token.start()),
                positions.charOffset(token.end())
            );

            boolean separator = ".".equals(word);

            if (!separator && !SqlTokens.isName(word) && !isDigits(word)) {
                break;
            }

            if (separator == (spelled.length() == 1 || spelled.charAt(spelled.length() - 1) == '.')) {
                break;
            }

            spelled.append(word);
        }

        return spelled.toString();
    }

    /**
     * Records the brackets one token opens or closes, so that the innermost
     * open bracket of a {@code :} is known, and reports whether the token
     * opened an array constructor's own {@code [}. A {@code )} or {@code ]}
     * written with no bracket open closes nothing.
     */
    private boolean trackBracket(
        String source,
        int start,
        int end,
        StringBuilder brackets,
        Token previous,
        boolean afterConstructorBracket
    ) {
        if (end - start != 1) {
            return false;
        }

        char character = source.charAt(start);

        if (character == PARENTHESIS) {
            brackets.append(PARENTHESIS);

            return false;
        }

        if (character == SUBSCRIPT) {
            boolean constructor = opensConstructor(previous, afterConstructorBracket, brackets);

            brackets.append(
                constructor
                    ? CONSTRUCTOR
                    : SUBSCRIPT
            );

            return constructor;
        }

        if ((character == ')' || character == ']') && !brackets.isEmpty()) {
            brackets.setLength(brackets.length() - 1);
        }

        return false;
    }

    /**
     * Reports whether one {@code [} opens an array constructor rather than a
     * subscript: the {@code [} written directly after the {@code ARRAY} keyword,
     * and the {@code [} of each row of a multidimensional constructor, which is
     * written directly after that constructor's own {@code [} or after a
     * {@code ,} of it. Every other {@code [} subscripts the value before it.
     */
    private boolean opensConstructor(
        Token previous,
        boolean afterConstructorBracket,
        StringBuilder brackets
    ) {
        return previous == Token.ARRAY
            || afterConstructorBracket
            || (previous == Token.ASCII_44 && isConstructor(brackets));
    }

    /** Reports whether the innermost open bracket is a subscript's {@code [}. */
    private boolean isSubscript(StringBuilder brackets) {
        return isInnermost(brackets, SUBSCRIPT);
    }

    /** Reports whether the innermost open bracket is a constructor's {@code [}. */
    private boolean isConstructor(StringBuilder brackets) {
        return isInnermost(brackets, CONSTRUCTOR);
    }

    private boolean isInnermost(StringBuilder brackets, char bracket) {
        return !brackets.isEmpty() && brackets.charAt(brackets.length() - 1) == bracket;
    }

    /**
     * The placeholder the {@code :} at {@code index} opens, and {@code null}
     * when the tokens after it are no placeholder this pass writes.
     *
     * <p>A deeper chain, such as {@code :a.b.c}, names no parameter group, so
     * the group and the field of it are written and the rest of the chain is
     * left as the source writes it, which is how the parameters of a source are
     * compiled too.
     */
    private Placeholder placeholderAt(
        String source,
        SourcePositions positions,
        List<ScanToken> tokens,
        int index
    ) {
        int colonEnd = positions.charOffset(tokens.get(index).end());
        String name = namePartAt(source, positions, tokens, index + 1, colonEnd);

        if (name == null) {
            return null;
        }

        int nameEnd = positions.charOffset(tokens.get(index + 1).end());

        if (!isNameSeparator(source, positions, tokens, index + 2, nameEnd)) {
            return new Placeholder(name, nameEnd, index + 1);
        }

        String field = namePartAt(source, positions, tokens, index + 3, nameEnd + 1);

        if (field == null) {
            return new Placeholder(name, nameEnd, index + 1);
        }

        return new Placeholder(
            name + NAME_SEPARATOR + field,
            positions.charOffset(tokens.get(index + 3).end()),
            index + 3
        );
    }

    /**
     * The name the token at {@code index} states, which has to begin at
     * {@code begin} so that no space separates it from what it follows, and
     * {@code null} when the token states no name.
     */
    private String namePartAt(
        String source,
        SourcePositions positions,
        List<ScanToken> tokens,
        int index,
        int begin
    ) {
        if (index >= tokens.size()) {
            return null;
        }

        ScanToken token = tokens.get(index);
        int start = positions.charOffset(token.start());

        if (start != begin) {
            return null;
        }

        String part = source.substring(start, positions.charOffset(token.end()));

        return NAME_PART.matcher(part).matches()
            ? part
            : null;
    }

    /**
     * Reports whether the token at {@code index} is the {@code .} of a
     * parameter group, which has to begin at {@code begin} so that no space
     * separates it from the group's name.
     */
    private boolean isNameSeparator(
        String source,
        SourcePositions positions,
        List<ScanToken> tokens,
        int index,
        int begin
    ) {
        if (index >= tokens.size()) {
            return false;
        }

        ScanToken token = tokens.get(index);
        int start = positions.charOffset(token.start());

        return start == begin
            && positions.charOffset(token.end()) - start == 1
            && source.charAt(start) == NAME_SEPARATOR;
    }

    /** Reports whether one word states digits alone, which names no identifier. */
    private boolean isDigits(String word) {
        for (int index = 0; index < word.length(); index++) {
            if (!Character.isDigit(word.charAt(index))) {
                return false;
            }
        }

        return !word.isEmpty();
    }

    /**
     * Reports the number of one placeholder name: the number the name already
     * has, or the next number, which records the name so that distinct names
     * are numbered by their first occurrence.
     */
    private int numberOf(String name, List<String> names) {
        int index = names.indexOf(name);

        if (index >= 0) {
            return index + 1;
        }

        names.add(name);

        return names.size();
    }

    /**
     * Reports whether one character would continue an identifier PostgreSQL
     * reads, which is a letter, a digit, an underscore, a {@code $}, or any
     * character outside ASCII, every one of which PostgreSQL allows after the
     * first character of an unquoted name.
     */
    private boolean continuesName(char character) {
        return character > 127
            || Character.isLetterOrDigit(character)
            || character == '_'
            || character == '$';
    }

    /**
     * One placeholder this pass writes: its logical name, the source offset
     * directly after it, and the index of its last scanned token.
     */
    private record Placeholder(String name, int end, int lastToken) {
    }

    /**
     * One placeholder this pass wrote: the source's own spelling of it, the
     * {@code $n} written for it, and where each of them stands.
     *
     * @param written     the placeholder as the source spells it, such as
     *                    {@code :page.size}
     * @param parameter   the positional placeholder written for it, such as
     *                    {@code $2}
     * @param offset      the offset of {@code parameter} in the passed text
     * @param sourceStart the offset of {@code written} in the source
     */
    record WrittenPlaceholder(String written, String parameter, int offset, int sourceStart) {

        /** The offset in the source directly after this placeholder. */
        int sourceEnd() {
            return sourceStart + written.length();
        }
    }

    /**
     * One operator the source writes with a {@code ?}, which is either a JSONB
     * key-existence operator or an anonymous placeholder.
     *
     * @param spelling the operator as the source writes it
     * @param start    the offset of the operator in the passed text
     * @param end      the offset in the passed text directly after it
     */
    record AnonymousOperator(String spelling, int start, int end) {
    }

    /**
     * One {@code :} this pass left outside a subscript, which writes no
     * placeholder PostgreSQL reads.
     *
     * @param offset   the offset of the {@code :} in the passed text, which is
     *                 also where PostgreSQL stops when it rejects it
     * @param spelling the placeholder the source spells there, which is the
     *                 {@code :} and the name parts written after it with their
     *                 whitespace dropped, and {@code :} alone when no name
     *                 follows
     */
    record UnwrittenColon(int offset, String spelling) {
    }

    /**
     * One source after this pass: the text PostgreSQL reads, the placeholder
     * names in the order they were numbered, the placeholders this pass wrote,
     * the two forms whose own diagnostics sqlcj states itself, and the words the
     * source writes.
     *
     * @param text         the source with every placeholder this pass writes
     *                     written as {@code $n}
     * @param names        the placeholder names, in the order their numbers were
     *                     given
     * @param placeholders the placeholders this pass wrote, in the order the
     *                     source writes them
     * @param operators    the operators the source writes with a {@code ?}, in
     *                     the order it writes them
     * @param colons       the {@code :} tokens this pass left outside a
     *                     subscript, in the order the source writes them
     * @param words        the source's own tokens with its comments left out
     */
    record PassedSql(
        String text,
        List<String> names,
        List<WrittenPlaceholder> placeholders,
        List<AnonymousOperator> operators,
        List<UnwrittenColon> colons,
        List<ScanToken> words
    ) {

        /** Whether the source states an operator that holds a {@code ?}. */
        boolean hasAnonymousOperator() {
            return !operators.isEmpty();
        }

        /**
         * Whether the source states a {@code :} this pass left outside a
         * subscript.
         */
        boolean hasUnwrittenColon() {
            return !colons.isEmpty();
        }

        /**
         * The placeholder this pass wrote at one offset of the passed text, and
         * {@code null} when it wrote none there.
         */
        WrittenPlaceholder placeholderAt(int offset) {
            return placeholders.stream()
                .filter(placeholder -> placeholder.offset() == offset)
                .findFirst()
                .orElse(null);
        }

        /**
         * The offset in the source one offset of the passed text stands at: the
         * offset itself shifted by the placeholders written before it, and the
         * start of a placeholder for an offset inside the {@code $n} written for
         * it.
         */
        int sourceOffset(int offset) {
            WrittenPlaceholder placeholder = lastPlaceholder(WrittenPlaceholder::offset, offset);

            if (placeholder == null) {
                return offset;
            }

            int end = placeholder.offset() + placeholder.parameter().length();

            return offset < end
                ? placeholder.sourceStart()
                : offset - end + placeholder.sourceEnd();
        }

        /** The placeholder that begins at one offset of the source, or {@code null}. */
        WrittenPlaceholder placeholderAtSource(int sourceOffset) {
            WrittenPlaceholder placeholder = lastPlaceholder(WrittenPlaceholder::sourceStart, sourceOffset);

            return placeholder == null || placeholder.sourceStart() != sourceOffset
                ? null
                : placeholder;
        }

        /**
         * The last placeholder that begins at or before an offset, and
         * {@code null} when none does. They are in the order of the source, so
         * it is searched by halves.
         */
        private WrittenPlaceholder lastPlaceholder(ToIntFunction<WrittenPlaceholder> start, int offset) {
            int from = 0;
            int to = placeholders.size();

            while (from < to) {
                int middle = (from + to) >>> 1;

                if (start.applyAsInt(placeholders.get(middle)) <= offset) {
                    from = middle + 1;
                } else {
                    to = middle;
                }
            }

            return from == 0
                ? null
                : placeholders.get(from - 1);
        }
    }
}
