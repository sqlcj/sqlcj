package org.sqlcj.compiler;

import org.sqlcj.config.Config;
import org.sqlcj.config.ConfigurationException;
import org.sqlcj.config.OverrideConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.pgparser.nodes.TypeName;
import org.sqlcj.schema.OverriddenColumn;
import org.sqlcj.schema.OverriddenDomain;
import org.sqlcj.schema.OverriddenType;
import org.sqlcj.schema.OverrideTarget;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.parser.ColumnTypeMapping;
import org.sqlcj.schema.parser.SchemaNamespace;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.ScannedQuery;
import org.sqlcj.sql.SqlParseException;
import org.sqlcj.sql.SqlParser;
import org.sqlcj.sql.SqlTokens;
import org.sqlcj.type.TypeOverride;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves the configured type overrides of one run to the database types, the
 * domains, and the table columns they replace, and rejects each that names none,
 * with the configuration file and the path of its field.
 *
 * <p>A configured type is read as the type of a cast, by PostgreSQL's own
 * grammar and by the rules a query's cast resolves its type with, so every
 * spelling a cast accepts names the same type here. A configured column is read
 * by the same grammar as the column a query selects.
 */
final class TypeOverrideResolver {

    /** The start of the cast one configured type is read as the type of. */
    private static final String CAST = "SELECT CAST(NULL AS ";

    /** How many tokens {@link #CAST} writes before the type. */
    private static final int CAST_TOKENS = 5;

    /** The start of the query one configured column is read as the item of. */
    private static final String SELECT = "SELECT ";

    /** The rejection of a value that is no {@code table.column}. */
    private static final String NOT_A_COLUMN = "is not a column written as table.column";

    /** How many tokens a query that selects one {@code table.column} has. */
    private static final int COLUMN_QUERY_TOKENS = 4;

    private final ColumnTypeMapping columnTypeMapping = new ColumnTypeMapping();

    private final Path configFile;

    private final SqlParser sqlParser;

    /** The overrides of {@code java.overrides}, which every entry takes. */
    private final List<Configured> shared;

    /** The overrides of each entry alone, in configuration order. */
    private final List<List<Configured>> entries;

    /** The shared overrides whose target the schema of an entry has. */
    private final Set<Configured> known = new LinkedHashSet<>();

    TypeOverrideResolver(Config config, Path configFile, SqlParser sqlParser) {
        this.configFile = configFile.toAbsolutePath().normalize();
        this.sqlParser = sqlParser;
        this.shared = read(config.java().overrides(), "java.overrides");
        this.entries = new ArrayList<>(config.sql().size());

        for (int index = 0; index < config.sql().size(); index++) {
            SqlConfig entry = config.sql().get(index);

            entries.add(
                entry.java() == null
                    ? List.of()
                    : read(entry.java().overrides(), "sql[%d].java.overrides".formatted(index))
            );
        }
    }

    /**
     * The overrides in effect for one entry, by what each replaces. The entry's
     * own override of a target replaces the shared one.
     *
     * <p>An enum type, a domain, and a column belong to a schema, so the entry's
     * own override must name one its schema has, while a shared one is left out
     * where the schema has none; see {@link #requireKnown()}.
     */
    Map<OverrideTarget, TypeOverride> effective(int entry, Schema schema) {
        Map<OverrideTarget, Configured> resolved = resolve(shared, schema, true);

        resolved.putAll(resolve(entries.get(entry), schema, false));

        Map<OverrideTarget, TypeOverride> effective = new HashMap<>();

        resolved.forEach((target, configured) -> effective.put(target, configured.override()));

        return effective;
    }

    /**
     * Requires that the schema of at least one entry has the target of every
     * shared override, once the overrides of every entry were resolved.
     */
    void requireKnown() {
        for (Configured configured : shared) {
            if (!known.contains(configured)) {
                throw unknown(configured, "any entry's schema");
            }
        }
    }

    private Map<OverrideTarget, Configured> resolve(
        List<Configured> overrides,
        Schema schema,
        boolean isShared
    ) {
        SchemaNamespace namespace = new SchemaNamespace(schema.namespace());
        Map<OverrideTarget, Configured> resolved = new LinkedHashMap<>();

        for (Configured configured : overrides) {
            OverrideTarget target = configured.column() == null
                ? type(configured, schema, namespace)
                : column(configured.column(), schema);

            if (target == null) {
                if (isShared) {
                    continue;
                }

                throw unknown(configured, "the entry's schema");
            }

            known.add(configured);

            Configured previous = resolved.putIfAbsent(target, configured);

            if (previous != null) {
                throw invalid(
                    configured,
                    "names the same %s as '%s' value '%s'"
                        .formatted(
                            configured.column() == null ? "type" : "column",
                            previous.field(),
                            previous.value()
                        )
                );
            }
        }

        return resolved;
    }

    /**
     * The type or the domain one configured type names, and {@code null} for one
     * sqlcj does not map, a domain over such a type included. A domain is a type
     * of its own, so its override does not replace the type it is declared over.
     */
    private OverrideTarget type(Configured configured, Schema schema, SchemaNamespace namespace) {
        ColumnTypeMapping.MappedType type = columnTypeMapping.map(
            configured.spelling(),
            0,
            schema.enums(),
            schema.domains(),
            namespace
        );

        if (!type.mapped()) {
            return null;
        }

        if (type.domain() != null) {
            return new OverriddenDomain(type.domain());
        }

        if (ColumnTypeMapping.isSerial(type.typeName())) {
            throw invalid(configured, "is not a PostgreSQL type; name the integer type instead");
        }

        return new OverriddenType(type.type(), type.enumType(), type.blankPadded());
    }

