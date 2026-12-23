package org.sqlcj.schema;

import java.util.Locale;

/**
 * The column of one modeled table one type override replaces the type of. Both
 * names are compared ignoring case, as sqlcj resolves every declared name.
 */
public record OverriddenColumn(String table, String column) implements OverrideTarget {

    public OverriddenColumn {
        table = table.toLowerCase(Locale.ROOT);
        column = column.toLowerCase(Locale.ROOT);
    }
}
