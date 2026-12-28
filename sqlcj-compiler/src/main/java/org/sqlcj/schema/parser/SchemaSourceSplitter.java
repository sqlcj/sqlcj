package org.sqlcj.schema.parser;

import org.sqlcj.pgparser.PgParser;
import org.sqlcj.pgparser.PgParserException;
import org.sqlcj.pgparser.StatementLocation;
import org.sqlcj.pgparser.nodes.ScanToken;
import org.sqlcj.pgparser.nodes.Token;
import org.sqlcj.sql.SourcePositions;
import org.sqlcj.sql.SyntaxReason;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits one schema source into the statements it states, so that each of them
 * is parsed alone and a statement PostgreSQL cannot read fails only itself.
 *
 * <p>The boundaries and the tokens are PostgreSQL's own: its scanner finds
 * where each statement begins and how long it is, and reads the whole source as
 * the tokens the statement rules compare. A quoted string, a quoted
 * identifier, a comment, and a dollar-quoted body are therefore kept whole as
 * PostgreSQL keeps them, and a source the scanner rejects fails with
 * PostgreSQL's own reason.
 *
 * <p>Two line-based rules decide which text of the source is SQL at all, and
 * both run before scanning: a psql meta-command line is blanked, and the first
 * line MyBatis Migrations reads as its undo marker ends the source.
 */
final class SchemaSourceSplitter {

    /**
     * The beginning of a line MyBatis Migrations reads as the undo marker of a
     * migration script: a comment opened by {@code --} or {@code //}, then
     * {@code //}, then {@code @UNDO}, with spaces and tabs allowed between the
     * parts and any text allowed after them.
     */
    private static final Pattern UNDO_MARKER = Pattern.compile("[ \t]*(?:--|//)[ \t]*//[ \t]*@UNDO");

    /** The tokens PostgreSQL's scanner reads that state no word of a statement. */
    private static final Set<Token> SEPARATORS = Set.of(
        Token.SQL_COMMENT,
        Token.C_COMMENT,
        Token.ASCII_59
    );

    /** The character PostgreSQL's parser, which reads C text, ends a source at. */
    private static final char NUL = '\0';

    private SchemaSourceSplitter() {
    }

    /**
     * The statements of one schema source, in order. A boundary with no tokens
     * before it states no statement, and text PostgreSQL's scanner leaves
     * outside every boundary, which is what an unclosed parenthesis leaves, is
     * one statement of its own, which the parser then rejects as PostgreSQL
     * does.
     *
     * <p>The source ends at the first line MyBatis Migrations reads as its undo
     * marker, so an undo section MyBatis skips states no statement here either.
     *
     * <p>A psql meta-command line, such as the {@code \restrict} lines recent
     * {@code pg_dump} releases write, is blanked before scanning, because its
     * first character is a lexical error. Blanking keeps every later line and
     * column, and ending the source keeps every earlier one, so a reported
     * position is always a position in the source as the user wrote it.
     */
    static List<SourceStatement> split(PgParser parser, String source) {
        String scannable = blankMetaCommandLines(endAtUndoMarker(source));
        SourcePositions positions = new SourcePositions(scannable);
        int nul = scannable.indexOf(NUL);

        if (nul >= 0) {
            throw new SchemaParseException(
                "the character U+0000 is not allowed, because PostgreSQL ends the text at it; "
                    + "remove it at column %d".formatted(positions.column(nul)),
                positions.line(nul),
                null
            );
        }

        List<StatementLocation> locations;
        List<ScanToken> tokens;

        try {
            locations = parser.split(scannable);
            tokens = words(parser.scan(scannable).tokens());
        } catch (PgParserException failure) {
            throw sourceFailure(scannable, positions, failure);
        }

        List<SourceStatement> statements = new ArrayList<>();
        int index = 0;

        for (StatementLocation location : locations) {
            int end = location.location() + location.length();

            while (index < tokens.size() && tokens.get(index).start() < location.location()) {
                index++;
            }

            int from = index;

            while (index < tokens.size() && tokens.get(index).end() <= end) {
                index++;
            }

            if (index > from) {
                statements.add(
                    statement(
                        scannable,
                        positions,
                        tokens,
                        from,
                        index,
                        location.location(),
                        positions.charOffset(end)
                    )
                );
            }
        }

        if (index < tokens.size()) {
            statements.add(
                statement(
                    scannable,
                    positions,
                    tokens,
                    index,
                    tokens.size(),
                    tokens.get(index).start(),
                    scannable.length()
                )
            );
        }

        return statements;
    }

