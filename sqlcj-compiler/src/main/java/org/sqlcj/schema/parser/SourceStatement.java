package org.sqlcj.schema.parser;

import org.sqlcj.sql.ScannedStatement;
import org.sqlcj.sql.SourcePositions;

import java.util.List;

/**
 * One statement of a schema source: its own SQL text, the tokens PostgreSQL's
 * scanner read it as, and the position each of them stands at in the file.
 *
 * <p>The text is the span PostgreSQL's scanner reported for the statement,
 * which carries the whitespace and the comments written before it and no
 * statement separator, so every location of the statement's parse tree is an
 * offset into exactly this text.
 *
 * <p>The tokens are the scanner's own tokens with the comments left out, which
 * is what the rules that read a statement's words compare. A statement's line
 * and column are those of its first such token rather than of its text,
 * because the text begins at the whitespace and comments before the statement.
 */
final class SourceStatement implements ScannedStatement {

    /** The statement's own SQL text, as the file writes it. */
    private final String sql;

    /** The text of each non-comment token, in order. */
    private final List<String> tokens;

    /** The byte offset in {@link #sql} each token begins at. */
    private final int[] byteStarts;

    /** The byte offset in {@link #sql} directly after each token. */
    private final int[] byteEnds;

    /** The character offset in {@link #sql} each token begins at. */
    private final int[] charStarts;

    /** The character offset in {@link #sql} directly after each token. */
    private final int[] charEnds;

    /** The line of the file the statement's first token stands on. */
    private final int line;

    /** The column of that line the statement's first token stands at. */
    private final int column;

    /** The character offset of {@link #sql} in the whole source. */
    private final int charOffset;

    /** The positions of the whole source, which a diagnostic is named in. */
    private final SourcePositions positions;

    SourceStatement(
        String sql,
        List<String> tokens,
        int[] byteStarts,
        int[] byteEnds,
        int[] charStarts,
        int[] charEnds,
        int line,
        int column,
        int charOffset,
        SourcePositions positions
    ) {
        this.sql = sql;
        this.tokens = tokens;
        this.byteStarts = byteStarts;
        this.byteEnds = byteEnds;
        this.charStarts = charStarts;
        this.charEnds = charEnds;
        this.line = line;
        this.column = column;
        this.charOffset = charOffset;
        this.positions = positions;
    }

    String sql() {
        return sql;
    }

    @Override
    public List<String> tokens() {
        return tokens;
    }

    int line() {
        return line;
    }

    int column() {
        return column;
    }

    /**
     * The index of the token one location of the parse tree stands at, which is
     * the token whose own bytes hold that byte offset, or {@code -1} for a
     * location the statement writes no token for, such as the {@code -1} of a
     * node PostgreSQL synthesized.
     */
    @Override
    public int tokenIndexAt(int byteOffset) {
        for (int index = 0; index < byteStarts.length; index++) {
            if (byteOffset >= byteStarts[index] && byteOffset < byteEnds[index]) {
                return index;
            }
        }

        return -1;
    }

    /**
     * The text the statement writes from the first token of {@code fromToken}
     * to the last token of {@code toToken}, with its whitespace runs written as
     * one space, so a span that crosses lines reads as one line.
     */
    @Override
    public String text(int fromToken, int toToken) {
        if (fromToken < 0 || toToken < fromToken || toToken >= charStarts.length) {
            return "";
        }

        return sql
            .substring(charStarts[fromToken], charEnds[toToken])
            .replaceAll("\\s+", " ")
            .trim();
    }

    /**
     * The text the statement writes from the first token of {@code fromToken}
     * to the last token of {@code toToken}, exactly as it is written, comments
     * and line breaks included, which is what a span read again as SQL needs.
     */
    String rawText(int fromToken, int toToken) {
        if (fromToken < 0 || toToken < fromToken || toToken >= charStarts.length) {
            return "";
        }

        return sql.substring(charStarts[fromToken], charEnds[toToken]).strip();
    }

    /** The line of the file one cursor position of this statement stands on. */
    int lineOf(int cursorPosition) {
        return positions.line(charOffsetOf(cursorPosition));
    }

    /** The column of that line the cursor position stands at. */
    int columnOf(int cursorPosition) {
        return positions.column(charOffsetOf(cursorPosition));
    }

    private int charOffsetOf(int cursorPosition) {
        return charOffset + SourcePositions.charOffsetOfCodePoint(sql, cursorPosition);
    }
}
