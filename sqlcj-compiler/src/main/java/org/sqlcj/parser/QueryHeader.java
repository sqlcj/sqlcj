package org.sqlcj.parser;

/**
 * One parsed query header.
 *
 * @param parameterRecord whether the header carries the {@code params} option,
 *                        which asks for one generated record of the query's
 *                        parameters
 * @param nameColumn      the one-based column of the header line {@code name}
 *                        begins at
 */
public record QueryHeader(
    String name,
    QueryType type,
    boolean parameterRecord,
    int nameColumn
) {
}
