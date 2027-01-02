package org.sqlcj.sql;

import org.sqlcj.pgparser.PgParser;
import org.sqlcj.pgparser.PgParserException;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.RawStmt;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeCast;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads one query source with PostgreSQL's own grammar.
 *
 * <p>One parser owns one parser of PostgreSQL's grammar and the thread it runs
 * on, so one is built for a whole compilation run, shared by every query and
 * every view query that run reads, and closed when the run ends; see
 * {@link #close()}.
 */
public final class SqlParser implements AutoCloseable {

    /**
     * The rejection of a source of several statements. The driver would run
     * each of them, although only the first one is analyzed.
     */
    private static final String SEVERAL_STATEMENTS_REJECTION = """
        A query is one statement, but this one has %d; write each statement as a query of its own, \
        under its own '-- name:' header""";

    /** Writes the named placeholders of a source as PostgreSQL reads them. */
    private final PlaceholderPass placeholderPass = new PlaceholderPass();

    /** PostgreSQL's own parser, which reads every source. */
    private final PgParser pgParser = new PgParser();

    /** The character PostgreSQL's parser, which reads C text, ends a source at. */
    private static final char NUL = '\0';

    /**
     * Parses one SQL source into its statement, its built positional parameters,
     * its placeholder occurrences in textual order, and its wildcard select
     * items with their spans in the built SQL.
     *
     * <p>The source's named placeholders are written as the {@code $n}
     * PostgreSQL reads before its grammar reads the source, so sqlcj's own
     * placeholder syntax never reaches that grammar; see
     * {@link PlaceholderPass}.
     *
     * <p>A source PostgreSQL's scanner rejects, such as one with an unterminated
     * string literal, and a source its grammar rejects fail with PostgreSQL's
     * own message, with a {@code $n} the pass itself wrote quoted as the source
     * spells it.
     *
     * <p>A source of more than one statement is rejected. An empty statement,
     * such as the one between two semicolons, does not count.
     *
     * <p>A source PostgreSQL rejects at an anonymous {@code ?} placeholder or at
     * an unsupported named placeholder is returned with no statement, because
     * sqlcj states the diagnostic of either itself and semantic analysis reports
     * it before every rule of its own; see {@link PlaceholderDiagnostics}.
     */
    public ParsedSql parse(String sql) {
        int nul = sql.indexOf(NUL);

        if (nul >= 0) {
            throw new SqlParseException(
                "The character U+0000 is not allowed, because PostgreSQL ends the text at it; remove it",
                nul,
                nul + 1,
                null
            );
        }

        PlaceholderPass.PassedSql passed;

        try {
            passed = placeholderPass.pass(pgParser, sql);
        } catch (PgParserException failure) {
            throw scanFailure(sql, failure);
        }

        ScannedQuery scanned = new ScannedQuery(sql, passed, this::readsAs);

        List<RawStmt> statements;

        try {
            statements = pgParser.parse(passed.text()).stmts();
        } catch (PgParserException failure) {
            PlaceholderDiagnostics.Rejected rejected = PlaceholderDiagnostics.rejected(
                pgParser,
                passed,
                failure
            );

            if (rejected == null) {
                throw syntaxFailure(passed, scanned, failure);
            }

            return rejectedSql(passed, rejected, scanned);
        }

        if (statements.isEmpty()) {
            throw new SqlParseException("SQL source contains no statement.");
        }

        if (statements.size() > 1) {
            throw severalStatements(statements, scanned);
        }

        Node statement = statements.get(0).stmt();

        List<PlaceholderOccurrence> placeholders = new ArrayList<>();
        List<WildcardOccurrence> wildcards = new ArrayList<>();

        SqlParameters parameters = new SqlParameterBuilder(sql, passed, scanned, statement)
            .build(placeholders, wildcards);

        return new ParsedSql(statement, parameters, placeholders, wildcards, scanned);
    }

    /**
     * Reports whether PostgreSQL reads a cast to one written type name as a cast
     * to the type it stores under the given name, which its grammar decides: it
     * folds the letters of an undelimited name, and reads some words as a type
     * of its own or as no type at all.
     */
    public boolean readsAsType(String written, String storedName) {
        List<RawStmt> statements;

        try {
            statements = pgParser.parse("SELECT NULL::" + written).stmts();
        } catch (PgParserException failure) {
            return false;
        }

        return statements.size() == 1
            && statements.get(0).stmt() instanceof SelectStmt select
            && select.targetList().size() == 1
            && select.targetList().get(0) instanceof ResTarget target
            && target.val() instanceof TypeCast cast
            && cast.typeName().names().size() == 1
            && cast.typeName().names().get(0) instanceof StringValue name
            && name.sval().equals(storedName);
    }

    /** Reports whether PostgreSQL reads one written text as the whole of one expression. */
    boolean readsAs(String written, Node expression) {
        Node read = selected(written);

        return read != null && isSameText(read, expression);
    }

    /**
     * Reports whether PostgreSQL reads a cast directly after one written text as
     * a cast of the whole expression, rather than of the last part of it.
     */
    public boolean readsAsCastOf(String written, Node expression) {
        return selected(written + "::text") instanceof TypeCast cast
            && isSameText(cast.arg(), expression);
    }

    /**
     * Whether two expressions are written the same. A text read on its own numbers
     * its named placeholders anew, so their numbers do not count.
     */
    private static boolean isSameText(Node read, Node expression) {
        return NodeWalk.isSame(
            read,
            expression,
            (first, second) -> first instanceof ParamRef && second instanceof ParamRef
        );
    }

    /**
     * The one expression PostgreSQL reads in one written text, and {@code null}
     * for a text that is none or that states more than one expression.
     */
    private Node selected(String written) {
        List<RawStmt> statements;

        try {
            statements = pgParser.parse(placeholderPass.pass(pgParser, "SELECT " + written).text()).stmts();
        } catch (PgParserException failure) {
            return null;
        }

        return statements.size() == 1
            && statements.get(0).stmt() instanceof SelectStmt select
            && select.targetList().size() == 1
            && select.targetList().get(0) instanceof ResTarget target
            && (target.name() == null || target.name().isEmpty())
            && select.fromClause().isEmpty()
                ? target.val()
                : null;
    }

    /** Stops the thread PostgreSQL's own parser runs on. */
    @Override
    public void close() {
        pgParser.close();
    }

    /**
     * The rejection of a source of several statements, at the first word of the
     * second one. A misspelled query header leaves one, because it is a comment
     * of the query above it then.
     */
    private SqlParseException severalStatements(List<RawStmt> statements, ScannedQuery scanned) {
        int from = scanned.sourceOffsetOf(statements.get(1).stmtLocation());
        int token = scanned.tokenFrom(from);

        return new SqlParseException(
            SEVERAL_STATEMENTS_REJECTION.formatted(statements.size()),
            token < 0 ? 0 : scanned.charStart(token),
            token < 0 ? 0 : scanned.charEnd(token),
            null
        );
    }

    /**
     * The failure of a source PostgreSQL's scanner rejects, at the line it
     * stopped on from there on, because the scanner states no end.
     */
    private SqlParseException scanFailure(String sql, PgParserException failure) {
        if (failure.cursorPosition() <= 0) {
            return new SqlParseException(SyntaxReason.of(failure), failure);
        }

        int start = SourcePositions.charOffsetOfCodePoint(sql, failure.cursorPosition());
        int end = start;

        while (end < sql.length() && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') {
            end++;
        }

        return new SqlParseException(SyntaxReason.of(failure), start, end, failure);
    }

    /**
     * The failure of a source PostgreSQL's grammar rejects, at the token it
     * stopped at, which is the last one for a source that ends too early.
     */
    private SqlParseException syntaxFailure(
        PlaceholderPass.PassedSql passed,
        ScannedQuery scanned,
        PgParserException failure
    ) {
        String reason = syntaxReason(passed, failure);

        if (failure.cursorPosition() <= 0 || scanned.tokens().isEmpty()) {
            return new SqlParseException(reason, failure);
        }

        int token = scanned.tokenFrom(
            passed.sourceOffset(
                SourcePositions.charOffsetOfCodePoint(passed.text(), failure.cursorPosition())
            )
        );

        if (token < 0) {
            token = scanned.tokens().size() - 1;
        }

        return new SqlParseException(reason, scanned.charStart(token), scanned.charEnd(token), failure);
    }

    /**
     * One source PostgreSQL rejected at a placeholder form sqlcj states the
     * diagnostic of itself, carried with no statement and with the one
     * placeholder fact semantic analysis rejects it by, so that the rejection is
     * exactly the one an accepted parse would reach.
     */
    private ParsedSql rejectedSql(
        PlaceholderPass.PassedSql passed,
        PlaceholderDiagnostics.Rejected rejected,
        ScannedQuery scanned
    ) {
        return new ParsedSql(
            null,
            new SqlParameters(
                passed.text(),
                List.of(),
                List.of(),
                passed.names(),
                rejected.isAnonymous()
                    ? List.of()
                    : List.of(rejected.named()),
                false,
                rejected.isAnonymous()
            ),
            List.of(),
            List.of(),
            scanned
        );
    }

    /**
     * PostgreSQL's own reason for rejecting one passed source, with a
     * placeholder the pass itself wrote quoted as the source spells it, because
     * the diagnostic quotes the query as the user wrote it and a {@code $n} the
     * pass wrote is sqlcj's own text.
     */
    private String syntaxReason(PlaceholderPass.PassedSql passed, PgParserException failure) {
        String reason = SyntaxReason.of(failure);

        if (failure.cursorPosition() <= 0) {
            return reason;
        }

        PlaceholderPass.WrittenPlaceholder placeholder = passed.placeholderAt(
            SourcePositions.charOffsetOfCodePoint(passed.text(), failure.cursorPosition())
        );

        if (placeholder == null) {
            return reason;
        }

        return reason.replace(
            "\"%s\"".formatted(placeholder.parameter()),
            "\"%s\"".formatted(placeholder.written())
        );
    }
}
