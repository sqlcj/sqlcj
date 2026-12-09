package org.sqlcj.type;

import org.sqlcj.schema.ColumnType;

/**
 * The Java type each mapped column type is read and bound as, which is the Java
 * representation of the model's types. It is read wherever a column type's Java
 * type decides something: the generator writes it, and the parameter group rule
 * compares two occurrences by it.
 */
public final class JavaTypeMapping {

    /**
     * The fully qualified Java type one mapped column type is read and bound
     * as, which the file naming it resolves to the name it writes. A
     * {@code BYTEA} is a primitive array, which belongs to no package.
     */
    public String qualifiedName(ColumnType type) {
        return switch (type) {
            case INTEGER -> "java.lang.Integer";
            case BIGINT -> "java.lang.Long";
            case SMALLINT -> "java.lang.Short";
            case BOOLEAN -> "java.lang.Boolean";
            case VARCHAR, TEXT, JSON, JSONB, CITEXT, INET, CIDR, MACADDR, MACADDR8 -> "java.lang.String";
            case DATE -> "java.time.LocalDate";
            case TIME -> "java.time.LocalTime";
            case TIMESTAMP -> "java.time.LocalDateTime";
            case TIMESTAMP_WITH_TIME_ZONE -> "java.time.OffsetDateTime";
            case DECIMAL -> "java.math.BigDecimal";
            case REAL -> "java.lang.Float";
            case DOUBLE_PRECISION -> "java.lang.Double";
            case UUID -> "java.util.UUID";
            case BYTEA -> "byte[]";
            case INTERVAL -> "org.sqlcj.runtime.type.SqlInterval";
            case ENUM -> throw new IllegalArgumentException(
                "An enum column has no mapped Java type; its generated enum type is named by the generator"
            );
        };
    }
}
