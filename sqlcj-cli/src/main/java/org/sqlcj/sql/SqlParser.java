package org.sqlcj.sql;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.parser.Token;
import net.sf.jsqlparser.statement.Statement;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

public final class SqlParser {

    private final SqlParameterCompiler parameterCompiler = new SqlParameterCompiler();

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
}
