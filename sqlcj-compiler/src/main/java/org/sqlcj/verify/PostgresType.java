package org.sqlcj.verify;

import java.util.Set;

/**
 * One type as the comparison sees it, under the name PostgreSQL stores for it.
 *
 * @param name        the name of the type, or of the element type of an array,
 *                    such as {@code int8}
 * @param array       whether the type is an array of the named type
 * @param enumeration whether the named type is an enum
 */
record PostgresType(String name, boolean array, boolean enumeration) {

    /** The character types PostgreSQL mixes freely, and sqlcj reads alike. */
    private static final Set<String> CHARACTER_TYPES = Set.of("text", "varchar", "bpchar");

    /** Reports whether the two types are one type to the generated code. */
    boolean agreesWith(PostgresType other) {
        return equals(other)
            || array == other.array && isCharacter() && other.isCharacter();
    }

    private boolean isCharacter() {
        return !enumeration && CHARACTER_TYPES.contains(name);
    }

    @Override
    public String toString() {
        return array
            ? name + "[]"
            : name;
    }
}
