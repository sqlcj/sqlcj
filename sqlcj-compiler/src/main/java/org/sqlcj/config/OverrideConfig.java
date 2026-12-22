package org.sqlcj.config;

/**
 * One configured type override.
 *
 * @param type the PostgreSQL type to override, as a cast spells it: a built-in
 *     type, or an enum type the schema declares
 * @param javaType the qualified name of the application's own type its values
 *     are read and bound as
 * @param converter the qualified name of the class that converts between
 *     {@code javaType} and the Java type sqlcj maps the PostgreSQL type to
 */
public record OverrideConfig(String type, String javaType, String converter) {
}