    /**
     * The scanner's tokens with the comments and the statement separators left
     * out, because neither states a word of a statement.
     */
    private static List<ScanToken> words(List<ScanToken> tokens) {
        return tokens.stream()
            .filter(token -> !SEPARATORS.contains(token.token()))
            .toList();
    }

    /**
     * One statement, from the tokens of {@code tokens} between {@code from} and
     * {@code to}, whose text runs from the byte offset {@code startByte} to the
     * character offset {@code endChar}.
     */
    private static SourceStatement statement(
        String source,
        SourcePositions positions,
        List<ScanToken> tokens,
        int from,
        int to,
        int startByte,
        int endChar
    ) {
        int count = to - from;

        List<String> words = new ArrayList<>(count);
        int[] byteStarts = new int[count];
        int[] byteEnds = new int[count];
        int[] charStarts = new int[count];
        int[] charEnds = new int[count];

        int charOffset = positions.charOffset(startByte);
        String sql = source.substring(charOffset, endChar);

        for (int index = 0; index < count; index++) {
            ScanToken token = tokens.get(from + index);

            byteStarts[index] = token.start() - startByte;
            byteEnds[index] = token.end() - startByte;
            charStarts[index] = positions.charOffset(token.start()) - charOffset;
            charEnds[index] = positions.charOffset(token.end()) - charOffset;
            words.add(sql.substring(charStarts[index], charEnds[index]));
        }

        int first = positions.charOffset(tokens.get(from).start());

        return new SourceStatement(
            sql,
            List.copyOf(words),
            byteStarts,
            byteEnds,
            charStarts,
            charEnds,
            positions.line(first),
            positions.column(first),
            charOffset,
            positions
        );
    }

    /**
     * The failure of a source PostgreSQL's scanner rejects, such as one with an
     * unterminated dollar-quoted body, stated with PostgreSQL's own reason at
     * the position in the file PostgreSQL stopped at.
     */
    private static SchemaParseException sourceFailure(
        String source,
        SourcePositions positions,
        PgParserException failure
    ) {
        if (failure.cursorPosition() <= 0) {
            return new SchemaParseException(SyntaxReason.of(failure), 0, failure);
        }

        int offset = SourcePositions.charOffsetOfCodePoint(source, failure.cursorPosition());

        return new SchemaParseException(
            SyntaxReason.at(failure, positions.column(offset)),
            positions.line(offset),
            failure
        );
    }

    /**
     * The source up to the first line MyBatis Migrations reads as its undo
     * marker, or the whole source when it has none. MyBatis reads a migration
     * script only as far as that line, so everything from it on, the undo
     * section of the script, states nothing here.
     *
     * <p>The rule is MyBatis's own: it is decided line by line, before
     * scanning, counting {@code \n}, {@code \r\n}, and {@code \r} as one line
     * break, as the rest of the splitter counts them.
     */
    private static String endAtUndoMarker(String source) {
        Matcher matcher = UNDO_MARKER.matcher(source);
        int lineStart = 0;

        for (int i = 0; i <= source.length(); i++) {
            if (i == source.length() || source.charAt(i) == '\n' || source.charAt(i) == '\r') {
                if (matcher.region(lineStart, i).lookingAt()) {
                    return source.substring(0, lineStart);
                }

                if (
                    i + 1 < source.length()
                        && source.charAt(i) == '\r'
                        && source.charAt(i + 1) == '\n'
                ) {
                    i++;
                }

                lineStart = i + 1;
            }
        }

        return source;
    }

    /**
     * The source with every character of a psql meta-command line, a line whose
     * first non-blank character is a backslash, replaced by a space. Line breaks
     * are kept, so the blanked source has the lines and columns of the original.
     */
    private static String blankMetaCommandLines(String source) {
        char[] characters = source.toCharArray();
        int lineStart = 0;

        for (int i = 0; i <= characters.length; i++) {
            if (i == characters.length || characters[i] == '\n' || characters[i] == '\r') {
                blankMetaCommandLine(characters, lineStart, i);

                if (
                    i + 1 < characters.length
                        && characters[i] == '\r'
                        && characters[i + 1] == '\n'
                ) {
                    i++;
                }

                lineStart = i + 1;
            }
        }

        return new String(characters);
    }

    private static void blankMetaCommandLine(char[] characters, int from, int to) {
        for (int i = from; i < to; i++) {
            if (characters[i] == ' ' || characters[i] == '\t') {
                continue;
            }

            if (characters[i] != '\\') {
                return;
            }

            Arrays.fill(characters, from, to, ' ');

            return;
        }
    }
}
