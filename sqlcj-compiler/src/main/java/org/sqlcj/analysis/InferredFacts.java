package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.Node;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What the expressions inside a call or an aggregate state, each read once. A
 * call is read several times until one reading states its result, while reading
 * such an expression types the parameters inside it, which is done only once.
 */
final class InferredFacts {

    private final Map<Node, Inferred> inferred = new IdentityHashMap<>();

    /** The fact one expression states at one level, and {@code null} for one that states none. */
    FunctionCatalogue.Argument of(
        Node expression,
        Scope scope,
        Supplier<FunctionCatalogue.Argument> fact
    ) {
        Inferred known = inferred.get(expression);

        if (known == null || known.scope() != scope) {
            known = new Inferred(scope, fact.get());

            inferred.put(expression, known);
        }

        return known.fact();
    }

    private record Inferred(Scope scope, FunctionCatalogue.Argument fact) {
    }
}
