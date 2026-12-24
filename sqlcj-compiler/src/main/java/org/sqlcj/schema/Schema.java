package org.sqlcj.schema;

import org.sqlcj.type.TypeOverride;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One query group's schema model: the tables, enum types, domains, and views of
 * the one PostgreSQL namespace the group models.
 *
 * @param namespace the one modeled PostgreSQL schema, as the configuration
 *     names it, which is {@link #PUBLIC_NAMESPACE} when it names none
 * @param overrides the type overrides in effect for the group, by what each of
 *     them replaces; {@link #withOverrides(Map)} records them
 * @param unmodeledRelations the names, as PostgreSQL stores them, of relations
 *     the schema source creates whose columns are not modeled: a sequence, a
 *     {@code SELECT INTO} table, a renamed view, and a view with a renamed
 *     column
 * @param functions the names, as PostgreSQL stores them, of the functions the
 *     schema source creates or renames
 */
public record Schema(
    List<Table> tables,
    List<EnumType> enums,
    List<DomainType> domains,
    List<View> views,
    String namespace,
    Map<OverrideTarget, TypeOverride> overrides,
    Set<String> unmodeledRelations,
    Set<String> functions
) {

    /** The namespace a query group models when its configuration names none. */
    public static final String PUBLIC_NAMESPACE = "public";

    public Schema {
        tables = List.copyOf(tables);
        enums = List.copyOf(enums);
        domains = List.copyOf(domains);
        views = List.copyOf(views);
        overrides = Map.copyOf(overrides);
        unmodeledRelations = Set.copyOf(unmodeledRelations);
        functions = Set.copyOf(functions);
    }

    /** A schema no type override applies to. */
    public Schema(
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        String namespace
    ) {
        this(tables, enums, domains, views, namespace, Map.of(), Set.of(), Set.of());
    }

    /** An empty schema of one modeled namespace. */
    public Schema(String namespace) {
        this(List.of(), List.of(), List.of(), List.of(), namespace);
    }

    /** A schema that declares no enum type, no domain, and no view. */
    public Schema(List<Table> tables) {
        this(tables, List.of());
    }

    /** A schema that declares no domain and no view. */
    public Schema(List<Table> tables, List<EnumType> enums) {
        this(tables, enums, List.of());
    }

    /** A schema that records no view. */
    public Schema(List<Table> tables, List<EnumType> enums, List<DomainType> domains) {
        this(tables, enums, domains, List.of());
    }

    /** A schema of the default namespace, which is {@code public}. */
    public Schema(
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views
    ) {
        this(tables, enums, domains, views, PUBLIC_NAMESPACE);
    }

    /**
     * The same schema with the given overrides in effect, where each column of
     * its tables carries the override of the column itself, or else of its
     * domain. The schema recorded with a view is left as it is, because it holds
     * the views before it in turn; whoever reads a view applies them to it.
     */
    public Schema withOverrides(Map<OverrideTarget, TypeOverride> effective) {
        List<Table> overridden = tables.stream()
            .map(
                table -> new Table(
                    table.name(),
                    table.columns().stream()
                        .map(column -> column.withOverride(ownOverride(table, column, effective)))
                        .toList(),
                    table.constraints(),
                    table.partitionOf(),
                    table.sqlName()
                )
            )
            .toList();

        return new Schema(
            overridden,
            enums,
            domains,
            views,
            namespace,
            effective,
            unmodeledRelations,
            functions
        );
    }

    private static TypeOverride ownOverride(
        Table table,
        Column column,
        Map<OverrideTarget, TypeOverride> effective
    ) {
        TypeOverride override = effective.get(new OverriddenColumn(table.name(), column.name()));

        return override == null && column.domain() != null
            ? effective.get(new OverriddenDomain(column.domain()))
            : override;
    }

    /**
     * The override of one column's value, which is the column's own where it has
     * one and its type's otherwise, and {@code null} when none applies.
     */
    public TypeOverride override(Column column) {
        return column.override() == null
            ? override(column.type(), column.enumType(), column.blankPadded())
            : column.override();
    }

    /**
     * The override of its own a column resolved from two columns has, which is
     * the one both of their values have, and {@code null} where they have
     * different ones or neither column has one of its own, which leaves the
     * resolved column the override of its type.
     */
    public TypeOverride commonOverride(Column left, Column right) {
        boolean own = left.override() != null || right.override() != null;

        return own && Objects.equals(override(left), override(right))
            ? override(left)
            : null;
    }

    /** The override of one domain, and {@code null} for none or for no domain. */
    public TypeOverride domainOverride(String domain) {
        return domain == null
            ? null
            : overrides.get(new OverriddenDomain(domain));
    }

    /**
     * The override of one value's type, which is its element type for an array,
     * and {@code null} when none applies.
     */
    public TypeOverride override(ColumnType type, String enumType, boolean blankPadded) {
        return overrides.get(new OverriddenType(type, enumType, blankPadded));
    }
}
