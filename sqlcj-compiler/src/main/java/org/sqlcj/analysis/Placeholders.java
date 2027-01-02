package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.ColumnTypeMapping;
import org.sqlcj.schema.parser.SchemaNamespace;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.SqlTokens;
import org.sqlcj.type.TypeOverride;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The compiled placeholders of one query and the parameter occurrences its
 * clauses typed, each recorded against where the placeholder PostgreSQL read
 * stands. The textual order of the occurrences is the order the parser reported
 * them in, not the order the clauses were analyzed in.
 *
 * <p>PostgreSQL's nodes are records compared by value, so an occurrence is
 * identified by its own location rather than by the node's equality: two
 * occurrences of one placeholder name are told apart because the query writes
 * them in two places.
 */
final class Placeholders {

    /** The compiled placeholder names in logical parameter order. */
    private final List<String> names;

    /** The schema whose declared enum types a cast may name. */
    private final Schema schema;

    /** Resolves the type a cast states. */
    private final ColumnTypeMapping columnTypeMapping;

    /** The source a cast's declared type spelling is read from. */
    private final ScannedQuery scanned;

    /** The occurrences a clause typed, by where their placeholder stands. */
    private final Map<Integer, QueryParameter> typedOccurrences = new LinkedHashMap<>();

    /**
     * The occurrences a {@code HAVING} comparison typed from the aggregate it
     * compares, by where their placeholder stands, which are read only where no
     * other clause, no cast, and no catalogue argument position states a type
     * for their parameter.
     */
    private final Map<Integer, QueryParameter> deferredOccurrences = new LinkedHashMap<>();

    /**
     * The occurrences a {@code = ANY} or {@code <> ALL} comparison typed from
     * the array column it compares, by where their placeholder stands, which are
     * read only where no other clause, no cast, no catalogue argument position,
     * and no {@code HAVING} comparison states a type for their parameter. They
     * are kept apart from the {@code HAVING} occurrences, because the two rules
     * are read in that order.
     */
    private final Map<Integer, QueryParameter> arrayElementOccurrences = new LinkedHashMap<>();

    /**
     * Where each placeholder stands that is itself the value a write assigns to
     * a column, which PostgreSQL converts to the column's type more freely than
     * the operand of a comparison.
     */
    private final Set<Integer> assignedValues = new HashSet<>();

    /** The expressions each placeholder is compared with, by where it stands. */
    private final Map<Integer, List<ComparedOperand>> comparedOperands = new LinkedHashMap<>();

    Placeholders(
        List<String> names,
        Schema schema,
        ColumnTypeMapping columnTypeMapping,
        ScannedQuery scanned
    ) {
        this.names = names;
        this.schema = schema;
        this.columnTypeMapping = columnTypeMapping;
        this.scanned = scanned;
    }

    /**
     * Reports the placeholder a node is, and {@code null} when the node is
     * absent or binds none.
     *
     * <p>The compiled name of a parameter group placeholder is its group and its
     * field separated by a {@code .}, so the parameter it binds is named after
     * the field and carries the group. A query that writes {@code $N}
     * placeholders compiles no name at all, so every placeholder of one is
     * indexed.
     */
    Placeholder of(Node expression) {
        if (!(expression instanceof ParamRef parameter)) {
            return null;
        }

        int index = parameter.number();

        if (names.isEmpty() || index < 1 || index > names.size()) {
            return new Placeholder(parameter, index, null, null);
        }

        String name = names.get(index - 1);
        int separator = name.indexOf(QueryAnalyzer.GROUP_SEPARATOR);

        return separator < 0
            ? new Placeholder(parameter, index, name, null)
            : new Placeholder(
                parameter,
                index,
                name.substring(separator + QueryAnalyzer.GROUP_SEPARATOR.length()),
                name.substring(0, separator)
            );
    }

    /**
     * Reports the placeholder a cast types, which is the placeholder the cast
     * states as its direct operand, and {@code null} when the node is not such a
     * cast.
     *
     * <p>The cast states the parameter's type, so a type the schema's column
     * type mapping does not map is rejected here, where the placeholder it would
     * have typed is known.
     */
    CastPlaceholder ofCast(Node expression) {
        if (!(expression instanceof TypeCast cast)) {
            return null;
        }

        Placeholder placeholder = of(cast.arg());

        if (placeholder == null) {
            return null;
        }

        ColumnTypeMapping.MappedType type = castType(cast);

        if (!type.mapped()) {
            throw new UnsupportedOperationException(
                "Placeholder %s has unsupported cast type %s"
                    .formatted(placeholder.spelled(), type.unsupportedType())
            );
        }

        return new CastPlaceholder(placeholder, type);
    }

    /**
     * The type one cast declares, read from the declared type's own spelling and
     * its array dimensions by the rules a schema column's declared type is read
     * by, so the same spelling resolves the same way wherever it is written.
     */
    ColumnTypeMapping.MappedType castType(TypeCast cast) {
        return columnTypeMapping.map(
            SqlTokens.typeSpelling(scanned, cast.typeName()),
            cast.typeName().arrayBounds().size(),
            schema.enums(),
            schema.domains(),
            new SchemaNamespace(schema.namespace())
        );
    }

