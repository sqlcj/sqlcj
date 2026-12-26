package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.Alias;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.RangeVar;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.SqlTokens;
import org.sqlcj.sql.StoredName;

import java.util.ArrayList;
import java.util.List;

/**
 * The names one query writes, read from its own tokens.
 *
 * <p>PostgreSQL's tree reports every name as the name PostgreSQL stores, which
 * folds an undelimited name to lower case and drops the delimiters of a
 * delimited one. A diagnostic quotes a name as the query writes it and the
 * generated API names a table as the query writes it, so both are read from the
 * tokens at the position the tree reports, and never decide a match of the names
 * check.
 */
final class WrittenNames {

    private WrittenNames() {
    }

    /**
     * The parts of the possibly qualified name written at one location, each
     * without its SQL identifier delimiters and with its letters as the query
     * writes them, and no part at all where the query writes no name there.
     */
    static List<String> parts(ScannedQuery scanned, int location) {
        int from = scanned.tokenIndexAt(location);

        if (from < 0) {
            return List.of();
        }

        List<String> tokens = scanned.tokens();
        List<String> parts = new ArrayList<>();
        int index = from;

        while (index < tokens.size() && SqlTokens.isName(tokens.get(index))) {
            parts.add(SqlTokens.unquote(tokens.get(index)));
            index++;

            if (index >= tokens.size() || !".".equals(tokens.get(index))) {
                break;
            }

            index++;
        }

        return List.copyOf(parts);
    }

    /**
     * The token of the column name one reference reads, which is the last field
     * it names, and {@code -1} where the query does not write the reference's
     * fields at its location.
     */
    static int columnToken(ScannedQuery scanned, ColumnRef reference) {
        int fields = reference.fields().size();

        // One token stands between two parts, which is the dot.
        return parts(scanned, reference.location()).size() == fields
            ? scanned.tokenIndexAt(reference.location()) + 2 * (fields - 1)
            : -1;
    }

    /**
     * The name one source writes for its relation, without its schema
     * qualifier, as the query writes it. A source the query writes no name
     * token for keeps the name PostgreSQL stores.
     */
    static String relation(ScannedQuery scanned, RangeVar relation) {
        List<String> parts = parts(scanned, relation.location());

        return parts.isEmpty()
            ? relation.relname()
            : parts.get(parts.size() - 1);
    }

    /**
     * The schema qualifier one source writes, as the query writes it, and
     * {@code null} where it writes none.
     */
    static String schema(ScannedQuery scanned, RangeVar relation) {
        if (relation.schemaname() == null || relation.schemaname().isEmpty()) {
            return null;
        }

        List<String> parts = parts(scanned, relation.location());

        return parts.size() < 2
            ? relation.schemaname()
            : parts.get(parts.size() - 2);
    }

    /**
     * The name one source exposes, as the query writes it: its alias where it
     * writes one and its relation name otherwise.
     */
    static String exposed(ScannedQuery scanned, RangeVar relation) {
        String alias = alias(scanned, relation.alias(), relation.location());

        return alias == null
            ? relation(scanned, relation)
            : alias;
    }

    /**
     * The alias written after the name at {@code location}, as the query writes
     * it, and {@code null} where the query writes none. The tree reports an
     * alias only as the name it stores, so the written one is the name token
     * after the source's own name and after the {@code AS} written before it.
     */
    static String alias(ScannedQuery scanned, Alias alias, int location) {
        if (alias == null) {
            return null;
        }

        List<String> tokens = scanned.tokens();
        int index = afterName(scanned, location);

        if (index < 0) {
            return alias.aliasname();
        }

        if (index < tokens.size() && "AS".equalsIgnoreCase(tokens.get(index))) {
            index++;
        }

        if (
            index < tokens.size()
                && SqlTokens.isName(tokens.get(index))
                && StoredName.of(tokens.get(index)).equals(alias.aliasname())
        ) {
            return SqlTokens.unquote(tokens.get(index));
        }

        return alias.aliasname();
    }

    /** The index after the possibly qualified name written at one location. */
    private static int afterName(ScannedQuery scanned, int location) {
        int from = scanned.tokenIndexAt(location);

        if (from < 0) {
            return -1;
        }

        List<String> tokens = scanned.tokens();
        int index = from;

        while (index < tokens.size() && SqlTokens.isName(tokens.get(index))) {
            index++;

            if (index >= tokens.size() || !".".equals(tokens.get(index))) {
                return index;
            }

            index++;
        }

        return index;
    }

    /**
     * The column name one reference reads, as the query writes it, which is the
     * last field it names.
     */
    static String column(ScannedQuery scanned, ColumnRef reference) {
        List<String> parts = parts(scanned, reference.location());
        List<Node> fields = reference.fields();

        if (parts.size() == fields.size() && !parts.isEmpty()) {
            return parts.get(parts.size() - 1);
        }

        return storedField(fields, fields.size() - 1);
    }

    /**
     * The qualifier one reference writes, as the query writes it, and
     * {@code null} for an unqualified reference. Only the name directly before
     * the column is the qualifier a source is resolved by, so a reference
     * written with more parts states the innermost one.
     */
    static String qualifier(ScannedQuery scanned, ColumnRef reference) {
        List<Node> fields = reference.fields();

        if (fields.size() < 2) {
            return null;
        }

        List<String> parts = parts(scanned, reference.location());

        if (parts.size() == fields.size()) {
            return parts.get(parts.size() - 2);
        }

        return storedField(fields, fields.size() - 2);
    }

    /** The stored name of one field of a reference, and {@code null} for none. */
    private static String storedField(List<Node> fields, int index) {
        if (index < 0 || index >= fields.size()) {
            return null;
        }

        return fields.get(index) instanceof org.sqlcj.pgparser.nodes.StringValue field
            ? field.sval()
            : null;
    }
}
