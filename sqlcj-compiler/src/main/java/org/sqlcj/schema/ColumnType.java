package org.sqlcj.schema;

public enum ColumnType {
    INTEGER,
    BIGINT,
    SMALLINT,
    BOOLEAN,
    VARCHAR,
    TEXT,
    DATE,
    TIME,
    TIMESTAMP,
    TIMESTAMP_WITH_TIME_ZONE,
    DECIMAL,
    REAL,
    DOUBLE_PRECISION,
    UUID,
    BYTEA,
    JSON,
    JSONB,
    CITEXT,
    INET,
    CIDR,
    MACADDR,
    MACADDR8,
    INTERVAL,

    /**
     * A column of a declared enum type, whose Java type is the enum generated
     * for the type named by the column.
     */
    ENUM;

    /**
     * Reports whether a type's Java text is bound and read as text the database
     * types itself rather than through the JDBC type of {@code String}.
     */
    public boolean isUntypedText() {
        return this == JSON
            || this == JSONB
            || this == CITEXT
            || this == INET
            || this == CIDR
            || this == MACADDR
            || this == MACADDR8;
    }
}
