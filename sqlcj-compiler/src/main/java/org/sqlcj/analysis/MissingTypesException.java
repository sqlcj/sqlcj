package org.sqlcj.analysis;

import java.util.List;

/**
 * Signals that the types of one or more expressions of a query are unknown, so
 * each of them needs a cast. It carries one message for each expression.
 */
public final class MissingTypesException extends UnsupportedOperationException {

    private final List<String> messages;

    MissingTypesException(List<String> messages) {
        super(String.join(System.lineSeparator(), messages));

        this.messages = List.copyOf(messages);
    }

    /** One message for each expression, in the order they were found. */
    public List<String> messages() {
        return messages;
    }
}
