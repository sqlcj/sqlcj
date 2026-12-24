package org.sqlcj.compiler;

import org.sqlcj.analysis.QueryGroupModel;

import java.nio.file.Path;

/**
 * One configuration entry whose schema and queries sqlcj accepts.
 *
 * @param queriesPath the absolute path of the entry's query source, which
 *     locates a diagnostic of one of its queries
 * @param namespace the PostgreSQL schema the entry's configuration names, and
 *     {@code null} when it names none
 * @param group the entry's analyzed queries, in the order its source states
 *     them
 */
public record AnalyzedSource(
    Path queriesPath,
    String namespace,
    QueryGroupModel group
) {
}
