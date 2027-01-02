package org.sqlcj.analysis;

import org.sqlcj.schema.Schema;
import org.sqlcj.sql.ParsedSql;

/**
 * The inputs every analyzed {@code SELECT} of one statement shares: the
 * parsed source, the schema it resolves against, the placeholders its
 * clauses type, the wildcards its projections expand, the expressions whose
 * type is unknown, what the expressions inside a call state, and the
 * expressions whose placeholders PostgreSQL reads as different parameters.
 */
record Analysis(
    ParsedSql parsedSql,
    Schema schema,
    Placeholders placeholders,
    Wildcards wildcards,
    MissingTypes missingTypes,
    InferredFacts inferredFacts,
    RepeatedPlaceholders repeatedPlaceholders
) {

    /** The analysis of one statement, before any clause is analyzed. */
    Analysis(ParsedSql parsedSql, Schema schema, Placeholders placeholders) {
        this(parsedSql, schema, placeholders, new MissingTypes(null));
    }

    Analysis(ParsedSql parsedSql, Schema schema, Placeholders placeholders, MissingTypes missingTypes) {
        this(
            parsedSql, schema, placeholders, new Wildcards(), missingTypes, new InferredFacts(),
            new RepeatedPlaceholders()
        );
    }
}
