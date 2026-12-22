package org.sqlcj.runtime.type;

import org.jspecify.annotations.Nullable;
import org.sqlcj.runtime.JdbcQueryExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Converts the values generated code reads and binds through the
 * {@link ValueConverter} of a type override.
 *
 * <p>A SQL {@code NULL}, a {@code NULL} array, and a {@code NULL} array element
 * stay {@code null} without reaching the converter. Each conversion has one
 * method for a value the generated API declares non-null and one for a nullable
 * value, so that the result states the nullness of its argument.
 *
 * <p>A conversion whose converter returns {@code null} fails. A read fails while
 * its row is mapped, so {@link JdbcQueryExecutor} names the query and the
 * repository in the failure.
 */
public final class ConvertedValue {

    private ConvertedValue() {
    }

    /** Converts one value read from the database. */
    public static <S, T> T read(S value, ValueConverter<S, T> converter) {
        return requireConverted(converter.fromDatabase(value), converter, "fromDatabase");
    }

    /** Converts one value read from the database, which may be {@code null}. */
    public static <S, T> @Nullable T readNullable(
        @Nullable S value,
        ValueConverter<S, T> converter
    ) {
        return value == null
            ? null
            : read(value, converter);
    }

    /** Converts each element of one array read from the database. */
    public static <S, T> List<@Nullable T> readList(
        List<@Nullable S> values,
        ValueConverter<S, T> converter
    ) {
        return convert(values, value -> read(value, converter));
    }

    /**
     * Converts each element of one array read from the database, which may be
     * {@code null} itself.
     */
    public static <S, T> @Nullable List<@Nullable T> readNullableList(
        @Nullable List<@Nullable S> values,
        ValueConverter<S, T> converter
    ) {
        return values == null
            ? null
            : readList(values, converter);
    }

    /** Converts one argument to the value bound in its place. */
    public static <S, T> S write(T value, ValueConverter<S, T> converter) {
        return requireConverted(converter.toDatabase(value), converter, "toDatabase");
    }

    /**
     * Converts one argument, which may be {@code null}, to the value bound in
     * its place.
     */
    public static <S, T> @Nullable S writeNullable(
        @Nullable T value,
        ValueConverter<S, T> converter
    ) {
        return value == null
            ? null
            : write(value, converter);
    }

    /** Converts each element of one list argument. */
    public static <S, T> List<@Nullable S> writeList(
        List<@Nullable T> values,
        ValueConverter<S, T> converter
    ) {
        return convert(values, value -> write(value, converter));
    }

    /**
     * Converts each element of one list argument, which may be {@code null}
     * itself.
     */
    public static <S, T> @Nullable List<@Nullable S> writeNullableList(
        @Nullable List<@Nullable T> values,
        ValueConverter<S, T> converter
    ) {
        return values == null
            ? null
            : writeList(values, converter);
    }

    private static <A, B> List<@Nullable B> convert(
        List<@Nullable A> values,
        Function<A, B> conversion
    ) {
        List<@Nullable B> converted = new ArrayList<>(values.size());

        for (A value : values) {
            converted.add(
                value == null
                    ? null
                    : conversion.apply(value)
            );
        }

        return converted;
    }

    private static <V> V requireConverted(
        @Nullable V converted,
        ValueConverter<?, ?> converter,
        String method
    ) {
        if (converted == null) {
            throw new IllegalStateException(
                "%s.%s returned null; a converter must return a value"
                    .formatted(converter.getClass().getName(), method)
            );
        }

        return converted;
    }
}
