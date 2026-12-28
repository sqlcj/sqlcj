package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.sql.ScannedQuery;

import java.util.ArrayList;
import java.util.List;

/**
 * The column scope of one query level: the sources that level resolves a
 * column reference against, the common table expressions in scope there,
 * and the level enclosing it, which is {@code null} for a query no
 * analyzed query encloses.
 *
 * <p>A predicate subquery is the level inside the level its predicate
 * stands in, so a column resolves in its own sources first and then in
 * each enclosing level outward, as PostgreSQL resolves a correlated
 * reference. A join condition's level is the sources of its own join group
 * up to and including its own joined source. The body of a
 * {@code LATERAL} source is the level inside a level of the sources
 * written before that source.
 *
 * <p>Every level carries the source its query was read from, because
 * PostgreSQL's tree reports a column name only as the name PostgreSQL stores
 * and a diagnostic quotes it as the query writes it. A view's defining query is
 * read as a source of its own, so the level a column resolves in states which
 * query's tokens that column's name is written in.
 *
 * <p>The level a select list reads carries the grouped expressions that a
 * grouping set leaves out of some rows, which read {@code NULL} there. Every
 * other level carries none. A column left out is nullable in its own source
 * instead; see {@link GroupingSets}.
 */
record Scope(
    ScannedQuery scanned,
    List<Source> sources,
    List<Source> commonTableExpressions,
    Scope enclosing,
    List<Node> leftOut
) {

    /** A level whose rows leave no grouped expression out. */
    Scope(
        ScannedQuery scanned,
        List<Source> sources,
        List<Source> commonTableExpressions,
        Scope enclosing
    ) {
        this(scanned, sources, commonTableExpressions, enclosing, List.of());
    }

    /** A lone query level, which no analyzed query encloses. */
    static Scope of(
        ScannedQuery scanned,
        List<Source> sources,
        List<Source> commonTableExpressions
    ) {
        return new Scope(scanned, sources, commonTableExpressions, null);
    }

    /** A lone query level that declares no common table expression. */
    static Scope of(ScannedQuery scanned, List<Source> sources) {
        return of(scanned, sources, List.of());
    }

    /**
     * The sources every level makes visible, from the innermost level
     * outward, which are the sources a column reference may name. A join
     * group's merged source exposes no name of its own, so it is none of
     * them.
     */
    List<Source> visibleSources() {
        List<Source> visible = new ArrayList<>();

        for (Scope level = this; level != null; level = level.enclosing()) {
            level.sources().stream()
                .filter(source -> !source.merged())
                .forEach(visible::add);
        }

        return visible;
    }
}
