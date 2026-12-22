package org.sqlcj.type;

/**
 * The application's own Java type one database type is read and bound as, in
 * place of the one {@link JavaTypeMapping} states.
 *
 * @param javaType  the qualified name of the application's type
 * @param converter the qualified name of the class that converts between that
 *                  type and the Java type the database type maps to
 */
public record TypeOverride(String javaType, String converter) {
}
