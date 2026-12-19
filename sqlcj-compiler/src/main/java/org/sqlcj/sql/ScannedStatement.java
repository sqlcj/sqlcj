package org.sqlcj.sql;

import java.util.List;

/**
 * One statement as PostgreSQL's scanner read it: the tokens it wrote, with its
 * comments left out, and the text each span of them takes.
 *
 * <p>PostgreSQL's tree folds a written name to the name it stores and replaces a
 * written type spelling with the type's own name, so both the text a diagnostic
 * quotes and the spelling a declared type is resolved by are read from these
 * tokens, at the positions the tree reports. A schema statement and a query
 * source each state their tokens this way, so the rules that read them are
 * written once; see {@link SqlTokens}.
 */
public interface ScannedStatement {

    /** The text of each non-comment token, in the order the statement writes them. */
    List<String> tokens();

    /**
     * The index of the token one location of the parse tree stands at, which is
     * the token whose own bytes hold that byte offset, or {@code -1} for a
     * location the statement writes no token for, such as the {@code -1} of a
     * node PostgreSQL synthesized.
     */
    int tokenIndexAt(int byteOffset);

    /**
     * The text the statement writes from the first token of {@code fromToken} to
     * the last token of {@code toToken}, with its whitespace runs written as one
     * space, so a span that crosses lines reads as one line.
     */
    String text(int fromToken, int toToken);
}
