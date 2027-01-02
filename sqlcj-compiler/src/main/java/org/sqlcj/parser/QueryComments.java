package org.sqlcj.parser;

import org.sqlcj.pgparser.PgParser;
import org.sqlcj.pgparser.PgParserException;
import org.sqlcj.pgparser.nodes.ScanToken;
import org.sqlcj.pgparser.nodes.Token;
import org.sqlcj.sql.SourcePositions;
import org.sqlcj.sql.SyntaxReason;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Tells the comments of a query source from its SQL, as PostgreSQL's own scanner
 * reads them.
 *
 * <p>The source is scanned only where its text leaves a question, so that an
 * ordinary query file, whose headers and comments all begin with {@code --},
 * costs no scan.
 */
final class QueryComments {

    private static final String LINE_COMMENT = "--";

    private static final String BLOCK_COMMENT = "/*";

    private QueryComments() {
    }

    /**
     * The one-based lines that begin inside a block comment, where a header is
     * commented out with its query. A source PostgreSQL's scanner rejects has
     * none, because where its comments end is unknown; the text it rejects is
     * then reported where it stands.
     */
    static Set<Integer> commentedLines(String source) {
        Set<Integer> lines = new TreeSet<>();

        if (!source.contains(BLOCK_COMMENT)) {
            return lines;
        }

        List<ScanToken> tokens;

        try (PgParser parser = new PgParser()) {
            tokens = parser.scan(source).tokens();
        } catch (PgParserException failure) {
            return lines;
        }

        SourcePositions positions = new SourcePositions(source);

        for (ScanToken token : tokens) {
            if (token.token() != Token.C_COMMENT) {
                continue;
            }

            int first = positions.line(positions.charOffset(token.start()));
            int last = positions.line(positions.charOffset(token.end()));

            for (int line = first + 1; line <= last; line++) {
                lines.add(line);
            }
        }

        return lines;
    }

    /**
     * The rejection of the first SQL in the lines that no header precedes, or
     * {@code null} when they hold only comments and white space.
     */
    static QueryRejection withoutHeader(List<String> lines) {
        if (lines.stream().allMatch(line -> line.isBlank() || line.stripLeading().startsWith(LINE_COMMENT))) {
            return null;
        }

        String text = String.join("\n", lines);
        SourcePositions positions = new SourcePositions(text);

        try (PgParser parser = new PgParser()) {
            return parser.scan(text)
                .tokens()
                .stream()
                .filter(token -> token.token() != Token.SQL_COMMENT && token.token() != Token.C_COMMENT)
                .findFirst()
                .map(
                    token -> new QueryRejection(
                        positions.line(positions.charOffset(token.start())),
                        "This SQL has no header; write one above it, such as '-- name: FindUser :one'"
                    )
                )
                .orElse(null);
        } catch (PgParserException failure) {
            return new QueryRejection(
                positions.line(SourcePositions.charOffsetOfCodePoint(text, failure.cursorPosition())),
                "The text before the first header is no comment: " + SyntaxReason.of(failure)
            );
        }
    }
}
