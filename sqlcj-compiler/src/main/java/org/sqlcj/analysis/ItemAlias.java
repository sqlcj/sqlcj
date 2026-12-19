package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.SqlTokens;

import java.util.List;

/**
 * One result alias as the query writes it.
 *
 * <p>PostgreSQL's tree reports an alias only as the name PostgreSQL stores, so
 * the spelling the query wrote is read from the token the alias stands at, which
 * is the last token of the select item's own span. A diagnostic quotes that
 * spelling, the generated API is named after it without its SQL identifier
 * delimiters, and the executed statement reads the stored name.
 *
 * @param raw     the alias as the query writes it, its delimiters included
 * @param written the same alias without its SQL identifier delimiters
 * @param stored  the name PostgreSQL stores for it
 */
record ItemAlias(String raw, String written, String stored) {

    /**
     * The alias one select item writes, and {@code null} where it writes none.
     * The tree reports no alias as the empty name, and the written spelling is
     * the item's last token, which is where every alias stands.
     */
    static ItemAlias of(ScannedQuery scanned, ResTarget item) {
        String stored = item.name();

        if (stored == null || stored.isEmpty()) {
            return null;
        }

        int[] span = scanned.span(item);
        List<String> tokens = scanned.tokens();

        if (span == null || !SqlTokens.isName(tokens.get(span[1]))) {
            return new ItemAlias(stored, stored, stored);
        }

        String raw = tokens.get(span[1]);

        return new ItemAlias(raw, SqlTokens.unquote(raw), stored);
    }
}