    /** The given column where a modeled table has it, and {@code null} otherwise. */
    private OverrideTarget column(OverriddenColumn column, Schema schema) {
        boolean modeled = schema.tables()
            .stream()
            .flatMap(
                table -> table.columns()
                    .stream()
                    .map(declared -> new OverriddenColumn(table.name(), declared.name()))
            )
            .anyMatch(column::equals);

        return modeled ? column : null;
    }

    private List<Configured> read(List<OverrideConfig> overrides, String field) {
        List<Configured> read = new ArrayList<>(overrides.size());

        for (int index = 0; index < overrides.size(); index++) {
            OverrideConfig override = overrides.get(index);
            TypeOverride replacement = new TypeOverride(override.javaType(), override.converter());

            if (override.column() == null) {
                String typeField = "%s[%d].type".formatted(field, index);

                read.add(
                    new Configured(
                        typeField,
                        override.type(),
                        spelling(typeField, override.type()),
                        null,
                        replacement
                    )
                );

                continue;
            }

            List<String> columns = override.column();

            for (int item = 0; item < columns.size(); item++) {
                String columnField = columns.size() == 1
                    ? "%s[%d].column".formatted(field, index)
                    : "%s[%d].column[%d]".formatted(field, index, item);

                read.add(
                    new Configured(
                        columnField,
                        columns.get(item),
                        null,
                        columnReference(columnField, columns.get(item)),
                        replacement
                    )
                );
            }
        }

        return read;
    }

    /**
     * The table and the column one configured column names, which must be the
     * whole value. A selected column of two names is the whole query where the
     * query has no token beside them.
     */
    private OverriddenColumn columnReference(String field, String value) {
        ParsedSql parsed;

        try {
            parsed = sqlParser.parse(SELECT + value);
        } catch (SqlParseException e) {
            throw invalid(field, value, NOT_A_COLUMN);
        }

        if (
            parsed.scanned().tokens().size() != COLUMN_QUERY_TOKENS
                || !(parsed.statement() instanceof SelectStmt select)
                || select.targetList().size() != 1
                || !(select.targetList().get(0) instanceof ResTarget target)
                || !(target.val() instanceof ColumnRef reference)
                || reference.fields().size() != 2
                || !(reference.fields().get(0) instanceof StringValue table)
                || !(reference.fields().get(1) instanceof StringValue column)
        ) {
            throw invalid(field, value, NOT_A_COLUMN);
        }

        return new OverriddenColumn(table.sval(), column.sval());
    }

    /**
     * The spelling of one configured type, which must be the whole value and
     * state neither an array nor a type argument. The value ends in a line of
     * its own, so that a comment it ends in does not reach the cast's end.
     */
    private String spelling(String field, String value) {
        ParsedSql parsed;

        try {
            parsed = sqlParser.parse(CAST + value + "\n)");
        } catch (SqlParseException e) {
            throw invalid(field, value, "is not a PostgreSQL type");
        }

        if (
            !(parsed.statement() instanceof SelectStmt select)
                || !(select.targetList().get(0) instanceof ResTarget target)
                || !(target.val() instanceof TypeCast cast)
        ) {
            throw invalid(field, value, "is not a PostgreSQL type");
        }

        TypeName type = cast.typeName();
        ScannedQuery scanned = parsed.scanned();

        if (!type.arrayBounds().isEmpty()) {
            throw invalid(
                field,
                value,
                "is an array; override its element type, which applies to its arrays too"
            );
        }

        int[] span = SqlTokens.typeSpellingSpan(scanned, type);

        if (statesArgument(type, scanned, span)) {
            throw invalid(field, value, "states a type argument, which an override does not depend on");
        }

        if (span == null || span[0] != CAST_TOKENS || span[1] != scanned.tokens().size() - 2) {
            throw invalid(field, value, "is not a PostgreSQL type");
        }

        return SqlTokens.typeSpelling(scanned, type);
    }

    /**
     * Reports whether one type states an argument, such as a length, a
     * precision, or the fields of an {@code INTERVAL}. The grammar gives
     * {@code CHAR} a length the value does not write, which stands nowhere, and
     * reads the precision of a {@code FLOAT} into the type itself, so the
     * parentheses in the type's own tokens are the one place that states it.
     */
    private boolean statesArgument(TypeName type, ScannedQuery scanned, int[] span) {
        boolean written = type.typmods()
            .stream()
            .anyMatch(argument -> !(argument instanceof A_Const constant) || constant.location() >= 0);

        return written
            || span != null && scanned.tokens().subList(span[0], span[1] + 1).contains("(");
    }

    private ConfigurationException unknown(Configured configured, String schema) {
        return invalid(
            configured,
            configured.column() == null
                ? "is neither a type sqlcj maps nor an enum type or a domain over a mapped type of " + schema
                : "is not a column of a table of " + schema
        );
    }

    private ConfigurationException invalid(Configured configured, String detail) {
        return invalid(configured.field(), configured.value(), detail);
    }

    private ConfigurationException invalid(String field, String value, String detail) {
        return new ConfigurationException(
            "Invalid configuration in %s: '%s' value '%s' %s"
                .formatted(configFile, field, value, detail)
        );
    }

    /**
     * One configured override of one type or of one column.
     *
     * @param field    the path of its {@code type} or {@code column} value in the
     *                 configuration
     * @param value    the type or the column as the configuration writes it
     * @param spelling the type as the cast it was read from spells it, and
     *                 {@code null} for a column
     * @param column   the column, and {@code null} for a type
     */
    private record Configured(
        String field,
        String value,
        String spelling,
        OverriddenColumn column,
        TypeOverride override
    ) {
    }
}
