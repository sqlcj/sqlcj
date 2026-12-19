package org.sqlcj.sql;

import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeName;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules that read the words of one scanned statement, shared by the reader
 * of a schema source and the reader of a query source so that both resolve a
 * declared type by one set of spelling rules.
 */
public final class SqlTokens {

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

    private SqlTokens() {
    }

    /** Reports whether one token states a name, delimited or not. */
    public static boolean isName(String token) {
        return NAME.matcher(token).matches();
    }

    /** One written name without its SQL identifier delimiters. */
    public static String unquote(String writtenName) {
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

    /**
     * The element type spelling one {@code TypeName} was written as, without the
     * array dimensions the tree reports beside it, which a caller reads from
     * {@code arrayBounds}. The spelling is read from the statement's own tokens,
     * from the token the type's location stands at, so whatever the statement
     * writes after the type never belongs to it.
     *
     * <p>A type the grammar names with its own keywords, such as
     * {@code TIME WITH TIME ZONE} or {@code FLOAT(24)}, is reported as the name
     * PostgreSQL stores it under in {@code pg_catalog}, so its spelling is the
     * run of those keywords and the parenthesized argument groups written
     * between them. Every other type, a {@code pg_catalog}-qualified name
     * included, is reported as its own name parts and is spelled as the
     * statement writes them.
     */
    public static String typeSpelling(ScannedStatement statement, TypeName type) {
        int[] span = typeSpellingSpan(statement, type);

        return span == null
            ? ""
            : statement.text(span[0], span[1]);
    }

    /**
     * The tokens one {@code TypeName} was written as, as {@code {first, last}},
     * or {@code null} when the statement writes none for it. A caller reads the
     * spelling from them, and a caller that spans a cast reads where the type
     * ends.
     */
    public static int[] typeSpellingSpan(ScannedStatement statement, TypeName type) {
        int first = statement.tokenIndexAt(type.location());

        if (first < 0) {
            return null;
        }

        return new int[] {
            first,
            namesACatalogType(statement, type, first)
                ? keywordSpellingEnd(statement, first)
                : nameSpellingEnd(statement, first, type.names().size())
        };
    }

    /**
     * Reports whether one {@code TypeName} is a type the grammar names with its
     * own keywords, which PostgreSQL reports as a {@code pg_catalog} name the
     * statement did not write itself.
     */
    private static boolean namesACatalogType(
        ScannedStatement statement,
        TypeName type,
        int first
    ) {
        List<Node> names = type.names();

        return names.size() == 2
            && names.get(0) instanceof StringValue schema
            && CATALOG_SCHEMA.equals(schema.sval())
            && !CATALOG_SCHEMA.equals(StoredName.of(statement.tokens().get(first)));
    }

    /**
     * The spelling of a type the grammar names with its own keywords: the run of
     * those keywords from the token {@code first} on, with the balanced
     * parenthesized groups written between them, which carry a length, a
     * precision, or an interval's second field.
     */
    private static int keywordSpellingEnd(ScannedStatement statement, int first) {
        List<String> tokens = statement.tokens();
        int last = first;
        int index = first + 1;

        while (index < tokens.size()) {
            String token = tokens.get(index);

            if ("(".equals(token)) {
                int closing = closingParenthesis(statement, index, tokens.size());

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

        return last;
    }

    /**
     * The spelling of a type named as any other name is: its {@code parts} name
     * parts as the statement writes them, their SQL identifier delimiters
     * included, joined by the dots between them.
     */
    private static int nameSpellingEnd(ScannedStatement statement, int first, int parts) {
        List<String> tokens = statement.tokens();
        int spelled = 0;
        int index = first;
        int last = first;

        while (spelled < parts) {
            if (index >= tokens.size() || !isName(tokens.get(index))) {
                break;
            }

            spelled++;
            last = index;
            index++;

            if (spelled == parts || index >= tokens.size() || !".".equals(tokens.get(index))) {
                break;
            }

            index++;
        }

        return last;
    }

    /**
     * The index of the parenthesis that closes the one at {@code opening}, or
     * {@code -1} when the tokens before {@code end} close none.
     */
    public static int closingParenthesis(ScannedStatement statement, int opening, int end) {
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
}
