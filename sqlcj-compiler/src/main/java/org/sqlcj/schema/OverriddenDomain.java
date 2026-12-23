package org.sqlcj.schema;

import java.util.Locale;

/**
 * The domain one type override replaces, identified by its declared name
 * compared ignoring case, as sqlcj resolves every declared name. A domain
 * declared over it is another type and is not replaced with it.
 */
public record OverriddenDomain(String name) implements OverrideTarget {

    public OverriddenDomain {
        name = name.toLowerCase(Locale.ROOT);
    }
}
