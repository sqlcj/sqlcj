package org.sqlcj.sql;

import org.sqlcj.pgparser.nodes.Node;

import java.util.List;

/**
 * Syntax-level result of parsing one query SQL source.
 *
 * @param statement    the statement PostgreSQL's grammar read, and {@code null}
 *                     for a source PostgreSQL rejected whose rejection is a
 *                     placeholder form sqlcj states the diagnostic of itself,
 *                     which semantic analysis reports before every rule of its
 *                     own
 * @param parameters   the parameters built from the {@code $N} and
 *                     {@code :name} placeholders of the same source, whose
 *                     {@link SqlParameters#executableSql()} semantic analysis
 *                     writes the executed statement from
 * @param placeholders the placeholder occurrences of the same source in textual
 *                     order, one per placeholder the tree states, at every
 *                     clause and nesting depth
 * @param wildcards    the wildcard select items of the same source, one per item
 *                     the tree states, at every clause and nesting depth, each
 *                     with the span the item takes in
 *                     {@link SqlParameters#executableSql()}
 * @param scanned      the source as PostgreSQL's scanner read it, which states
 *                     the text the source writes for a part of the tree, because
 *                     the tree folds a written name and states no parenthesis of
 *                     an expression
 */
public record ParsedSql(
    Node statement,
    SqlParameters parameters,
    List<PlaceholderOccurrence> placeholders,
    List<WildcardOccurrence> wildcards,
    ScannedQuery scanned
) {

    public ParsedSql {
        placeholders = List.copyOf(placeholders);
        wildcards = List.copyOf(wildcards);
    }
}
