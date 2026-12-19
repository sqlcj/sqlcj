package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.TypeName;
import org.sqlcj.sql.SqlTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The text one statement writes for the parts of its parse tree.
 *
 * <p>PostgreSQL's tree folds a written name to the name it stores and replaces
 * a written type spelling with the type's own name, so the text a diagnostic
 * quotes and the spelling a declared type is resolved by are read from the
 * statement's own tokens, at the positions the tree reports. A written span is
 * the source from a node's first to its last token, with its whitespace runs
 * written as one space.
 */
final class WrittenText {

    /** The tokens that open a nested group a comma may stand inside. */
    private static final Set<String> OPENING = Set.of("(", "[");

    /** The tokens that close such a group. */
    private static final Set<String> CLOSING = Set.of(")", "]");

    /** The statement these spans are read from. */
    private final SourceStatement statement;

    WrittenText(SourceStatement statement) {
        this.statement = statement;
    }

    /** The index of the token one location of the tree stands at. */
    int tokenAt(int location) {
        return statement.tokenIndexAt(location);
    }

    /**
     * The written, possibly qualified name that begins at the token
     * {@code from}, its SQL identifier delimiters and its dots included and
     * whatever whitespace stands around those dots left out, or {@code null}
     * when the tokens state no such name.
     */
    String name(int from) {
        int end = afterName(from);

        return end < 0
            ? null
            : String.join("", statement.tokens().subList(from, end));
    }

    /**
     * The index after the possibly qualified name that begins at the token
     * {@code from}, or {@code -1} when the tokens state no such name.
     */
    int afterName(int from) {
        List<String> tokens = statement.tokens();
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
     * The written name the statement's last token states, which is where every
     * {@code RENAME TO} writes the new name, because the tree reports a new name
     * only as the name PostgreSQL would store.
     */
    String lastName() {
        List<String> tokens = statement.tokens();

        return tokens.isEmpty()
            ? null
            : tokens.get(tokens.size() - 1);
    }

    /**
     * The element type spelling one {@code TypeName} was written as, read by the
     * spelling rules a schema source and a query cast share; see
     * {@link SqlTokens#typeSpelling(org.sqlcj.sql.ScannedStatement, TypeName)}.
     */
    String typeSpelling(TypeName type) {
        return SqlTokens.typeSpelling(statement, type);
    }

    /**
     * The tokens inside the first parenthesized group the tokens between
     * {@code from} and {@code to} open, which is where a key constraint writes
     * its column list, or {@code null} when they open none there.
     */
    int[] parenthesizedGroup(int from, int to) {
        List<String> tokens = statement.tokens();

        if (from < 0 || to >= tokens.size()) {
            return null;
        }

        for (int index = from; index <= to; index++) {
            if ("(".equals(tokens.get(index))) {
                int closing = SqlTokens.closingParenthesis(statement, index, to + 1);

                return closing < 0
                    ? null
                    : new int[] { index + 1, closing - 1 };
            }
        }

        return null;
    }

    /**
     * The tokens of each action of one statement, split at the commas that stand
     * outside parentheses and square brackets from the token {@code from} on, so
     * a comma of a column list, of a parameter list, and of an array
     * constructor belongs to its action. The groups stand in the order the
     * statement writes them, which is the order the tree reports its commands
     * in.
     */
    List<int[]> actions(int from) {
        List<String> tokens = statement.tokens();
        List<int[]> actions = new ArrayList<>();
        int start = from;
        int depth = 0;

        for (int index = from; index < tokens.size(); index++) {
            String token = tokens.get(index);

            if (OPENING.contains(token)) {
                depth++;
            } else if (CLOSING.contains(token)) {
                depth--;
            } else if (",".equals(token) && depth == 0) {
                actions.add(new int[] { start, index - 1 });
                start = index + 1;
            }
        }

        actions.add(new int[] { start, tokens.size() - 1 });

        return actions;
    }

    /** The tokens the statement writes between two token indexes. */
    List<String> words(int from, int to) {
        List<String> tokens = statement.tokens();

        if (from < 0 || to < from || to >= tokens.size()) {
            return List.of();
        }

        return tokens.subList(from, to + 1);
    }

    /**
     * The written spelling of the name {@code storedName} between the tokens
     * {@code from} and {@code to}, without its SQL identifier delimiters, or
     * {@code null} when the tokens state no token PostgreSQL would store under
     * that name.
     *
     * <p>A diagnostic quotes a name as the statement writes it, while the tree
     * reports only the name PostgreSQL stores, so the token is found by the
     * name it would be stored under. The caller states the tokens the grammar
     * writes that name in, because a keyword of the statement, such as the
     * {@code COLUMN} of a dropped column, is stored under a name of its own.
     */
    String writtenNameOf(int from, int to, String storedName) {
        List<String> tokens = statement.tokens();

        if (from < 0 || to >= tokens.size() || storedName == null) {
            return null;
        }

        for (int index = from; index <= to; index++) {
            String token = tokens.get(index);

            if (
                SqlTokens.isName(token)
                    && SchemaNamespace.storedName(token).equals(storedName)
            ) {
                return SqlTokens.unquote(token);
            }
        }

        return null;
    }

    /** The index of the statement's last token, or {@code -1} where it has none. */
    int lastToken() {
        return statement.tokens().size() - 1;
    }

    /**
     * The parts of the possibly qualified name that begins at the token
     * {@code from}, each without its SQL identifier delimiters, or {@code null}
     * when the tokens state no such name.
     */
    List<String> nameParts(int from) {
        int end = afterName(from);

        if (end < 0) {
            return null;
        }

        List<String> parts = new ArrayList<>();

        for (int index = from; index < end; index += 2) {
            parts.add(SqlTokens.unquote(statement.tokens().get(index)));
        }

        return List.copyOf(parts);
    }

}
