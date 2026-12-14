package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeName;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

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

    /**
     * One token of a name, delimited or not. The letter and digit classes are
     * Unicode-aware, because PostgreSQL reads an unquoted identifier written
     * with non-ASCII letters, such as {@code café}, as one identifier.
     */
    private static final Pattern NAME = Pattern.compile(
        "[\\p{Alpha}_][\\p{Alnum}_$]*|\"[^\"]*\"",
        Pattern.UNICODE_CHARACTER_CLASS
    );

    /**
     * The words PostgreSQL's grammar names a type of its own with, which it
     * reports as the name that type is stored under in {@code pg_catalog}
     * rather than as the words the statement writes. Every other declared type
     * is reported as its own name parts.
     */
    private static final Set<String> TYPE_KEYWORDS = Set.of(
        "INT",
        "INTEGER",
        "SMALLINT",
        "BIGINT",
        "REAL",
        "FLOAT",
        "DOUBLE",
        "PRECISION",
        "DECIMAL",
        "DEC",
        "NUMERIC",
        "BOOLEAN",
        "BIT",
        "VARYING",
        "CHARACTER",
        "CHAR",
        "VARCHAR",
        "NATIONAL",
        "NCHAR",
        "TIME",
        "TIMESTAMP",
        "WITH",
        "WITHOUT",
        "ZONE",
        "INTERVAL",
        "YEAR",
        "MONTH",
        "DAY",
        "HOUR",
        "MINUTE",
        "SECOND",
        "TO",
        "JSON"
    );

    /** The schema PostgreSQL reports its own type names in. */
    private static final String CATALOG_SCHEMA = "pg_catalog";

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
            if (index < 0 || index >= tokens.size() || !NAME.matcher(tokens.get(index)).matches()) {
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
     * The element type spelling one {@code TypeName} was written as, without
     * the array dimensions the tree reports beside it, which a caller reads
     * from {@code arrayBounds}. The spelling is read from the statement's own
     * tokens, from the token the type's location stands at, so whatever the
     * statement writes after the type never belongs to it.
     *
     * <p>A type the grammar names with its own keywords, such as
     * {@code TIME WITH TIME ZONE} or {@code FLOAT(24)}, is reported as the name
     * PostgreSQL stores it under in {@code pg_catalog}, so its spelling is the
     * run of those keywords and the parenthesized argument groups written
     * between them. Every other type, a {@code pg_catalog}-qualified name
     * included, is reported as its own name parts and is spelled as the
     * statement writes them.
     */
    String typeSpelling(TypeName type) {
        int first = tokenAt(type.location());

        if (first < 0) {
            return "";
        }

        return namesACatalogType(type, first)
            ? keywordSpelling(first)
            : nameSpelling(first, type.names().size());
    }

    /**
     * Reports whether one {@code TypeName} is a type the grammar names with its
     * own keywords, which PostgreSQL reports as a {@code pg_catalog} name the
     * statement did not write itself.
     */
    private boolean namesACatalogType(TypeName type, int first) {
        List<Node> names = type.names();

        return names.size() == 2
            && names.get(0) instanceof StringValue schema
            && CATALOG_SCHEMA.equals(schema.sval())
            && !CATALOG_SCHEMA.equals(
                SchemaNamespace.storedName(statement.tokens().get(first))
            );
    }

    /**
     * The spelling of a type the grammar names with its own keywords: the run
     * of those keywords from the token {@code first} on, with the balanced
     * parenthesized groups written between them, which carry a length, a
     * precision, or an interval's second field.
     */
    private String keywordSpelling(int first) {
        List<String> tokens = statement.tokens();
        int last = first;
        int index = first + 1;

        while (index < tokens.size()) {
            String token = tokens.get(index);

            if ("(".equals(token)) {
                int closing = closingParenthesis(index, tokens.size());

                if (closing < 0) {
                    break;
                }

                last = closing;
                index = closing + 1;

                continue;
            }

            if (!TYPE_KEYWORDS.contains(token.toUpperCase(Locale.ROOT))) {
                break;
            }

            last = index;
            index++;
        }

        return statement.text(first, last);
    }

    /**
     * The spelling of a type named as any other name is: its {@code parts} name
     * parts as the statement writes them, their SQL identifier delimiters
     * included, joined by the dots between them.
     */
    private String nameSpelling(int first, int parts) {
        List<String> tokens = statement.tokens();
        List<String> spelled = new ArrayList<>();
        int index = first;

        while (spelled.size() < parts) {
            if (index >= tokens.size() || !NAME.matcher(tokens.get(index)).matches()) {
                break;
            }

            spelled.add(tokens.get(index));
            index++;

            if (
                spelled.size() == parts
                    || index >= tokens.size()
                    || !".".equals(tokens.get(index))
            ) {
                break;
            }

            index++;
        }

        return String.join(".", spelled);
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
                int closing = closingParenthesis(index, to + 1);

                return closing < 0
                    ? null
                    : new int[] { index + 1, closing - 1 };
            }
        }

        return null;
    }

    /**
     * The index of the parenthesis that closes the one at {@code opening}, or
     * {@code -1} when the tokens before {@code end} close none.
     */
    private int closingParenthesis(int opening, int end) {
        List<String> tokens = statement.tokens();
        int depth = 0;

        for (int index = opening; index < end; index++) {
            String token = tokens.get(index);

            if ("(".equals(token)) {
                depth++;
            } else if (")".equals(token)) {
                depth--;

                if (depth == 0) {
                    return index;
                }
            }
        }

        return -1;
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
                NAME.matcher(token).matches()
                    && SchemaNamespace.storedName(token).equals(storedName)
            ) {
                return unquote(token);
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
            parts.add(unquote(statement.tokens().get(index)));
        }

        return List.copyOf(parts);
    }

    /** One written name without its SQL identifier delimiters. */
    private static String unquote(String writtenName) {
        if (
            writtenName.length() < 2
                || writtenName.charAt(0) != '"'
                || writtenName.charAt(writtenName.length() - 1) != '"'
        ) {
            return writtenName;
        }

        return writtenName
            .substring(1, writtenName.length() - 1)
            .replace("\"\"", "\"");
    }
}
