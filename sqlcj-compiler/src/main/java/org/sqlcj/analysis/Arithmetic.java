package org.sqlcj.analysis;

import org.sqlcj.schema.ColumnType;

import java.util.List;
import java.util.Set;

import static org.sqlcj.schema.ColumnType.BIGINT;
import static org.sqlcj.schema.ColumnType.DATE;
import static org.sqlcj.schema.ColumnType.DECIMAL;
import static org.sqlcj.schema.ColumnType.DOUBLE_PRECISION;
import static org.sqlcj.schema.ColumnType.INTEGER;
import static org.sqlcj.schema.ColumnType.INTERVAL;
import static org.sqlcj.schema.ColumnType.REAL;
import static org.sqlcj.schema.ColumnType.SMALLINT;
import static org.sqlcj.schema.ColumnType.TIME;
import static org.sqlcj.schema.ColumnType.TIMESTAMP;
import static org.sqlcj.schema.ColumnType.TIMESTAMP_WITH_TIME_ZONE;

/** The types PostgreSQL gives {@code +}, {@code -}, {@code *}, {@code /}, and {@code %}. */
final class Arithmetic {

    private static final Set<String> OPERATORS = Set.of("+", "-", "*", "/", "%");

    /** The exact numbers, from the narrowest type to the widest. */
    private static final List<ColumnType> EXACT = List.of(SMALLINT, INTEGER, BIGINT, DECIMAL);

    private static final Set<ColumnType> FLOATING = Set.of(REAL, DOUBLE_PRECISION);

    /** The types of one moment, from the narrowest to the widest. */
    private static final List<ColumnType> MOMENTS = List.of(DATE, TIMESTAMP, TIMESTAMP_WITH_TIME_ZONE);

    private Arithmetic() {
    }

    static boolean isOperator(String operator) {
        return OPERATORS.contains(operator);
    }

    /**
     * The type of one operation on two scalar values, and {@code null} where
     * PostgreSQL has no such operator. A {@code time} beside another type is
     * read as an {@code interval} where no operator takes it as it is.
     */
    static ColumnType result(String operator, ColumnType left, ColumnType right) {
        ColumnType exact = operatorResult(operator, left, right);

        if (exact != null || left == right) {
            return exact;
        }

        return left == TIME || right == TIME
            ? operatorResult(operator, left == TIME ? INTERVAL : left, right == TIME ? INTERVAL : right)
            : null;
    }

    private static ColumnType operatorResult(String operator, ColumnType left, ColumnType right) {
        if (isNumber(left) && isNumber(right)) {
            return number(operator, left, right);
        }

        return switch (operator) {
            case "+" -> {
                ColumnType sum = sum(left, right);

                yield sum == null ? sum(right, left) : sum;
            }
            case "-" -> difference(left, right);
            case "*" -> left == INTERVAL && isNumber(right) || isNumber(left) && right == INTERVAL
                ? INTERVAL
                : null;
            case "/" -> left == INTERVAL && isNumber(right) ? INTERVAL : null;
            default -> null;
        };
    }

    /**
     * Two exact numbers give the wider of their types. A floating number gives
     * {@code double precision}, except for two {@code real} values, and has no
     * remainder.
     */
    private static ColumnType number(String operator, ColumnType left, ColumnType right) {
        if (EXACT.contains(left) && EXACT.contains(right)) {
            return EXACT.get(Math.max(EXACT.indexOf(left), EXACT.indexOf(right)));
        }

        if (operator.equals("%")) {
            return null;
        }

        return left == REAL && right == REAL ? REAL : DOUBLE_PRECISION;
    }

    /** The sum of two values of which the left one is no number, in this order alone. */
    private static ColumnType sum(ColumnType left, ColumnType right) {
        if (right == INTERVAL) {
            return shifted(left);
        }

        return left == DATE && (right == SMALLINT || right == INTEGER) ? DATE : null;
    }

    private static ColumnType difference(ColumnType left, ColumnType right) {
        if (right == INTERVAL) {
            return shifted(left);
        }

        if (left == DATE && (right == DATE || right == SMALLINT || right == INTEGER)) {
            return right == DATE ? INTEGER : DATE;
        }

        return MOMENTS.contains(left) && MOMENTS.contains(right) || left == TIME && right == TIME
            ? INTERVAL
            : null;
    }

    /** The type of one value an interval is added to or subtracted from. */
    private static ColumnType shifted(ColumnType value) {
        if (value == DATE) {
            return TIMESTAMP;
        }

        return MOMENTS.contains(value) || value == TIME || value == INTERVAL ? value : null;
    }

    private static boolean isNumber(ColumnType type) {
        return EXACT.contains(type) || FLOATING.contains(type);
    }
}
