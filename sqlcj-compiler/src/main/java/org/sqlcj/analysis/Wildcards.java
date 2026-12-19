package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.ResTarget;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The columns each analyzed wildcard of one statement selects, written as the
 * executed statement lists them, recorded against the select item the SQL parser
 * reported, which is how the expansion of a clause's analysis meets the wildcard
 * span that parser reported.
 *
 * <p>PostgreSQL's nodes are records compared by value, so a wildcard is recorded
 * against where it stands rather than against the node's own equality.
 *
 * <p>A wildcard this analyzer never expands — one of a predicate subquery, whose
 * items reach the database as written — is recorded by no clause and therefore
 * stays in the executed statement as the query writes it.
 */
final class Wildcards {

    /** The columns one wildcard selects, by where its own select item stands. */
    private final Map<Integer, String> columnLists = new LinkedHashMap<>();

    /**
     * Records the columns one wildcard select item selects. The same item is
     * analyzed twice where two clauses of one statement read the same query, so
     * recording it again states the same columns, and stating other columns for
     * it is a defect of this analyzer.
     */
    void record(ResTarget selectItem, String columnList) {
        String recorded = columnLists.putIfAbsent(selectItem.location(), columnList);

        if (recorded != null && !recorded.equals(columnList)) {
            throw new IllegalStateException(
                "Wildcard %s was expanded as both '%s' and '%s'."
                    .formatted(selectItem, recorded, columnList)
            );
        }
    }

    /**
     * The columns one wildcard select item selects, and {@code null} when no
     * clause of the statement expanded it.
     */
    String columnList(ResTarget selectItem) {
        return columnLists.get(selectItem.location());
    }
}
