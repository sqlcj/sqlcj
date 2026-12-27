package org.sqlcj.parser;

import java.util.List;

/**
 * One named query.
 *
 * @param line       the one-based line of the query header in its source, or
 *                   {@code 0} when the source line is unknown
 * @param comment    the comment lines written directly under the query's
 *                   header, each without its {@code --} and one following
 *                   space, in source order
 * @param writtenSql the query's SQL as the source writes it, without its
 *                   comment lines and without the blank lines before its first
 *                   and after its last line, joined by {@code \n}
 * @param parameterRecord
 *                   whether the query's header carries the {@code params}
 *                   option, so that its parameters are one generated record
 * @param sqlLine    the one-based line of the source {@code sql} begins at, or
 *                   {@code 0} when it is unknown
 * @param sqlColumn  the one-based column of that line {@code sql} begins at, or
 *                   {@code 0} when it is unknown
 * @param nameColumn the one-based column of the header line {@code name} begins
 *                   at, or {@code 0} when it is unknown
 */
public record Query(
    String name,
    QueryType type,
    String sql,
    int line,
    List<String> comment,
    String writtenSql,
    boolean parameterRecord,
    int sqlLine,
    int sqlColumn,
    int nameColumn
) {

    public Query(String name, QueryType type, String sql) {
        this(name, type, sql, 0);
    }

    public Query(String name, QueryType type, String sql, int line) {
        this(name, type, sql, line, List.of(), sql);
    }

    /** A query whose header carries no option. */
    public Query(
        String name,
        QueryType type,
        String sql,
        int line,
        List<String> comment,
        String writtenSql
    ) {
        this(name, type, sql, line, comment, writtenSql, false);
    }

    /** A query whose name and SQL begin at unknown positions of its source. */
    public Query(
        String name,
        QueryType type,
        String sql,
        int line,
        List<String> comment,
        String writtenSql,
        boolean parameterRecord
    ) {
        this(name, type, sql, line, comment, writtenSql, parameterRecord, 0, 0, 0);
    }
}
