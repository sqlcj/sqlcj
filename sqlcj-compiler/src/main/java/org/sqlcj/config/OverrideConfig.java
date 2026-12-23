package org.sqlcj.config;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.util.List;

/**
 * One configured type override, which names either a type or columns.
 *
 * @param type the PostgreSQL type to override, as a cast spells it: a built-in
 *     type, or an enum type or a domain the schema declares; {@code null} when
 *     the override names columns
 * @param column the table columns to override, each written as
 *     {@code table.column}, and {@code null} when the override names a type
 * @param javaType the qualified name of the application's own type its values
 *     are read and bound as
 * @param converter the qualified name of the class that converts between
 *     {@code javaType} and the Java type sqlcj maps the PostgreSQL type to
 */
public record OverrideConfig(
    String type,
    @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY) List<String> column,
    String javaType,
    String converter
) {

    /** An override of one type. */
    public OverrideConfig(String type, String javaType, String converter) {
        this(type, null, javaType, converter);
    }
}
