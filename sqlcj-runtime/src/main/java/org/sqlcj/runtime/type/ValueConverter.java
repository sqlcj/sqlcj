package org.sqlcj.runtime.type;

/**
 * Converts between the Java type sqlcj maps a database value to and the type an
 * application reads and binds in its place, which a type override of the sqlcj
 * configuration names together with its converter.
 *
 * <p>{@code S} is the type the value has without the override: {@code String}
 * for {@code jsonb}, {@code UUID} for {@code uuid}, and the generated enum for
 * an enum type. For an array it is the element's type, because each element is
 * converted on its own.
 *
 * <p>Neither method receives {@code null}, because a SQL {@code NULL} is
 * {@code null} on both sides without a conversion, and neither may return it.
 *
 * <p>A generated repository creates one instance with the public no-argument
 * constructor of the class and shares it between threads, so an implementation
 * must be safe for concurrent use.
 *
 * @param <S> the type sqlcj maps the database value to
 * @param <T> the application's own type
 */
public interface ValueConverter<S, T> {

    /** Converts one value read from the database. */
    T fromDatabase(S value);

    /** Converts one argument to the value bound in its place. */
    S toDatabase(T value);
}
