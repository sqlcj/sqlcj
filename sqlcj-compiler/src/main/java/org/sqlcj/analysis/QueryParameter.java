package org.sqlcj.analysis;

import org.sqlcj.schema.ColumnType;
import org.sqlcj.type.TypeOverride;

/**
 * One analyzed parameter occurrence.
 *
 * @param name     the name this parameter carries, which is the field name of a
 *                 parameter group placeholder, the name of a plain named
 *                 placeholder, and the column or clause name of a {@code $N}
 *                 placeholder
 * @param group    the parameter group the placeholder names, as the query
 *                 spells it, and {@code null} for a plain or {@code $N}
 *                 placeholder
 * @param enumType the schema's declared name of the parameter's enum type when
 *                 {@code type} is {@link ColumnType#ENUM}, and {@code null}
 *                 otherwise
 * @param array    whether the parameter is a one-dimensional array of
 *                 {@code type}, whose Java type is a list of the element's Java
 *                 type
 * @param blankPadded whether the parameter's column is declared with the
 *                    blank-padded {@code CHAR} or {@code CHARACTER} spelling of
 *                    {@link ColumnType#VARCHAR}, which PostgreSQL names
 *                    {@code bpchar}
 * @param nullable    whether the query gives a {@code null} bound at this
 *                    occurrence a meaning, which a null test of the occurrence
 *                    and a nullable column the occurrence is written into both
 *                    do, and every other position does not
 * @param override    the type override of the parameter's type, or of its
 *                    element type for an array, and {@code null} when none
 *                    applies
 * @param rowCount    whether an uncast {@code LIMIT} or {@code OFFSET} value
 *                    binds this parameter, which PostgreSQL reads as a
 *                    {@code bigint} while sqlcj types it {@code INTEGER}
 */
public record QueryParameter(
    int index,
    String name,
    ColumnType type,
    String enumType,
    boolean array,
    boolean blankPadded,
    boolean nullable,
    String group,
    TypeOverride override,
    boolean rowCount
) {

    /** A parameter that counts no rows of a {@code LIMIT} or {@code OFFSET}. */
    public QueryParameter(
        int index,
        String name,
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded,
        boolean nullable,
        String group,
        TypeOverride override
    ) {
        this(index, name, type, enumType, array, blankPadded, nullable, group, override, false);
    }

    /** A parameter no type override applies to. */
    public QueryParameter(
        int index,
        String name,
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded,
        boolean nullable,
        String group
    ) {
        this(index, name, type, enumType, array, blankPadded, nullable, group, null);
    }

    /** A parameter of a type whose Java type is decided by {@code type} alone. */
    public QueryParameter(int index, String name, ColumnType type) {
        this(index, name, type, null);
    }

    /** A scalar parameter, which may be of an enum type. */
    public QueryParameter(int index, String name, ColumnType type, String enumType) {
        this(index, name, type, enumType, false);
    }

    /** A parameter whose declared spelling is not blank padded. */
    public QueryParameter(
        int index,
        String name,
        ColumnType type,
        String enumType,
        boolean array
    ) {
        this(index, name, type, enumType, array, false);
    }

    /** A parameter a {@code null} argument has no meaning for. */
    public QueryParameter(
        int index,
        String name,
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded
    ) {
        this(index, name, type, enumType, array, blankPadded, false);
    }

    /** A parameter of no parameter group. */
    public QueryParameter(
        int index,
        String name,
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded,
        boolean nullable
    ) {
        this(index, name, type, enumType, array, blankPadded, nullable, null);
    }

    /**
     * The PostgreSQL name of this parameter's type, which is the name of its
     * element type for an array. It is the name PostgreSQL gives the type the
     * runtime binds the parameter as, a blank-padded character type's own
     * {@code bpchar} included, and an enum type's declared name.
     */
    public String scalarTypeName() {
        if (blankPadded && type == ColumnType.VARCHAR) {
            return "bpchar";
        }

        return scalarTypeName(type, enumType);
    }

    /**
     * The PostgreSQL name of one type, and an enum type's declared name, which
     * a parameter and a result column share.
     */
    static String scalarTypeName(ColumnType type, String enumType) {
        return switch (type) {
            case INTEGER -> "int4";
            case BIGINT -> "int8";
            case SMALLINT -> "int2";
            case BOOLEAN -> "bool";
            case VARCHAR -> "varchar";
            case TEXT -> "text";
            case DATE -> "date";
            case TIME -> "time";
            case TIMESTAMP -> "timestamp";
            case TIMESTAMP_WITH_TIME_ZONE -> "timestamptz";
            case DECIMAL -> "numeric";
            case REAL -> "float4";
            case DOUBLE_PRECISION -> "float8";
            case UUID -> "uuid";
            case BYTEA -> "bytea";
            case JSON -> "json";
            case JSONB -> "jsonb";
            case CITEXT -> "citext";
            case INET -> "inet";
            case CIDR -> "cidr";
            case MACADDR -> "macaddr";
            case MACADDR8 -> "macaddr8";
            case INTERVAL -> "interval";
            case ENUM -> enumType;
        };
    }

    /** The same parameter, bound as the database type of another occurrence. */
    QueryParameter asTypeOf(QueryParameter occurrence) {
        return new QueryParameter(
            index,
            name,
            occurrence.type,
            occurrence.enumType,
            occurrence.array,
            occurrence.blankPadded,
            nullable,
            group,
            override,
            rowCount
        );
    }

    /** The same parameter, nullable. */
    public QueryParameter asNullable() {
        return nullable
            ? this
            : new QueryParameter(index, name, type, enumType, array, blankPadded, true, group, override, rowCount);
    }

    /** The same parameter, bound by a {@code LIMIT} or an {@code OFFSET}. */
    QueryParameter asRowCount() {
        return rowCount
            ? this
            : new QueryParameter(index, name, type, enumType, array, blankPadded, nullable, group, override, true);
    }
}