    /** The override of one column's value; see {@link Schema#override(Column)}. */
    TypeOverride override(Column column) {
        return schema.override(column);
    }

    /**
     * The override of the value one cast states, which is its domain's where the
     * cast names an overridden one and its type's otherwise.
     */
    TypeOverride override(ColumnTypeMapping.MappedType type) {
        TypeOverride domain = domainOverride(type);

        return domain == null
            ? override(type.type(), type.enumType(), type.blankPadded())
            : domain;
    }

    /**
     * The override of the domain one cast names, and {@code null} where it names
     * none or the domain has none.
     */
    TypeOverride domainOverride(ColumnTypeMapping.MappedType type) {
        return schema.domainOverride(type.domain());
    }

    /**
     * The type override of one parameter's type, which is its element type for
     * an array, and {@code null} when none applies.
     */
    TypeOverride override(ColumnType type, String enumType, boolean blankPadded) {
        return schema.override(type, enumType, blankPadded);
    }

    /**
     * Records the parameter occurrence a clause of the query typed for one
     * placeholder. Each placeholder occurrence stands in one clause, so typing
     * one twice is a defect of this analyzer.
     */
    void record(Placeholder placeholder, QueryParameter occurrence) {
        if (typedOccurrences.put(placeholder.location(), occurrence) != null) {
            throw new IllegalStateException(
                "Placeholder %s was typed twice.".formatted(placeholder.spelled())
            );
        }
    }

    /** Records that a write assigns one placeholder to a column. */
    void recordAssigned(Placeholder placeholder) {
        assignedValues.add(placeholder.location());
    }

    /** Reports whether a write assigns one placeholder to a column. */
    boolean isAssigned(ParamRef placeholder) {
        return assignedValues.contains(placeholder.location());
    }

    /**
     * Records an expression one placeholder is compared with. The value an
     * {@code IN} list or a {@code BETWEEN} tests is compared with several.
     */
    void recordCompared(ParamRef placeholder, ComparedOperand operand) {
        comparedOperands
            .computeIfAbsent(placeholder.location(), location -> new ArrayList<>())
            .add(operand);
    }

    /** The expressions one placeholder is compared with. */
    List<ComparedOperand> compared(ParamRef placeholder) {
        return comparedOperands.getOrDefault(placeholder.location(), List.of());
    }

    /**
     * Records the parameter occurrence one {@code HAVING} comparison typed from
     * the aggregate it compares, which types its parameter only where no other
     * clause and no cast states a type for it. Each placeholder occurrence
     * stands in one comparison, so typing one twice is a defect of this
     * analyzer.
     */
    void recordDeferred(Placeholder placeholder, QueryParameter occurrence) {
        if (deferredOccurrences.put(placeholder.location(), occurrence) != null) {
            throw new IllegalStateException(
                "Placeholder %s was typed twice in HAVING.".formatted(placeholder.spelled())
            );
        }
    }

    /**
     * Records the parameter occurrence one {@code = ANY} or {@code <> ALL}
     * comparison typed from the array column it compares, which types its
     * parameter only where no other clause, no cast, no catalogue argument
     * position, and no {@code HAVING} comparison states a type for it. Each
     * placeholder occurrence stands in one comparison, so typing one twice is a
     * defect of this analyzer.
     */
    void recordArrayElement(Placeholder placeholder, QueryParameter occurrence) {
        if (arrayElementOccurrences.put(placeholder.location(), occurrence) != null) {
            throw new IllegalStateException(
                "Placeholder %s was typed twice against an array column."
                    .formatted(placeholder.spelled())
            );
        }
    }

    /**
     * Takes the occurrence a clause typed for one placeholder, and {@code null}
     * when no clause typed it.
     */
    QueryParameter typed(ParamRef placeholder) {
        return typedOccurrences.remove(placeholder.location());
    }

    /** Reports whether any clause typed one placeholder so far. */
    boolean isTyped(ParamRef placeholder) {
        int location = placeholder.location();

        return typedOccurrences.containsKey(location)
            || deferredOccurrences.containsKey(location)
            || arrayElementOccurrences.containsKey(location);
    }

    /**
     * The occurrence a {@code HAVING} comparison typed for one placeholder, and
     * {@code null} when none did. A deferred occurrence is read where no clause
     * and no cast typed the parameter, so one the parameter does not need is
     * left unread.
     */
    QueryParameter deferred(ParamRef placeholder) {
        return deferredOccurrences.get(placeholder.location());
    }

    /**
     * The occurrence a {@code = ANY} or {@code <> ALL} comparison typed for one
     * placeholder from the array column it compares, and {@code null} when none
     * did. Such an occurrence is read last of all, so one the parameter does not
     * need is left unread.
     */
    QueryParameter arrayElement(ParamRef placeholder) {
        return arrayElementOccurrences.get(placeholder.location());
    }

    /**
     * Requires that every occurrence a clause typed was one of the placeholder
     * occurrences the parser reported, so that no analyzed parameter is left out
     * of the binding order.
     */
    void requireReportedOccurrences() {
        if (!typedOccurrences.isEmpty()) {
            throw new IllegalStateException(
                "A typed placeholder is not a reported placeholder occurrence."
            );
        }
    }
}
