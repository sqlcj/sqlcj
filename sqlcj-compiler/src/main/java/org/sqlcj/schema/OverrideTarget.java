package org.sqlcj.schema;

/**
 * What one type override replaces the Java type of: a database type, a domain,
 * or one table column.
 */
public sealed interface OverrideTarget permits OverriddenType, OverriddenDomain, OverriddenColumn {
}
