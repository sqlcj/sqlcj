package org.sqlcj.sql;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The positions of one schema source or query source.
 *
 * <p>PostgreSQL counts every location of a parse tree and every boundary of a
 * scanned token as a byte offset into the SQL as UTF-8, and its cursor
 * position as a one-based count of code points, while a diagnostic names the
 * line and the column of the source as the user wrote it. Each of those
 * positions is mapped to a character offset here, and from there to a line and
 * a column, counting {@code \n}, {@code \r\n}, and {@code \r} as one line
 * break.
 */
public final class SourcePositions {

    /** The character offset each byte of the source as UTF-8 belongs to. */
    private final int[] charOfByte;

    /** The character offset each line of the source begins at. */
    private final int[] lineStarts;

    public SourcePositions(String source) {
        this.charOfByte = charOfByte(source);
        this.lineStarts = lineStarts(source);
    }

    /**
     * The character offset of one byte offset into the source as UTF-8. A byte
     * offset at or beyond the end of the source is the end of the source.
     */
    public int charOffset(int byteOffset) {
        if (byteOffset < 0) {
            return 0;
        }

        return charOfByte[Math.min(byteOffset, charOfByte.length - 1)];
    }

    /** The one-based line of one character offset. */
    public int line(int charOffset) {
        return lineIndexOf(charOffset) + 1;
    }

    /**
     * The one-based column of one character offset, which is the position of
     * the character within its line, as the line map counts it.
     */
    public int column(int charOffset) {
        return charOffset - lineStarts[lineIndexOf(charOffset)] + 1;
    }

    /**
     * The character offset of PostgreSQL's cursor position in {@code text},
     * which counts code points from 1. A position beyond the text is the end of
     * the text, which is where PostgreSQL reports a failure at the end of
     * input.
     */
    public static int charOffsetOfCodePoint(String text, int cursorPosition) {
        int codePoints = Math.min(
            Math.max(cursorPosition - 1, 0),
            text.codePointCount(0, text.length())
        );

        return text.offsetByCodePoints(0, codePoints);
    }

    private int lineIndexOf(int charOffset) {
        int index = Arrays.binarySearch(lineStarts, charOffset);

        return index >= 0
            ? index
            : -index - 2;
    }

    /**
     * The character offset each byte of the source as UTF-8 belongs to, with
     * one entry past the last byte for the end of the source, so that a
     * position at the end of input maps to the end of the text.
     */
    private static int[] charOfByte(String source) {
        int[] offsets = new int[utf8Length(source) + 1];
        int byteOffset = 0;

        for (int index = 0; index < source.length();) {
            int codePoint = source.codePointAt(index);

            for (int i = utf8Length(codePoint); i > 0; i--) {
                offsets[byteOffset++] = index;
            }

            index += Character.charCount(codePoint);
        }

        offsets[byteOffset] = source.length();

        return offsets;
    }

    private static int utf8Length(String source) {
        int length = 0;

        for (int index = 0; index < source.length();) {
            int codePoint = source.codePointAt(index);

            length += utf8Length(codePoint);
            index += Character.charCount(codePoint);
        }

        return length;
    }

    private static int utf8Length(int codePoint) {
        // Java encodes half of a surrogate pair as one question mark.
        if (codePoint < 0x80 || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
            return 1;
        }

        if (codePoint < 0x800) {
            return 2;
        }

        return codePoint < 0x10000
            ? 3
            : 4;
    }

    /**
     * The character offset each line of the source begins at, counting
     * {@code \n}, {@code \r\n}, and {@code \r} as one line break.
     */
    private static int[] lineStarts(String source) {
        List<Integer> starts = new ArrayList<>();

        starts.add(0);

        for (int i = 0; i < source.length(); i++) {
            char character = source.charAt(i);

            if (character != '\n' && character != '\r') {
                continue;
            }

            if (character == '\r' && i + 1 < source.length() && source.charAt(i + 1) == '\n') {
                i++;
            }

            starts.add(i + 1);
        }

        int[] lineStarts = new int[starts.size()];

        for (int i = 0; i < starts.size(); i++) {
            lineStarts[i] = starts.get(i);
        }

        return lineStarts;
    }
}
