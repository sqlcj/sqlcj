package org.sqlcj.schema;

import java.util.Locale;

/**
 * The database type one type override replaces, which is the element's type for
 * an array.
 *
 * <p>An enum type is identified by its declared name compared ignoring case, as
 * sqlcj resolves every declared name. The blank-padded character type is a type
 * of its own beside {@code varchar}, which {@link ColumnType} does not tell
 * apart.
 *
 * @param enumType    the declared name of the enum type when {@code type} is
 *                    {@link ColumnType#ENUM}, and {@code null} otherwise
 * @param blankPadded whether the type is PostgreSQL's {@code bpchar}
 */
public record OverriddenType(ColumnType type, String enumType, boolean blankPadded) implements OverrideTarget {

    public OverriddenType {
        enumType = enumType == null ? null : enumType.toLowerCase(Locale.ROOT);
    }
}
