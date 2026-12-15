package org.sqlcj.sql;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.parser.Token;
import net.sf.jsqlparser.statement.Statement;
import org.sqlcj.pgparser.PgParser;
import org.sqlcj.pgparser.PgParserException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reads one query source, first with PostgreSQL's own grammar and then with the
 * parser the analysis reads the syntax tree of.
 *
 * <p>One parser owns one parser of PostgreSQL's grammar and the thread it runs
 * on, so one is built for a whole compilation run, shared by every query and
 * every view query that run reads, and closed when the run ends; see
 * {@link #close()}.
 */
public final class SqlParser implements AutoCloseable {

    private final SqlParameterCompiler parameterCompiler = new SqlParameterCompiler();

    /** Writes the named placeholders of a source as PostgreSQL reads them. */
    private final PlaceholderPass placeholderPass = new PlaceholderPass();

    /** PostgreSQL's own parser, which reads every source before the analysis. */
    private final PgParser pgParser = new PgParser();

    /**
     * Parses one SQL source into its statement, its compiled positional
     * parameters, its placeholder occurrences in textual order, and its
     * wildcard select items with their spans in the compiled SQL.
     *
     * <p>The parser used for the returned statement is captured while parsing.
     * {@link CCJSqlParserUtil} hands a newly created parser to the consumer
     * again when it retries a source with complex parsing, so the last captured
     * parser owns the syntax tree of the returned statement.
     *
     * <p>Each parser is handed the words PostgreSQL does not reserve as names
     * first, so a query over a {@code settings} or {@code day} column parses as
     * PostgreSQL reads it; see {@link KeywordNames}.
     *
     * <p>A parse that fails at such a word the parser itself reserves fails in a
     * position those rules read no name in, so it is rejected naming the word as
     * the source writes it and how to write it instead, rather than with the
     * parser's own token message; see
     * {@link KeywordNames#unreadableName(String)}. Every other syntax failure
     * keeps the reason it has.
     */
    public ParsedSql parse(String sql) {
        requireReadByPostgres(sql);

        AtomicReference<CCJSqlParser> parser = new AtomicReference<>();

        Statement statement;

        try {
            statement = CCJSqlParserUtil.parse(sql, KeywordNames.queryNames(sql, parser::set));
        } catch (JSQLParserException e) {
            Token unexpected = SqlParseReason.unexpectedToken(e);

            if (unexpected != null && KeywordNames.isReservedCandidate(unexpected)) {
                throw new SqlParseException(KeywordNames.unreadableName(unexpected.image), e);
            }

            throw new SqlParseException(SqlParseReason.of(e, false), e);
        }

        if (statement == null || parser.get() == null) {
            throw new SqlParseException("SQL source contains no statement.");
        }

        List<PlaceholderOccurrence> placeholders = new ArrayList<>();
        List<WildcardOccurrence> wildcards = new ArrayList<>();

        SqlParameters parameters = parameterCompiler.compile(
            sql,
            parser.get().getASTRoot(),
            placeholders,
            wildcards
        );

        return new ParsedSql(statement, parameters, placeholders, wildcards);
    }

    /** Stops the thread PostgreSQL's own parser runs on. */
    @Override
    public void close() {
        pgParser.close();
    }

    /**
     * Requires that PostgreSQL's own grammar reads one source, after the
     * placeholder pass wrote the source's named placeholders as the
     * {@code $n} PostgreSQL reads; see {@link PlaceholderPass}.
     *
     * <p>A source PostgreSQL's scanner rejects, such as one with an
     * unterminated string literal, and a source its grammar rejects, each fail
     * with PostgreSQL's own message.
     *
     * <p>A source whose tokens hold an operator written with a {@code ?}, or a
     * {@code :} the pass left outside a subscript, is read on even when
     * PostgreSQL rejects it, because sqlcj states the diagnostic of an
     * anonymous and of an unsupported named placeholder itself.
     */
    private void requireReadByPostgres(String sql) {
        PlaceholderPass.PassedSql passed;

        try {
            passed = placeholderPass.pass(pgParser, sql);
        } catch (PgParserException failure) {
            throw new SqlParseException(SyntaxReason.of(failure), failure);
        }

        try {
            pgParser.parse(passed.text());
        } catch (PgParserException failure) {
            if (passed.hasAnonymousOperator() || passed.hasUnwrittenColon()) {
                return;
            }

            throw new SqlParseException(syntaxReason(passed, failure), failure);
        }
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
