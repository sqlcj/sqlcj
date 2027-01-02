package org.sqlcj.schema;

import org.sqlcj.type.TypeOverride;

/**
 * One column of a schema table. A column whose declared SQL type sqlcj maps
 * carries that {@link ColumnType}; a column of any other type is recorded with
 * its declared type text in {@code unsupportedType} instead, so the schema loads
 * and only a query that uses the column fails. Exactly one of {@code type} and
 * {@code unsupportedType} is non-null.
 *
 * <p>A column of a declared enum type carries {@link ColumnType#ENUM} and the
 * schema's declared name of that type in {@code enumType}, which is the only
 * column kind whose Java type is not decided by {@code type} alone.
 *
 * <p>A column declared as a one-dimensional array of a mapped element type
 * carries that element's {@link ColumnType} with {@code array} set, and its
 * Java type is a list of the element's Java type.
 *
 * <p>A column declared with the blank-padded {@code CHAR} or {@code CHARACTER}
 * spelling carries {@link ColumnType#VARCHAR} with {@code blankPadded} set,
 * which keeps PostgreSQL's own name of the type, {@code bpchar}, knowable where
 * that name is bound. The spelling does not change the column's Java type.
 *
 * <p>{@code sqlName} is the name PostgreSQL stores for the column, which is the
 * written name folded as PostgreSQL folds an identifier. It is the name an
 * executed statement writes to read this column, while {@code name} is the name
 * every generated Java name is derived from. A column declared with an
 * undelimited name carries both, because the two differ only where the written
 * name is delimited or holds a letter PostgreSQL folds.
 *
 * <p>{@code domain} is the schema's declared name of the domain the column is
 * declared with, whose base type the other components state, and {@code null}
 * for a column of any other type.
 *
 * <p>{@code override} is the type override of this column alone, which its
 * configured column or its domain states, and {@code null} where neither does.
 * The override of its type is not recorded here; see
 * {@link Schema#override(Column)}.
 *
 * <p>{@code elementDomain} is the domain of the elements of an array that
 * {@code array_agg} collects, and {@code null} for every other column. No column
 * of a schema table has one.
 */
public record Column(
    String name,
    ColumnType type,
    boolean nullable,
    String unsupportedType,
    String enumType,
    boolean array,
    boolean blankPadded,
    String sqlName,
    String domain,
    TypeOverride override,
    String elementDomain
) {

    /** A column that collects no values of a domain. */
    public Column(
        String name,
        ColumnType type,
        boolean nullable,
        String unsupportedType,
        String enumType,
        boolean array,
        boolean blankPadded,
        String sqlName,
        String domain,
        TypeOverride override
    ) {
        this(
            name,
            type,
            nullable,
            unsupportedType,
            enumType,
            array,
            blankPadded,
            sqlName,
            domain,
            override,
            null
        );
    }

    /** A column of no domain, which no override of its own applies to. */
    public Column(
        String name,
        ColumnType type,
        boolean nullable,
        String unsupportedType,
        String enumType,
        boolean array,
        boolean blankPadded,
        String sqlName
    ) {
        this(
            name,
            type,
            nullable,
            unsupportedType,
            enumType,
            array,
            blankPadded,
            sqlName,
            null,
            null
        );
    }

    /** A column PostgreSQL stores under the name it is known by. */
    public Column(
        String name,
        ColumnType type,
        boolean nullable,
        String unsupportedType,
        String enumType,
        boolean array,
        boolean blankPadded
    ) {
        this(
            name,
            type,
            nullable,
            unsupportedType,
            enumType,
            array,
            blankPadded,
            name
        );
    }

    /** The same column with the given override of its own, or with none. */
    Column withOverride(TypeOverride own) {
        return new Column(
            name,
            type,
            nullable,
            unsupportedType,
            enumType,
            array,
            blankPadded,
            sqlName,
            domain,
            own,
            elementDomain
        );
    }

    /** The same column, read where it may be {@code NULL} whatever it declares. */
    public Column asNullable() {
        return new Column(
            name,
            type,
            true,
            unsupportedType,
            enumType,
            array,
            blankPadded,
            sqlName,
            domain,
            override,
            elementDomain
        );
    }

    /** A column of a mapped type. */
    public Column(String name, ColumnType type, boolean nullable) {
        this(
            name,
            type,
            nullable,
            null,
            null
        );
    }

    /** A column of a mapped type, or one recorded with its declared type. */
    public Column(String name, ColumnType type, boolean nullable, String unsupportedType) {
        this(
            name,
            type,
            nullable,
            unsupportedType,
            null
        );
    }

    /** A scalar column, whose declared type may name an enum type. */
    public Column(
        String name,
        ColumnType type,
        boolean nullable,
        String unsupportedType,
        String enumType
    ) {
        this(
            name,
            type,
            nullable,
            unsupportedType,
            enumType,
            false
        );
    }

    /** A column of a type whose declared spelling is not blank padded. */
    public Column(
        String name,
        ColumnType type,
        boolean nullable,
        String unsupportedType,
        String enumType,
        boolean array
    ) {
        this(
            name,
            type,
            nullable,
            unsupportedType,
            enumType,
            array,
            false
        );
    }
}
