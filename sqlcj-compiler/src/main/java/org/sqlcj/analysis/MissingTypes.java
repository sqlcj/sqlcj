package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.SelectStmt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The expressions of one statement whose type is unknown, so that one run
 * reports every cast the query needs instead of the first one alone.
 */
final class MissingTypes {

    /**
     * The {@code SELECT} whose items are collected, which is the statement
     * itself, and {@code null} for a statement whose items end the analysis.
     * Nothing else of the query reads such an item, so the analysis goes on
     * without its type. An item of a nested query may be read outside it, where
     * a missing type would only cause messages that the cast makes disappear.
     */
    private final SelectStmt result;

    private final List<Missing> missing = new ArrayList<>();

    private final Set<Integer> parameters = new HashSet<>();

    MissingTypes(SelectStmt result) {
        this.result = result;
    }

    /** Reports whether the untyped items of one {@code SELECT} are collected. */
    boolean collectsItemsOf(SelectStmt select) {
        return select == result;
    }

    /**
     * Adds the message about one item of the {@code SELECT} list, which is left
     * out where one of the {@code typing} parameters has no type either: the
     * cast of that parameter may be all the item needs.
     */
    void addItem(String message, Set<Integer> typing) {
        missing.add(new Missing(message, typing));
    }

    /** Adds the message about one parameter, which is reported once however often it is used. */
    void addParameter(int index, String message) {
        if (parameters.add(index)) {
            missing.add(new Missing(message, Set.of()));
        }
    }

    boolean isEmpty() {
        return missing.isEmpty();
    }

    MissingTypesException rejection() {
        return new MissingTypesException(
            missing.stream()
                .filter(expression -> Collections.disjoint(expression.typing(), parameters))
                .map(Missing::message)
                .toList()
        );
    }

    private record Missing(String message, Set<Integer> typing) {
    }
}
