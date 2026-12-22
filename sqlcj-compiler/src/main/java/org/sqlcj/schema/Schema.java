package org.sqlcj.schema;

import org.sqlcj.type.TypeOverride;

import java.util.List;
import java.util.Map;

/**
 * One query group's schema model: the tables, enum types, domains, and views of
 * the one PostgreSQL namespace the group models.
 *
 * @param namespace the one modeled PostgreSQL schema, as the configuration
 *     names it, which is {@link #PUBLIC_NAMESPACE} when it names none
 * @param overrides the type overrides in effect for the group, by the type each
 *     of them replaces
 */
public record Schema(
    List<Table> tables,
    List<EnumType> enums,
    List<DomainType> domains,
    List<View> views,
    String namespace,
    Map<OverriddenType, TypeOverride> overrides
) {

    /** The namespace a query group models when its configuration names none. */
    public static final String PUBLIC_NAMESPACE = "public";

    public Schema {
        tables = List.copyOf(tables);
        enums = List.copyOf(enums);
        domains = List.copyOf(domains);
        views = List.copyOf(views);
        overrides = Map.copyOf(overrides);
    }

    /** A schema no type override applies to. */
    public Schema(
        List<Table> tables,
        List<EnumType> enums,
        List<DomainType> domains,
        List<View> views,
        String namespace
    ) {
        this(tables, enums, domains, views, namespace, Map.of());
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

    /** The same schema with the given type overrides in effect. */
    public Schema withOverrides(Map<OverriddenType, TypeOverride> effective) {
        return new Schema(tables, enums, domains, views, namespace, effective);
    }

    /**
     * The override of one value's type, which is its element type for an array,
     * and {@code null} when none applies.
     */
    public TypeOverride override(ColumnType type, String enumType, boolean blankPadded) {
        return overrides.get(new OverriddenType(type, enumType, blankPadded));
    }
}
