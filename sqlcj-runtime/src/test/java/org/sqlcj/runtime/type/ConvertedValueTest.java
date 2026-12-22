package org.sqlcj.runtime.type;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the conversion of read and bound values through a
 * {@link ValueConverter}, which never sees a {@code null} value or element and
 * must return a value.
 */
class ConvertedValueTest {

    private final ValueConverter<String, Integer> converter = new NumberConverter();

    private final ValueConverter<String, Integer> broken = new NullConverter();

    @Test
    void shouldConvertAScalarInBothDirections() {
        assertEquals(7, ConvertedValue.read("7", converter));
        assertEquals(7, ConvertedValue.readNullable("7", converter));
        assertEquals("7", ConvertedValue.write(7, converter));
        assertEquals("7", ConvertedValue.writeNullable(7, converter));
    }

    @Test
    void shouldConvertEachElementAndKeepANullOne() {
        List<Integer> numbers = Arrays.asList(1, null, 2);
        List<String> texts = Arrays.asList("1", null, "2");

        assertEquals(numbers, ConvertedValue.readList(texts, converter));
        assertEquals(numbers, ConvertedValue.readNullableList(texts, converter));
        assertEquals(texts, ConvertedValue.writeList(numbers, converter));
        assertEquals(texts, ConvertedValue.writeNullableList(numbers, converter));
    }

    @Test
    void shouldKeepNullWithoutReachingTheConverter() {
        assertNull(ConvertedValue.readNullable(null, broken));
        assertNull(ConvertedValue.readNullableList(null, broken));
        assertNull(ConvertedValue.writeNullable(null, broken));
        assertNull(ConvertedValue.writeNullableList(null, broken));
    }

    @Test
    void shouldFailWhenTheConverterReturnsNull() {
        List<Executable> reads = List.of(
            () -> ConvertedValue.read("7", broken),
            () -> ConvertedValue.readNullable("7", broken),
            () -> ConvertedValue.readList(List.of("7"), broken)
        );
        List<Executable> writes = List.of(
            () -> ConvertedValue.write(7, broken),
            () -> ConvertedValue.writeNullable(7, broken),
            () -> ConvertedValue.writeList(List.of(7), broken)
        );

        reads.forEach(read -> assertNullRejected("fromDatabase", read));
        writes.forEach(write -> assertNullRejected("toDatabase", write));
    }

    private void assertNullRejected(String method, Executable conversion) {
        assertEquals(
            "%s.%s returned null; a converter must return a value"
                .formatted(NullConverter.class.getName(), method),
            assertThrows(IllegalStateException.class, conversion).getMessage()
        );
    }

    private static final class NumberConverter implements ValueConverter<String, Integer> {

        @Override
        public Integer fromDatabase(String value) {
            return Integer.valueOf(value);
        }

        @Override
        public String toDatabase(Integer value) {
            return value.toString();
        }
    }

    private static final class NullConverter implements ValueConverter<String, Integer> {

        @Override
        public Integer fromDatabase(String value) {
            return null;
        }

        @Override
        public String toDatabase(Integer value) {
            return null;
        }
    }
}
