package org.sqlcj.verify;

import java.util.List;

/**
 * What PostgreSQL answers when it prepares one statement.
 *
 * @param columns    the type of each result column, in order
 * @param parameters the type of each {@code ?}, in order
 * @param rejection  PostgreSQL's reason for rejecting the statement, and
 *                   {@code null} when it accepts it
 */
record StatementDescription(
    List<PostgresType> columns,
    List<PostgresType> parameters,
    String rejection
) {

    static StatementDescription rejected(String reason) {
        return new StatementDescription(List.of(), List.of(), reason);
    }
}
