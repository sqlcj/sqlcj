package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.Node;

import java.util.List;

/**
 * One call the function catalogue may type, read from PostgreSQL's tree: the
 * called name as the query writes it, the form the query writes it in, and the
 * arguments in that order.
 */
record CatalogueCall(
    String name,
    FunctionCatalogue.Form form,
    List<Node> arguments
) {
}
