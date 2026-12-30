package org.sqlcj.schema.parser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.Constraint;
import org.sqlcj.schema.ConstraintType;
import org.sqlcj.schema.DomainType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DdlSchemaParserTest {

    /** The schema the ordered-DDL tests apply their statements to. */
    private static final String BASE_SCHEMA = """
        CREATE TABLE users (
            id    BIGINT NOT NULL,
            email VARCHAR(255) UNIQUE,
            name  VARCHAR(255)
        );

        CREATE TABLE orders (
            id      BIGINT NOT NULL,
            user_id BIGINT NOT NULL
        );
        """;

    /**
     * A single-file schema in the shape of a published sqlc example: an enum
     * type, an enum column, an array column, indexes, and a dollar-quoted
     * function body followed by another statement.
     */
    private static final String SINGLE_FILE_SCHEMA = """
        CREATE TYPE shelf_state AS ENUM ('stocked', 'reserved', 'retired');

        CREATE TABLE shelves (
            shelf_id SERIAL PRIMARY KEY,
            label    text NOT NULL DEFAULT ''
        );

        CREATE TABLE records (
            record_id   SERIAL PRIMARY KEY,
            shelf_id    integer NOT NULL REFERENCES shelves (shelf_id),
            catalog_no  text NOT NULL DEFAULT '' UNIQUE,
            state       shelf_state NOT NULL DEFAULT 'stocked',
            released_on timestamp with time zone NOT NULL DEFAULT now(),
            genres      varchar[] NOT NULL DEFAULT '{}'
        );

        CREATE INDEX records_state_idx ON records (state, released_on);

        CREATE FUNCTION shelf_code(prefix text) RETURNS text AS $$
        BEGIN
            RETURN prefix || '-shelf';
        END;
        $$ LANGUAGE plpgsql;

        CREATE INDEX shelves_label_idx ON shelves (label);
        """;

    /** The first migration file of the migration-directory fixture. */
    private static final String REGION_MIGRATION = """
        CREATE TABLE region (
            code  text PRIMARY KEY,
            title text NOT NULL
        );
        """;

    /**
     * The second migration file, whose {@code COMMENT ON TYPE} statement
     * sqlcj does not model and which is therefore ignored.
     */
    private static final String STAGE_MIGRATION = """
        CREATE TYPE stage_setting AS ENUM ('indoor', 'outdoor');

        CREATE TABLE stages (
            id          SERIAL PRIMARY KEY,
            handle      text NOT NULL,
            legacy_code text,
            setting     stage_setting NOT NULL,
            past_settings stage_setting[],
            title       varchar(120) NOT NULL,
            region      text NOT NULL REFERENCES region (code),
            keywords    text[]
        );

        COMMENT ON TYPE stage_setting IS 'Whether a stage is covered';
        COMMENT ON TABLE stages IS 'Places where performances happen';
        COMMENT ON COLUMN stages.handle IS 'Appears in public links';
        """;

    /**
     * The schema the {@code LIKE} and {@code PARTITION OF} tests copy their
     * columns from.
     */
    private static final String SOURCE_SCHEMA = """
        CREATE TABLE tags (
            label VARCHAR(32) NOT NULL
        );

        CREATE TABLE events (
            id      BIGINT NOT NULL PRIMARY KEY,
            tenant  VARCHAR(64) NOT NULL,
            payload TEXT,
            UNIQUE (tenant, payload)
        );
        """;

    /** The columns the {@code events} table of {@link #SOURCE_SCHEMA} states. */
    private static final List<Column> EVENT_COLUMNS = List.of(
        new Column("id", ColumnType.BIGINT, false),
        new Column("tenant", ColumnType.VARCHAR, false),
        new Column("payload", ColumnType.TEXT, true)
    );

    /** The third migration file, which reshapes the table the second creates. */
    private static final String RESHAPE_STAGE_MIGRATION = """
        ALTER TABLE stages RENAME TO stage;
        ALTER TABLE stage DROP COLUMN legacy_code;
        ALTER TABLE stage ADD COLUMN opened_at TIMESTAMP NOT NULL DEFAULT now();
        """;

    private final SchemaParser parser = new DdlSchemaParser();

    @Test
    void shouldParseTable() {
        String sql = """
            CREATE TABLE users (
                id BIGINT NOT NULL,
                name VARCHAR(255),
                active BOOLEAN
            );
            """;

        Schema schema = parser.parse(sql);

        assertEquals(1, schema.tables().size());

        Table table = schema.tables().get(0);

        assertEquals("users", table.name());
        assertEquals(3, table.columns().size());
    }

    @Test
    void shouldParseColumns() {
        String sql = """
            CREATE TABLE users (
                id BIGINT NOT NULL,
                name VARCHAR(255),
                active BOOLEAN
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals(
            new Column("id", ColumnType.BIGINT, false),
            table.columns().get(0)
        );

        assertEquals(
            new Column("name", ColumnType.VARCHAR, true),
            table.columns().get(1)
        );

        assertEquals(
            new Column("active", ColumnType.BOOLEAN, true),
            table.columns().get(2)
        );
    }

    @Test
    void shouldParseTableConstraints() {
        String sql = """
            CREATE TABLE users (
                id BIGINT NOT NULL,
                email VARCHAR(255),
                PRIMARY KEY (id),
                UNIQUE (email)
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("id")
                ),
                new Constraint(
                    ConstraintType.UNIQUE,
                    List.of("email")
                )
            ),
            table.constraints()
        );
    }

    @Test
    void shouldParseTableWithoutConstraints() {
        String sql = """
            CREATE TABLE users (
                id BIGINT NOT NULL,
                name VARCHAR(255)
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertTrue(table.constraints().isEmpty());
    }

    @Test
    void shouldCanonicalizeQuotedTableAndColumnNames() {
        String sql = """
            CREATE TABLE "user data" (
                "user id" BIGINT NOT NULL,
                "select" VARCHAR(255) UNIQUE,
                PRIMARY KEY ("user id")
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals("user data", table.name());

        assertEquals(
            new Column("user id", ColumnType.BIGINT, false),
            table.columns().get(0)
        );

        assertEquals(
            new Column("select", ColumnType.VARCHAR, true),
            table.columns().get(1)
        );

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.UNIQUE,
                    List.of("select")
                ),
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("user id")
                )
            ),
            table.constraints()
        );
    }

    @ParameterizedTest
    @CsvSource(
        {
            "SERIAL, INTEGER",
            "serial, INTEGER",
            "BIGSERIAL, BIGINT",
            "bigserial, BIGINT",
            "UUID, UUID",
            "uuid, UUID",
            "TIMESTAMP WITH TIME ZONE, TIMESTAMP_WITH_TIME_ZONE",
            "timestamp with time zone, TIMESTAMP_WITH_TIME_ZONE",
            "TIMESTAMP(3) WITH TIME ZONE, TIMESTAMP_WITH_TIME_ZONE",
            "timestamp(3) with time zone, TIMESTAMP_WITH_TIME_ZONE"
        }
    )
    void shouldParseAddedColumnTypes(String sqlType, ColumnType expectedType) {
        String sql = """
            CREATE TABLE users (
                value %s
            );
            """
            .formatted(sqlType);

        Schema schema = parser.parse(sql);

        assertEquals(
            expectedType,
            schema.tables().get(0).columns().get(0).type()
        );
    }

    @ParameterizedTest
    @CsvSource(
        {
            "INTEGER, INTEGER",
            "INT, INTEGER",
            "BIGINT, BIGINT",
            "SMALLINT, SMALLINT",
            "BOOLEAN, BOOLEAN",
            "BOOL, BOOLEAN",
            "VARCHAR(255), VARCHAR",
            "TEXT, TEXT",
            "DATE, DATE",
            "TIMESTAMP, TIMESTAMP",
            "'DECIMAL(10, 2)', DECIMAL",
            "NUMERIC, DECIMAL"
        }
    )
    void shouldKeepParsingDeliveredColumnTypes(String sqlType, ColumnType expectedType) {
        String sql = """
            CREATE TABLE users (
                value %s
            );
            """
            .formatted(sqlType);

        Schema schema = parser.parse(sql);

        assertEquals(
            expectedType,
            schema.tables().get(0).columns().get(0).type()
        );
    }

    @ParameterizedTest
    @CsvSource(
        {
            "TIMESTAMPTZ, TIMESTAMP_WITH_TIME_ZONE",
            "timestamptz, TIMESTAMP_WITH_TIME_ZONE",
            "TIMESTAMPTZ(3), TIMESTAMP_WITH_TIME_ZONE",
            "TIMESTAMP WITHOUT TIME ZONE, TIMESTAMP",
            "timestamp without time zone, TIMESTAMP",
            "TIMESTAMP(3) WITHOUT TIME ZONE, TIMESTAMP",
            "INT2, SMALLINT",
            "int2, SMALLINT",
            "INT4, INTEGER",
            "int4, INTEGER",
            "INT8, BIGINT",
            "int8, BIGINT",
            "SMALLSERIAL, SMALLINT",
            "smallserial, SMALLINT",
            "SERIAL2, SMALLINT",
            "serial2, SMALLINT",
            "SERIAL4, INTEGER",
            "serial4, INTEGER",
            "SERIAL8, BIGINT",
            "serial8, BIGINT",
            "CHARACTER VARYING, VARCHAR",
            "character varying, VARCHAR",
            "CHARACTER VARYING(20), VARCHAR",
            "CHAR, VARCHAR",
            "char, VARCHAR",
            "CHAR(2), VARCHAR",
            "CHARACTER, VARCHAR",
            "character(3), VARCHAR",
            "REAL, REAL",
            "real, REAL",
            "FLOAT4, REAL",
            "float4, REAL",
            "DOUBLE PRECISION, DOUBLE_PRECISION",
            "double precision, DOUBLE_PRECISION",
            "FLOAT8, DOUBLE_PRECISION",
            "float8, DOUBLE_PRECISION",
            "FLOAT, DOUBLE_PRECISION",
            "float, DOUBLE_PRECISION",
            "float(1), REAL",
            "FLOAT(24), REAL",
            "float (25), DOUBLE_PRECISION",
            "FLOAT(53), DOUBLE_PRECISION",
            "BYTEA, BYTEA",
            "bytea, BYTEA",
            "TIME, TIME",
            "time, TIME",
            "TIME(3), TIME",
            "TIME WITHOUT TIME ZONE, TIME",
            "time without time zone, TIME",
            "TIME(3) WITHOUT TIME ZONE, TIME",
            "JSON, JSON",
            "json, JSON",
            "JSONB, JSONB",
            "jsonb, JSONB",
            "CITEXT, CITEXT",
            "citext, CITEXT",
            "INET, INET",
            "inet, INET",
            "CIDR, CIDR",
            "cidr, CIDR",
            "MACADDR, MACADDR",
            "macaddr, MACADDR",
            "MACADDR8, MACADDR8",
            "macaddr8, MACADDR8",
            "INTERVAL, INTERVAL",
            "interval, INTERVAL",
            "INTERVAL(3), INTERVAL",
            "INTERVAL YEAR, INTERVAL",
            "INTERVAL YEAR TO MONTH, INTERVAL",
            "interval hour to minute, INTERVAL",
            "INTERVAL DAY TO SECOND(3), INTERVAL"
        }
    )
    void shouldParsePostgresTypeSpellings(String sqlType, ColumnType expectedType) {
        String sql = """
            CREATE TABLE users (
                value %s
            );
            """
            .formatted(sqlType);

        Schema schema = parser.parse(sql);

        assertEquals(
            expectedType,
            schema.tables().get(0).columns().get(0).type()
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SERIAL",
            "BIGSERIAL",
            "SMALLSERIAL",
            "SERIAL2",
            "SERIAL4",
            "SERIAL8"
        }
    )
    void shouldParseSerialColumnAsNotNullable(String sqlType) {
        String sql = """
            CREATE TABLE users (
                id %s PRIMARY KEY
            );
            """
            .formatted(sqlType);

        Schema schema = parser.parse(sql);

        assertFalse(schema.tables().get(0).columns().get(0).nullable());
    }

    /**
     * PostgreSQL sets {@code NOT NULL} on a primary-key column and on an
     * identity column, so every spelling of either, column-level or
     * table-level, named or unnamed, is modeled non-null without stating
     * {@code NOT NULL}. A column the key does not list stays nullable.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, note TEXT",
            "id BIGINT PRIMARY KEY, note TEXT",
            "id UUID PRIMARY KEY DEFAULT gen_random_uuid(), note TEXT",
            "id BIGINT CONSTRAINT keys_pkey PRIMARY KEY, note TEXT",
            "id BIGINT GENERATED ALWAYS AS IDENTITY, note TEXT",
            "id BIGINT GENERATED BY DEFAULT AS IDENTITY, note TEXT",
            "id bigint generated by default as identity, note TEXT",
            "id BIGINT GENERATED ALWAYS AS IDENTITY (START WITH 5), note TEXT",
            "id BIGINT, note TEXT, PRIMARY KEY (id)",
            "id BIGINT, note TEXT, CONSTRAINT keys_pkey PRIMARY KEY (id)",
            "id BIGINT, PRIMARY KEY (id), note TEXT"
        }
    )
    void shouldModelAKeyOrIdentityColumnAsNotNullable(String elements) {
        Table keys = table(
            parser.parse("CREATE TABLE keys (%s);".formatted(elements)),
            "keys"
        );

        assertEquals(
            List.of("id", "note"),
            keys.columns().stream().map(Column::name).toList()
        );

        assertFalse(keys.columns().get(0).nullable());
        assertTrue(keys.columns().get(1).nullable());
    }

    /** A table-level key marks every column it lists. */
    @Test
    void shouldModelEveryColumnOfACompositeKeyAsNotNullable() {
        Table memberships = table(
            parser.parse("""
                CREATE TABLE memberships (
                    user_id  BIGINT,
                    group_id BIGINT,
                    note     TEXT,
                    PRIMARY KEY (user_id, group_id)
                );
                """),
            "memberships"
        );

        assertEquals(
            List.of(
                new Column("user_id", ColumnType.BIGINT, false),
                new Column("group_id", ColumnType.BIGINT, false),
                new Column("note", ColumnType.TEXT, true)
            ),
            memberships.columns()
        );

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("user_id", "group_id")
                )
            ),
            memberships.constraints()
        );
    }

    /**
     * A generated column states its expression after {@code AS} instead of
     * {@code IDENTITY} and is nullable, as PostgreSQL leaves it.
     */
    @Test
    void shouldModelAGeneratedColumnAsNullable() {
        Table totals = table(
            parser.parse("""
                CREATE TABLE totals (
                    base    INTEGER NOT NULL,
                    doubled INTEGER GENERATED ALWAYS AS (base * 2) STORED
                );
                """),
            "totals"
        );

        assertEquals(
            List.of(
                new Column("base", ColumnType.INTEGER, false),
                new Column("doubled", ColumnType.INTEGER, true)
            ),
            totals.columns()
        );
    }

    @Test
    void shouldParseNullabilityOfAddedColumnTypes() {
        String sql = """
            CREATE TABLE users (
                external_id UUID,
                created_at  TIMESTAMP WITH TIME ZONE NOT NULL
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals(
            new Column("external_id", ColumnType.UUID, true),
            table.columns().get(0)
        );

        assertEquals(
            new Column("created_at", ColumnType.TIMESTAMP_WITH_TIME_ZONE, false),
            table.columns().get(1)
        );
    }

    /**
     * The integer aliases carry no implicit {@code NOT NULL}, unlike the serial
     * spellings, so their nullability comes from {@code NOT NULL} only.
     */
    @Test
    void shouldParseNullabilityOfIntegerAliasColumns() {
        String sql = """
            CREATE TABLE users (
                score    INT2,
                code     INT4,
                revision INT8
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals(
            List.of(
                new Column("score", ColumnType.SMALLINT, true),
                new Column("code", ColumnType.INTEGER, true),
                new Column("revision", ColumnType.BIGINT, true)
            ),
            table.columns()
        );
    }

    /**
     * A column of a type sqlcj cannot map is recorded with its declared type
     * text instead of failing the schema, so only a query that uses the column
     * fails. The recorded text is the canonical spelling of the declared type,
     * followed by {@code []} per declared array dimension.
     *
     * <p>The time-zone-aware time spellings are unmapped beside the mapped
     * floating-point, binary, and time spellings, and the precision of a mapped
     * {@code FLOAT} is removed like any other type argument. An array of more
     * than one dimension, an array of an unmapped element type, and an array of
     * {@code BYTEA}, {@code JSON}, or {@code JSONB} are recorded as well.
     */
    @ParameterizedTest
    @CsvSource(
        {
            "XML, XML",
            "'float(24)[][]', FLOAT[][]",
            "TIMETZ, TIMETZ",
            "time with time zone, TIME WITH TIME ZONE",
            "bytea[], BYTEA[]",
            "json[], JSON[]",
            "jsonb[], JSONB[]",
            "xml[], XML[]",
            "\"char\", \"CHAR\"",
            "integer[][], INTEGER[][]",
            "interval[][], INTERVAL[][]",
            "'numeric(10, 2)[3][2]', NUMERIC[][]"
        }
    )
    void shouldRecordUnsupportedColumnType(String sqlType, String recordedType) {
        String sql = """
            CREATE TABLE users (
                id    BIGINT NOT NULL,
                value %s
            );
            """
            .formatted(sqlType);

        Table table = parser.parse(sql).tables().get(0);

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("value", null, true, recordedType)
            ),
            table.columns()
        );
    }

    /**
     * A recorded column's nullability is parsed from {@code NOT NULL} like any
     * other column's.
     */
    @Test
    void shouldParseNullabilityOfUnsupportedColumnTypes() {
        String sql = """
            CREATE TABLE users (
                tags     JSONB[] NOT NULL,
                metadata XML
            );
            """;

        Table table = parser.parse(sql).tables().get(0);

        assertEquals(
            List.of(
                new Column("tags", null, false, "JSONB[]"),
                new Column("metadata", null, true, "XML")
            ),
            table.columns()
        );
    }

    /**
     * A column declared with exactly one array dimension is an array of its
     * declared element type, which is any mapped type other than {@code BYTEA},
     * {@code JSON}, and {@code JSONB}. The declared size of a dimension is
     * ignored, as PostgreSQL ignores it, and so are the element type's
     * parenthesized arguments.
     */
    @ParameterizedTest
    @CsvSource(
        {
            "INTEGER[], INTEGER",
            "int4[], INTEGER",
            "BIGINT[], BIGINT",
            "SMALLINT[], SMALLINT",
            "BOOLEAN[], BOOLEAN",
            "'VARCHAR(20)[]', VARCHAR",
            "TEXT[], TEXT",
            "DATE[], DATE",
            "TIME[], TIME",
            "TIMESTAMP[], TIMESTAMP",
            "timestamptz[], TIMESTAMP_WITH_TIME_ZONE",
            "'numeric(10, 2)[3]', DECIMAL",
            "REAL[], REAL",
            "'float(24)[]', REAL",
            "DOUBLE PRECISION[], DOUBLE_PRECISION",
            "FLOAT[], DOUBLE_PRECISION",
            "'float(53)[]', DOUBLE_PRECISION",
            "uuid[], UUID",
            "citext[], CITEXT",
            "inet[], INET",
            "cidr[], CIDR",
            "macaddr[], MACADDR",
            "macaddr8[], MACADDR8",
            "interval[], INTERVAL",
            "INTERVAL YEAR TO MONTH[], INTERVAL"
        }
    )
    void shouldModelOneDimensionalArrayColumns(String sqlType, ColumnType elementType) {
        String sql = """
            CREATE TABLE users (
                id    BIGINT NOT NULL,
                value %s NOT NULL
            );

            ALTER TABLE users ADD COLUMN added %s;
            ALTER TABLE users ALTER COLUMN id TYPE %s;
            """
            .formatted(sqlType, sqlType, sqlType);

        Table table = parser.parse(sql).tables().get(0);

        assertEquals(
            List.of(
                new Column("id", elementType, false, null, null, true),
                new Column("value", elementType, false, null, null, true),
                new Column("added", elementType, true, null, null, true)
            ),
            table.columns()
        );
    }

    /**
     * An array of the blank-padded {@code CHAR} or {@code CHARACTER} spelling
     * is a {@code VARCHAR} array that carries the spelling, which PostgreSQL
     * names {@code bpchar}, and an array of a varying spelling does not. The
     * spelling is carried through every statement that types a column, and kept
     * through a rename and a nullability change, as the array shape is.
     */
    @ParameterizedTest
    @CsvSource(
        {
            "'CHAR(3)[]', true",
            "'character(3)[]', true",
            "CHARACTER[], true",
            "'VARCHAR(20)[]', false",
            "'character varying(20)[]', false"
        }
    )
    void shouldModelTheBlankPaddedSpellingOfCharacterArrayColumns(
        String sqlType,
        boolean blankPadded
    ) {
        String sql = """
            CREATE TABLE users (
                id    BIGINT NOT NULL,
                value %s NOT NULL
            );

            ALTER TABLE users ADD COLUMN added %s;
            ALTER TABLE users ALTER COLUMN id TYPE %s;
            ALTER TABLE users RENAME COLUMN added TO renamed;
            ALTER TABLE users ALTER COLUMN renamed SET NOT NULL;
            """
            .formatted(sqlType, sqlType, sqlType);

        Table table = parser.parse(sql).tables().get(0);

        assertEquals(
            List.of(
                new Column("id", ColumnType.VARCHAR, false, null, null, true, blankPadded),
                new Column("value", ColumnType.VARCHAR, false, null, null, true, blankPadded),
                new Column("renamed", ColumnType.VARCHAR, false, null, null, true, blankPadded)
            ),
            table.columns()
        );
    }

    /**
     * An array column keeps its element type and its array shape through a
     * rename and through a nullability change, and a type change replaces both.
     */
    @Test
    void shouldCarryTheArrayShapeOfARenamedAndRetypedColumn() {
        Schema schema = parser.parse("""
            CREATE TABLE users (
                tags TEXT[]
            );

            ALTER TABLE users RENAME COLUMN tags TO labels;
            ALTER TABLE users ALTER COLUMN labels SET NOT NULL;
            """);

        assertEquals(
            List.of(new Column("labels", ColumnType.TEXT, false, null, null, true)),
            table(schema, "users").columns()
        );

        assertEquals(
            List.of(new Column("labels", ColumnType.INTEGER, false)),
            table(
                parser.parse(schema, "ALTER TABLE users ALTER COLUMN labels TYPE INTEGER;"),
                "users"
            )
                .columns()
        );

        assertEquals(
            List.of(new Column("labels", null, false, "JSONB[]")),
            table(
                parser.parse(schema, "ALTER TABLE users ALTER COLUMN labels TYPE JSONB[];"),
                "users"
            )
                .columns()
        );
    }

    @Test
    void shouldParseColumnSpecificationsThatDoNotAffectTypes() {
        String sql = """
            CREATE TABLE orders (
                id         BIGINT NOT NULL PRIMARY KEY,
                quantity   INTEGER NOT NULL DEFAULT 0 CHECK (quantity > 0),
                status     VARCHAR(32) DEFAULT 'new',
                created_at TIMESTAMP DEFAULT now(),
                user_id    BIGINT REFERENCES users (id),
                owner_id   BIGINT REFERENCES users (id) ON DELETE CASCADE
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("quantity", ColumnType.INTEGER, false),
                new Column("status", ColumnType.VARCHAR, true),
                new Column("created_at", ColumnType.TIMESTAMP, true),
                new Column("user_id", ColumnType.BIGINT, true),
                new Column("owner_id", ColumnType.BIGINT, true)
            ),
            table.columns()
        );

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("id")
                )
            ),
            table.constraints()
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "FOREIGN KEY (user_id) REFERENCES users (id)",
            "CONSTRAINT orders_user_fk FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE",
            "CHECK (quantity > 0)",
            "CONSTRAINT orders_quantity_check CHECK (quantity > 0)"
        }
    )
    void shouldIgnoreForeignKeyAndCheckTableConstraints(String tableConstraint) {
        String sql = """
            CREATE TABLE orders (
                id       BIGINT NOT NULL,
                user_id  BIGINT NOT NULL,
                quantity INTEGER NOT NULL,
                %s
            );
            """
            .formatted(tableConstraint);

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("user_id", ColumnType.BIGINT, false),
                new Column("quantity", ColumnType.INTEGER, false)
            ),
            table.columns()
        );

        assertTrue(table.constraints().isEmpty());
    }

    /**
     * A column named with a word PostgreSQL does not reserve is read as a name
     * beside the JSONB key-existence operators {@code ?}, {@code ?|}, and
     * {@code ?&} of a {@code CHECK} expression, written at table or at column
     * level, so the table loads and models its columns.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "settings JSONB,\n    CHECK (settings ? 'k')",
            "settings JSONB,\n    CHECK (settings ?| ARRAY['a'])",
            "settings JSONB,\n    CHECK (settings ?& ARRAY['a'])",
            "settings JSONB CHECK (settings ? 'k')",
            "settings JSONB CHECK (settings ?| ARRAY['a'])",
            "settings JSONB CHECK (settings ?& ARRAY['a'])"
        }
    )
    void shouldReadANameBesideAJsonKeyExistenceOperatorOfACheck(String element) {
        String sql = """
            CREATE TABLE events (
                id BIGINT NOT NULL,
                %s
            );
            """
            .formatted(element);

        Table table = parser.parse(sql).tables().get(0);

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("settings", ColumnType.JSONB, true)
            ),
            table.columns()
        );

        assertTrue(table.constraints().isEmpty());
    }

    /**
     * The same name is read beside those operators in the {@code CHECK} an
     * {@code ALTER TABLE} adds. The statement also adds a column, because an
     * {@code ALTER TABLE} whose every action adds a constraint is ignored
     * whether its words are read or not, while one that changes a column is
     * read as a whole.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CHECK (settings ? 'k')",
            "CHECK (settings ?| ARRAY['a'])",
            "CHECK (settings ?& ARRAY['a'])"
        }
    )
    void shouldReadANameBesideAJsonKeyExistenceOperatorOfAnAddedCheck(String check) {
        Schema base = parser.parse("""
            CREATE TABLE events (
                id       BIGINT NOT NULL,
                settings JSONB
            );
            """);

        Schema schema = parser.parse(
            base,
            "ALTER TABLE events ADD CONSTRAINT events_settings_check %s, ADD flag BOOLEAN;"
                .formatted(check)
        );

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("settings", ColumnType.JSONB, true),
                new Column("flag", ColumnType.BOOLEAN, true)
            ),
            schema.tables().get(0).columns()
        );
    }

    @Test
    void shouldParseNamedTableConstraintsAlongsideIgnoredOnes() {
        String sql = """
            CREATE TABLE orders (
                id       BIGINT NOT NULL,
                code     VARCHAR(32) NOT NULL,
                user_id  BIGINT NOT NULL,
                quantity INTEGER NOT NULL DEFAULT 1,
                CONSTRAINT orders_pk PRIMARY KEY (id),
                CONSTRAINT orders_user_fk FOREIGN KEY (user_id) REFERENCES users (id),
                CONSTRAINT orders_quantity_check CHECK (quantity > 0),
                CONSTRAINT orders_code_unique UNIQUE (code),
                FOREIGN KEY (code) REFERENCES codes (code),
                CHECK (quantity < 100)
            );
            """;

        Schema schema = parser.parse(sql);

        Table table = schema.tables().get(0);

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("id")
                ),
                new Constraint(
                    ConstraintType.UNIQUE,
                    List.of("code")
                )
            ),
            table.constraints()
        );
    }

    @Test
    void shouldRejectUnsupportedSchemaStatement() {
        String sql = """
            CREATE TABLE users (
                id BIGINT NOT NULL
            );

            ALTER FOREIGN TABLE users ADD COLUMN name TEXT;
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals("Unsupported schema statement: ALTER FOREIGN TABLE", exception.getMessage());
        assertEquals(5, exception.line());
    }

    /**
     * Every parsed {@code ALTER TABLE} action that cannot change a column's
     * existence, name, type, or nullability is accepted and leaves the tables
     * the statements before it left, whether the parser has a form of its own
     * for the action or reports it only as unspecific text.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE users ALTER COLUMN name SET DEFAULT 'new';",
            "ALTER TABLE users ALTER COLUMN name DROP DEFAULT;",
            "ALTER TABLE users ALTER COLUMN name SET STATISTICS 100;",
            "ALTER TABLE users ALTER COLUMN name SET STORAGE PLAIN;",
            "ALTER TABLE users ALTER COLUMN name SET COMPRESSION pglz;",
            "ALTER TABLE users ALTER COLUMN name DROP EXPRESSION;",
            "ALTER TABLE users ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY;",
            "ALTER TABLE users ALTER COLUMN id SET GENERATED BY DEFAULT;",
            "ALTER TABLE users ALTER COLUMN id SET INCREMENT BY 2;",
            "ALTER TABLE users ALTER COLUMN id RESTART;",
            "ALTER TABLE users ALTER COLUMN id DROP IDENTITY;",
            "ALTER TABLE users ALTER COLUMN id DROP IDENTITY IF EXISTS;",
            "ALTER TABLE users ENABLE ROW LEVEL SECURITY;",
            "ALTER TABLE users DISABLE ROW LEVEL SECURITY;",
            "ALTER TABLE users FORCE ROW LEVEL SECURITY;",
            "ALTER TABLE users NO FORCE ROW LEVEL SECURITY;",
            "ALTER TABLE users ATTACH PARTITION users_p1 FOR VALUES FROM (1) TO (2);",
            "ALTER TABLE users ATTACH PARTITION public.users_p1 DEFAULT;",
            "ALTER TABLE users DETACH PARTITION users_p1;",
            "ALTER TABLE users DETACH PARTITION public.users_p1;",
            "ALTER TABLE users OWNER TO app;",
            "ALTER TABLE users ENABLE TRIGGER users_touch;",
            "ALTER TABLE users DISABLE TRIGGER users_touch;",
            "ALTER TABLE users ENABLE REPLICA TRIGGER users_touch;",
            "ALTER TABLE users ENABLE ALWAYS TRIGGER users_touch;",
            "ALTER TABLE users ENABLE RULE users_nodelete;",
            "ALTER TABLE users DISABLE RULE users_nodelete;",
            "ALTER TABLE users ENABLE REPLICA RULE users_nodelete;",
            "ALTER TABLE users ENABLE ALWAYS RULE users_nodelete;",
            "ALTER TABLE users VALIDATE CONSTRAINT users_email_key;",
            "ALTER TABLE users REPLICA IDENTITY FULL;",
            "ALTER TABLE users REPLICA IDENTITY USING INDEX users_email_idx;",
            "ALTER TABLE users CLUSTER ON users_email_idx;",
            "ALTER TABLE users SET WITHOUT CLUSTER;",
            "ALTER TABLE users SET WITHOUT OIDS;",
            "ALTER TABLE users SET (fillfactor = 70);",
            "ALTER TABLE users SET (fillfactor = 70, autovacuum_enabled = false);",
            "ALTER TABLE users RESET (fillfactor);",
            "ALTER TABLE users SET TABLESPACE fast;",
            "ALTER TABLE users SET LOGGED;",
            "ALTER TABLE users SET UNLOGGED;",
            "ALTER TABLE users SET ACCESS METHOD heap;",
            "ALTER TABLE users INHERIT people;",
            "ALTER TABLE users NO INHERIT people;",
            "ALTER TABLE users OF person_type;",
            "ALTER TABLE users NOT OF;",
            "alter table users owner to app;",
            "alter table users alter column name set statistics 100;",
            "ALTER TABLE ONLY public.users OWNER TO app;",
            "ALTER TABLE ONLY public.users ALTER COLUMN id ADD GENERATED BY DEFAULT AS IDENTITY;",
            "ALTER TABLE users OWNER TO app, VALIDATE CONSTRAINT users_email_key;"
        }
    )
    void shouldIgnoreTheAlterTableActionsThatCannotChangeAColumn(String statement) {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied(statement);

        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * A modeled action beside ignored column and table actions of one
     * {@code ALTER TABLE} is still applied.
     */
    @Test
    void shouldApplyAnAddedColumnBesideIgnoredActions() {
        Schema schema = applied(
            "ALTER TABLE users ADD COLUMN age INTEGER, "
                + "ALTER COLUMN name SET DEFAULT 'new', "
                + "ALTER COLUMN name SET STATISTICS 100, "
                + "OWNER TO app;"
        );

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("email", ColumnType.VARCHAR, true),
                new Column("name", ColumnType.VARCHAR, true),
                new Column("age", ColumnType.INTEGER, true)
            ),
            table(schema, "users").columns()
        );
    }

    /**
     * A modeled action written after a table-level action the parser has a form
     * of its own for is applied as well.
     */
    @Test
    void shouldApplyAnAddedColumnAfterARowLevelSecurityAction() {
        Schema schema = applied("ALTER TABLE users ENABLE ROW LEVEL SECURITY, ADD COLUMN x int;");

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("email", ColumnType.VARCHAR, true),
                new Column("name", ColumnType.VARCHAR, true),
                new Column("x", ColumnType.INTEGER, true)
            ),
            table(schema, "users").columns()
        );
    }

    /**
     * An ignored action still resolves its table, so an {@code ALTER TABLE} of a
     * table the schema does not model fails, and {@code IF EXISTS} skips it.
     */
    @Test
    void shouldReportTheMissingTableOfAnIgnoredAction() {
        assertEquals(
            "Table not found in schema: payments",
            failureMessage("ALTER TABLE payments OWNER TO app;")
        );

        assertEquals(
            parser.parse(BASE_SCHEMA).tables(),
            applied("ALTER TABLE IF EXISTS payments OWNER TO app;").tables()
        );
    }

    /**
     * PostgreSQL accepts {@code ALTER TABLE} for a sequence, a view, and a
     * materialized view, which {@code pg_dump} writes up to version 15, so a
     * statement on one the schema creates is ignored.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE public.tickets OWNER TO app;",
            "ALTER TABLE public.active_users OWNER TO app;",
            "ALTER TABLE public.user_totals OWNER TO app;",
            "ALTER TABLE ONLY public.user_totals ALTER COLUMN id SET STATISTICS 100;"
        }
    )
    void shouldIgnoreAnAlterTableOfASequenceOrAView(String statement) {
        String created = """
            CREATE SEQUENCE public.tickets;
            CREATE VIEW public.active_users AS SELECT id FROM users;
            CREATE MATERIALIZED VIEW public.user_totals AS SELECT id FROM users WITH NO DATA;
            """;

        assertEquals(applied(created), applied(created + statement));
    }

    /**
     * An ignored {@code ALTER COLUMN} action does not resolve its column, so it
     * is accepted for a column the schema does not model.
     */
    @Test
    void shouldIgnoreAnAlterColumnActionOnAMissingColumn() {
        assertEquals(
            parser.parse(BASE_SCHEMA).tables(),
            applied("ALTER TABLE users ALTER COLUMN nickname SET STATISTICS 100;").tables()
        );
    }

    /**
     * A table-level {@code EXCLUDE} constraint is accepted and not recorded,
     * named or unnamed, leaving the columns and the constraints beside it
     * modeled.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CONSTRAINT rooms_during_excl EXCLUDE USING gist (during WITH &&)",
            "EXCLUDE USING gist (during WITH &&)"
        }
    )
    void shouldIgnoreExcludeTableConstraints(String constraint) {
        Schema schema = parser.parse("""
            CREATE TABLE rooms (
                id     BIGINT NOT NULL,
                during tsrange,
                PRIMARY KEY (id),
                %s
            );
            """.formatted(constraint));

        Table rooms = table(schema, "rooms");

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("during", null, true, "TSRANGE")
            ),
            rooms.columns()
        );

        assertEquals(
            List.of(new Constraint(ConstraintType.PRIMARY_KEY, List.of("id"))),
            rooms.constraints()
        );
    }

    /**
     * Every statement outside the forms sqlcj models is accepted and leaves the
     * schema the statements before it left, whatever object it states.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE INDEX users_email_idx ON users (email);",
            "CREATE UNIQUE INDEX users_email_idx ON users (email);",
            "ALTER INDEX users_email_idx RENAME TO users_mail_idx;",
            "alter index users_email_idx rename to users_mail_idx;",
            "DROP INDEX users_email_idx;",
            "DROP INDEX IF EXISTS users_email_idx;",
            "COMMENT ON TABLE users IS 'the users';",
            "COMMENT ON COLUMN users.email IS 'the email';",
            "COMMENT ON VIEW active_users IS 'the active users';",
            "CREATE EXTENSION pgcrypto;",
            "CREATE EXTENSION IF NOT EXISTS pgcrypto;",
            "CREATE SEQUENCE users_id_seq;",
            "ALTER SEQUENCE users_id_seq RESTART WITH 1;",
            "DROP SEQUENCE users_id_seq;",
            "GRANT SELECT ON users TO readonly;",
            "REVOKE SELECT ON users FROM readonly;",
            "CREATE OR REPLACE FUNCTION touch() RETURNS trigger AS $$ BEGIN RETURN NEW; END; $$ "
                + "LANGUAGE plpgsql;",
            "DROP FUNCTION touch();",
            "DROP FUNCTION IF EXISTS touch();",
            "CREATE TRIGGER users_touch BEFORE UPDATE ON users FOR EACH ROW "
                + "EXECUTE FUNCTION touch();",
            "DROP TRIGGER users_touch ON users;",
            "INSERT INTO users (id) VALUES (1);",
            "UPDATE users SET name = 'new';",
            "DELETE FROM users;",
            "CREATE VIEW active_users AS SELECT id FROM users;",
            "CREATE OR REPLACE VIEW active_users AS SELECT id FROM users;",
            "DROP VIEW active_users;",
            "CREATE MATERIALIZED VIEW active_users AS SELECT id FROM users;",
            "REFRESH MATERIALIZED VIEW active_users;",
            "DROP MATERIALIZED VIEW active_users;",
            "CREATE SCHEMA app;",
            "DROP SCHEMA app;",
            "SET statement_timeout = 0;",
            "SET search_path = public;",
            "RESET ALL;",
            "TRUNCATE users;",
            "CREATE POLICY users_owner ON users USING (true);",
            "CREATE ROLE readonly;",
            "CREATE USER reader;",
            "ALTER ROLE readonly NOLOGIN;",
            "ALTER DEFAULT PRIVILEGES GRANT SELECT ON TABLES TO readonly;",
            "ALTER DOMAIN positive DROP NOT NULL;",
            "CREATE TYPE address AS (street TEXT, city TEXT);",
            "CREATE TYPE bounds AS RANGE (subtype = numeric);",
            "CREATE TYPE opaque_state;",
            "SELECT pg_catalog.set_config('search_path', '', false);",
            "CREATE PROCEDURE touch() AS $$ BEGIN END; $$ LANGUAGE plpgsql;",
            "ANALYZE users;",
            "COMMIT;",
            "ALTER FUNCTION touch() RENAME TO touched;",
            "ALTER SCHEMA app RENAME TO archive;",
            "ALTER TYPE public.pair SET (RECEIVE = f);",
            "CREATE AGGREGATE total (INTEGER) (sfunc = add, stype = INTEGER);",
            "CREATE CAST (INTEGER AS TEXT) WITH FUNCTION render(INTEGER);"
        }
    )
    void shouldIgnoreEveryStatementItDoesNotModel(String statement) {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied(statement);

        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * An ignored statement is not resolved against the schema, so it names a
     * table or a column the schema does not model without failing.
     */
    @Test
    void shouldNotResolveAnIgnoredStatementAgainstTheSchema() {
        Schema schema = applied("""
            CREATE INDEX payments_total_idx ON payments (total);
            COMMENT ON COLUMN users.nickname IS 'the nickname';
            INSERT INTO payments (total) VALUES (1);
            CREATE VIEW payment_totals AS SELECT total FROM payments;
            TRUNCATE payments;
            """);

        assertEquals(parser.parse(BASE_SCHEMA).tables(), schema.tables());
    }

    /**
     * A relation sqlcj models no columns of and a function leave their names
     * with the schema, which a later source and the overrides keep, so that a
     * query naming one is not rejected. A name of another schema is no name of
     * the modeled one.
     */
    @Test
    void shouldRecordTheNamesOfRelationsAndFunctionsItDoesNotModel() {
        Schema schema = applied("""
            CREATE SEQUENCE tickets;
            CREATE SEQUENCE audit.hidden;
            SELECT id INTO kept FROM users;
            CREATE VIEW named AS SELECT id FROM users;
            ALTER VIEW named RENAME TO renamed;
            CREATE VIEW columned AS SELECT id FROM users;
            ALTER VIEW columned RENAME COLUMN id TO ident;
            CREATE FUNCTION label(users) RETURNS text LANGUAGE sql AS 'SELECT 1';
            ALTER FUNCTION label(users) RENAME TO title;
            """);

        Schema later = parser.parse(schema, "CREATE TABLE notes (id BIGINT);").withOverrides(Map.of());

        for (Schema recorded : List.of(schema, later)) {
            assertEquals(
                Set.of("tickets", "kept", "renamed", "columned"),
                recorded.unmodeledRelations()
            );

            assertEquals(Set.of("label", "title"), recorded.functions());
        }
    }

    /**
     * PostgreSQL keeps the name of the sequence a column owns when it renames
     * the column's table.
     */
    @Test
    void shouldRecordTheSequencesOfARenamedTable() {
        Schema schema = parser.parse("""
            CREATE TABLE users (id BIGSERIAL);
            ALTER TABLE users RENAME TO accounts;
            """);

        assertEquals(Set.of("users_id_seq"), schema.unmodeledRelations());
    }

    /**
     * A table and a view keep the name PostgreSQL stores beside the written one,
     * which every later statement and the overrides carry on, and a rename states
     * both anew.
     */
    @Test
    void shouldKeepTheStoredNameOfATableAndOfAView() {
        Schema created = parser.parse("""
            CREATE TYPE mood AS ENUM ('calm');
            CREATE DOMAIN label AS TEXT;
            CREATE TABLE Users (Id BIGINT, name TEXT, state mood, tag label);
            CREATE TABLE "Orders" (id BIGINT);
            CREATE TABLE Logs (id BIGINT) PARTITION BY RANGE (id);
            CREATE TABLE LogsOld (id BIGINT);
            CREATE VIEW Active AS SELECT id FROM users;
            CREATE MATERIALIZED VIEW "Totals" AS SELECT id FROM users;
            """);

        assertEquals(List.of("Users", "Orders", "Logs", "LogsOld"), tableNames(created));
        assertEquals(List.of("users", "Orders", "logs", "logsold"), storedTableNames(created));

        Schema altered = parser.parse(created, """
            ALTER TABLE users ADD COLUMN rank INTEGER;
            ALTER TABLE users ADD PRIMARY KEY (id);
            ALTER TABLE users ALTER COLUMN id DROP NOT NULL;
            ALTER TABLE users ALTER COLUMN rank TYPE BIGINT;
            ALTER TABLE users RENAME COLUMN rank TO position;
            ALTER TABLE users DROP COLUMN name;
            ALTER TABLE logs ATTACH PARTITION logsold FOR VALUES FROM (1) TO (2);
            ALTER TYPE mood RENAME TO feeling;
            ALTER DOMAIN label RENAME TO title;
            """).withOverrides(Map.of());

        assertEquals(tableNames(created), tableNames(altered));
        assertEquals(storedTableNames(created), storedTableNames(altered));
        assertEquals(
            List.of("Active", "Totals"),
            altered.views().stream().map(View::name).toList()
        );
        assertEquals(
            List.of("active", "Totals"),
            altered.views().stream().map(View::sqlName).toList()
        );

        Schema renamed = parser.parse(altered, """
            ALTER TABLE users RENAME TO "People";
            ALTER TABLE "Orders" RENAME TO Purchases;
            ALTER TABLE logs RENAME TO Journal;
            """);

        assertEquals(List.of("People", "Purchases", "Journal", "LogsOld"), tableNames(renamed));
        assertEquals(List.of("People", "purchases", "journal", "logsold"), storedTableNames(renamed));
    }

    private static List<String> storedTableNames(Schema schema) {
        return schema.tables().stream().map(Table::sqlName).toList();
    }

    /**
     * An identity column may name its sequence itself, in every statement that
     * declares one. A sequence of another schema is no name of the modeled one.
     */
    @Test
    void shouldRecordTheSequenceAnIdentityColumnNames() {
        Schema schema = parser.parse("""
            CREATE TABLE users (
                id BIGINT GENERATED ALWAYS AS IDENTITY (SEQUENCE NAME user_numbers START 10),
                code BIGINT NOT NULL,
                other BIGINT GENERATED ALWAYS AS IDENTITY (SEQUENCE NAME audit.hidden)
            );
            ALTER TABLE users ADD COLUMN rank BIGINT
                GENERATED BY DEFAULT AS IDENTITY (SEQUENCE NAME public.ranks);
            ALTER TABLE users ALTER COLUMN code
                ADD GENERATED ALWAYS AS IDENTITY (SEQUENCE NAME codes);
            """);

        assertEquals(Set.of("user_numbers", "ranks", "codes"), schema.unmodeledRelations());
    }

    /**
     * The views and materialized views of the modeled namespace are recorded by
     * their name, their kind, and their defining query, from the words of the
     * statement that creates them, so that a query naming one reads the view.
     * The statement itself stays ignored: the tables and the enum types the
     * statements before it left are unchanged.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "CREATE VIEW active_users AS SELECT id FROM users;|active_users|false",
            "CREATE OR REPLACE VIEW active_users AS SELECT u.id FROM users u;|active_users|false",
            "CREATE RECURSIVE VIEW active_users (id) AS SELECT id FROM users;|active_users|false",
            "create or replace view Active_Users as select id from users;|Active_Users|false",
            "CREATE VIEW public.\"Active\" AS SELECT id FROM users;|Active|false",
            "CREATE MATERIALIZED VIEW user_totals AS SELECT id FROM users WITH NO DATA;"
                + "|user_totals|true",
            "CREATE MATERIALIZED VIEW IF NOT EXISTS user_totals AS SELECT id FROM users;"
                + "|user_totals|true"
        }
    )
    void shouldRecordTheViewsOfTheModeledNamespace(
        String statement,
        String name,
        boolean materialized
    ) {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied(statement);

        assertEquals(1, schema.views().size());

        View view = schema.views().get(0);

        assertEquals(name, view.name());
        assertEquals(materialized, view.materialized());
        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * A created view replaces a recorded view of the same name, compared
     * ignoring case, in its position, because PostgreSQL holds one relation of
     * a name at a time, and a view created after it was dropped is recorded
     * once.
     */
    @Test
    void shouldRecordOneViewPerName() {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied("""
            CREATE VIEW active_users AS SELECT id FROM users;
            CREATE VIEW recent_orders AS SELECT id FROM orders;
            CREATE MATERIALIZED VIEW ACTIVE_USERS AS SELECT id FROM users;
            DROP VIEW recent_orders;
            CREATE VIEW recent_orders AS SELECT id FROM orders;
            """);

        assertEquals(
            List.of("ACTIVE_USERS", "recent_orders"),
            viewNames(schema)
        );

        assertTrue(schema.views().get(0).materialized());
        assertFalse(schema.views().get(1).materialized());

        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * A {@code CREATE MATERIALIZED VIEW IF NOT EXISTS} of a recorded name keeps
     * the recorded view, as PostgreSQL keeps the relation it has, while every
     * other {@code CREATE} of a recorded name replaces it with its own
     * definition.
     */
    @Test
    void shouldKeepTheRecordedViewOfACreateIfNotExists() {
        Schema schema = applied("""
            CREATE MATERIALIZED VIEW user_totals AS SELECT id FROM users;
            CREATE MATERIALIZED VIEW IF NOT EXISTS user_totals AS SELECT email FROM users;
            CREATE VIEW active_users AS SELECT id FROM users;
            CREATE OR REPLACE VIEW active_users AS SELECT id, email FROM users;
            """);

        assertEquals(List.of("user_totals", "active_users"), viewNames(schema));
        assertEquals("SELECT id FROM users", schema.views().get(0).query());
        assertEquals("SELECT id, email FROM users", schema.views().get(1).query());
    }

    /**
     * A recorded view holds the text of its defining query, which is the text
     * after the {@code AS} that follows the view's name, its column list, and
     * the clauses PostgreSQL writes between them, without the trailing
     * {@code WITH CHECK OPTION} or {@code WITH [NO] DATA} clause and without
     * the statement separator.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "CREATE VIEW v AS SELECT id FROM users;|SELECT id FROM users",
            "CREATE VIEW v (ident) AS SELECT id FROM users;|SELECT id FROM users",
            "CREATE VIEW v WITH (security_barrier = true) AS SELECT id FROM users;"
                + "|SELECT id FROM users",
            "CREATE VIEW v AS SELECT id FROM users WITH CHECK OPTION;|SELECT id FROM users",
            "CREATE VIEW v AS SELECT id FROM users WITH CASCADED CHECK OPTION;"
                + "|SELECT id FROM users",
            "CREATE VIEW v AS SELECT id FROM users WITH LOCAL CHECK OPTION;"
                + "|SELECT id FROM users",
            "CREATE VIEW v AS SELECT id FROM users -- the identifiers|SELECT id FROM users",
            "CREATE MATERIALIZED VIEW v USING heap WITH (fillfactor = 70) TABLESPACE pg_default"
                + " AS SELECT id FROM users WITH NO DATA;|SELECT id FROM users",
            "CREATE MATERIALIZED VIEW v AS SELECT id FROM users WITH DATA;|SELECT id FROM users",
            "CREATE VIEW v AS SELECT id FROM users WHERE name = 'with no data';"
                + "|SELECT id FROM users WHERE name = 'with no data'"
        }
    )
    void shouldRecordTheDefiningQueryOfAView(String statement, String query) {
        Schema schema = applied(statement);

        assertEquals(1, schema.views().size());
        assertEquals(query, schema.views().get(0).query());
    }

    /**
     * A recorded view holds the column list written after its name, as the
     * statement writes it, and no name at all where the statement writes no
     * list.
     */
    @Test
    void shouldRecordTheColumnListOfAView() {
        Schema schema = applied("""
            CREATE VIEW listed (ident, "Label") AS SELECT id, name FROM users;
            CREATE VIEW unlisted AS SELECT id FROM users;
            CREATE MATERIALIZED VIEW counted (total) AS SELECT count(id) FROM users;
            """);

        assertEquals(List.of("ident", "\"Label\""), schema.views().get(0).columnNames());
        assertEquals(List.of(), schema.views().get(1).columnNames());
        assertEquals(List.of("total"), schema.views().get(2).columnNames());
    }

    /**
     * A recorded view holds the schema as it stood just before its own
     * statement, which is the schema PostgreSQL fixes its columns against, so a
     * table a later statement creates or alters is no part of it.
     */
    @Test
    void shouldRecordTheSchemaAViewWasCreatedAgainst() {
        Schema schema = applied("""
            CREATE VIEW active_users AS SELECT id FROM users;
            ALTER TABLE users ADD COLUMN active BOOLEAN NOT NULL;
            CREATE TABLE payments (id BIGINT NOT NULL);
            CREATE VIEW paid AS SELECT id FROM payments;
            """);

        Schema recorded = schema.views().get(0).schema();

        assertEquals(List.of("users", "orders"), tableNames(recorded));

        assertEquals(
            List.of("id", "email", "name"),
            table(recorded, "users").columns().stream()
                .map(Column::name)
                .toList()
        );

        assertEquals(
            List.of("users", "orders", "payments"),
            tableNames(schema.views().get(1).schema())
        );

        assertEquals(
            List.of("active_users"),
            viewNames(schema.views().get(1).schema()),
            "a view records the views recorded before it, so a view over a view resolves"
        );
    }

    /**
     * A view recorded before an {@code ALTER COLUMN ... DROP NOT NULL} of a
     * modeled table is marked as one whose columns are all nullable, while a
     * view recorded after that statement is not, and the recorded schema of
     * the marked view stays as it stood, with the column still non-null.
     */
    @Test
    void shouldMarkTheViewsRecordedBeforeADropNotNull() {
        Schema schema = applied("""
            CREATE VIEW early_users AS SELECT id, name FROM users;
            ALTER TABLE users ALTER COLUMN id DROP NOT NULL;
            CREATE VIEW later_users AS SELECT id FROM users;
            """);

        assertTrue(schema.views().get(0).columnsNullable());
        assertFalse(schema.views().get(1).columnsNullable());

        assertFalse(
            table(schema.views().get(0).schema(), "users").columns().get(0).nullable(),
            "the schema a view was recorded against stays as it stood"
        );

        assertTrue(table(schema, "users").columns().get(0).nullable());
    }

    /**
     * A view recorded before an enum type rename records that rename, and the
     * renames of several statements are recorded in their order, so a view
     * recorded between two of them records only the one stated after it. The
     * recorded schema of each view keeps the name the type had there.
     */
    @Test
    void shouldRecordTheEnumRenamesStatedAfterAView() {
        Schema schema = applied("""
            CREATE TYPE mood AS ENUM ('calm', 'tense');
            CREATE VIEW early_users AS SELECT id FROM users;
            ALTER TYPE mood RENAME TO feeling;
            CREATE VIEW middle_users AS SELECT id FROM users;
            ALTER TYPE feeling RENAME TO emotion;
            """);

        assertEquals(
            List.of(
                new View.EnumRename("mood", "feeling"),
                new View.EnumRename("feeling", "emotion")
            ),
            schema.views().get(0).enumRenames()
        );

        assertEquals(
            List.of(new View.EnumRename("feeling", "emotion")),
            schema.views().get(1).enumRenames()
        );

        List<String> labels = List.of("calm", "tense");

        assertEquals(
            List.of(new EnumType("mood", labels)),
            schema.views().get(0).schema().enums(),
            "the schema a view was recorded against stays as it stood"
        );

        assertEquals(
            List.of(new EnumType("feeling", labels)),
            schema.views().get(1).schema().enums()
        );

        assertEquals(List.of(new EnumType("emotion", labels)), schema.enums());
    }

    /**
     * A {@code CREATE RECURSIVE VIEW} is recorded as a recursive view, which
     * sqlcj does not analyze, and every other form is recorded as one it does.
     */
    @Test
    void shouldRecordWhetherAViewIsRecursive() {
        Schema schema = applied("""
            CREATE RECURSIVE VIEW chain (id) AS SELECT id FROM users;
            CREATE VIEW plain AS SELECT id FROM users;
            """);

        assertTrue(schema.views().get(0).recursive());
        assertEquals(List.of("id"), schema.views().get(0).columnNames());
        assertFalse(schema.views().get(1).recursive());
    }

    /**
     * A {@code DROP VIEW} removes every recorded name it states, of either
     * kind, and a name the schema records no view of is no failure, so a
     * history that drops a view it never created keeps loading.
     */
    @Test
    void shouldRemoveTheDroppedViews() {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied("""
            CREATE VIEW active_users AS SELECT id FROM users;
            CREATE MATERIALIZED VIEW user_totals AS SELECT id FROM users;
            CREATE VIEW recent_orders AS SELECT id FROM orders;
            CREATE MATERIALIZED VIEW order_totals AS SELECT id FROM orders;
            DROP VIEW IF EXISTS active_users, user_totals CASCADE;
            DROP MATERIALIZED VIEW order_totals;
            DROP VIEW missing_view;
            """);

        assertEquals(List.of("recent_orders"), viewNames(schema));
        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * A view of a schema sqlcj does not model and a temporary view, which
     * PostgreSQL holds outside the modeled namespace, are recorded nowhere, so
     * a query that names one keeps failing as a missing table.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE VIEW reporting.v AS SELECT id FROM users;",
            "CREATE OR REPLACE VIEW reporting.v AS SELECT id FROM users;",
            "CREATE MATERIALIZED VIEW reporting.v AS SELECT id FROM users;",
            "CREATE TEMP VIEW t AS SELECT id FROM users;",
            "CREATE TEMPORARY VIEW t AS SELECT id FROM users;"
        }
    )
    void shouldRecordNoViewOutsideTheModeledNamespace(String statement) {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied(statement);

        assertEquals(List.of(), schema.views());
        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * A statement sqlcj's parser cannot read at all is ignored like any parsed
     * statement outside the modeled forms, because it does not open as table or
     * type DDL and therefore cannot change what the schema models.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "DO $$ BEGIN RAISE NOTICE 'x'; END $$;",
            "DO $do$ BEGIN RAISE NOTICE 'x'; END $do$;",
            "DO LANGUAGE plpgsql $$ BEGIN END $$;",
            "DROP TYPE stage_setting;",
            "COMMENT ON TYPE stage_setting IS 'the setting';",
            "COMMENT ON INDEX users_email_idx IS 'the index';",
            "COMMENT ON FUNCTION touch() IS 'the trigger function';",
            "COMMENT ON SCHEMA public IS 'the schema';",
            "COMMENT ON EXTENSION pgcrypto IS 'the extension';",
            "COMMENT ON CONSTRAINT users_email_key ON users IS 'the constraint';",
            "SET search_path TO app, public;",
            "DROP POLICY users_owner ON users;",
            "VACUUM;",
            "VACUUM ANALYZE users;",
            "LOCK TABLE users IN ACCESS EXCLUSIVE MODE;",
            "BEGIN;",
            "COPY users (id, email) TO stdout;",
            "CREATE RULE users_nodelete AS ON DELETE TO users DO NOTHING;",
            "CREATE EVENT TRIGGER users_ddl ON ddl_command_start EXECUTE FUNCTION touch();",
            "CREATE FUNCTION one() RETURNS integer AS 'SELECT 1' LANGUAGE sql;",
            "CREATE PROCEDURE one() AS 'SELECT 1' LANGUAGE sql;",
            "CREATE FUNCTION two() RETURNS integer LANGUAGE sql RETURN 1;",
            "CREATE FUNCTION touch() RETURNS trigger AS $fn$BEGIN RETURN NEW; END$fn$ "
                + "LANGUAGE plpgsql;"
        }
    )
    void shouldIgnoreEveryUnreadableStatementThatIsNotTableOrTypeDdl(String statement) {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied(statement);

        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * An {@code ALTER TABLE} whose every top-level action states a deferred, an
     * unvalidated, an index-backed, or an exclusion constraint is accepted and
     * leaves the tables the statements before it left, because none of them can
     * change a modeled column. An {@code ALTER TABLE IF EXISTS} of a table the
     * schema does not model is ignored as well.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE users ADD CONSTRAINT users_excl EXCLUDE USING gist (id WITH =);",
            "ALTER TABLE users ADD EXCLUDE USING gist (id WITH =);",
            "ALTER TABLE users ADD CONSTRAINT users_key UNIQUE (id) "
                + "DEFERRABLE INITIALLY DEFERRED;",
            "ALTER TABLE users ADD UNIQUE (id) DEFERRABLE INITIALLY DEFERRED;",
            "ALTER TABLE users ADD CONSTRAINT users_key UNIQUE USING INDEX users_idx;",
            "ALTER TABLE users ADD PRIMARY KEY USING INDEX users_idx;",
            "ALTER TABLE orders ADD FOREIGN KEY (id) REFERENCES users (id) NOT VALID;",
            "ALTER TABLE users ADD CONSTRAINT users_check CHECK (id > 0) NOT VALID;",
            "ALTER TABLE users ADD CHECK (id > 0) NOT VALID;",
            "ALTER TABLE users ADD CHECK (id > 0);",
            "alter table users add check (id > 0) not valid;",
            "ALTER TABLE IF EXISTS ONLY payments ADD CHECK (id > 0);",
            "ALTER TABLE users ADD CHECK (id > 0), "
                + "ADD CONSTRAINT users_key UNIQUE (id) DEFERRABLE;"
        }
    )
    void shouldIgnoreTheAlterTableConstraintFormsThatCannotChangeAColumn(String statement) {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied(statement);

        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * An {@code ALTER TABLE} action PostgreSQL cannot read is rejected with
     * PostgreSQL's own reason, because the statement opens as table DDL of the
     * modeled schema.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "ALTER TABLE users ALTER id ADD GENERATED;|41",
            "ALTER TABLE users ALTER COLUMN id ADD GENERATED;|48"
        }
    )
    void shouldRejectAnAlterTableActionPostgresCannotRead(String statement, int column) {
        Schema schema = parser.parse(BASE_SCHEMA);

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, statement)
        );

        assertEquals(
            "syntax error at end of input at column %d".formatted(column),
            exception.getMessage()
        );
        assertEquals(1, exception.line());
    }

    /**
     * PostgreSQL reads the conversion expression of an
     * {@code ALTER COLUMN ... TYPE} as part of the same action, parenthesized or
     * not, so the new type ends at the {@code USING} the action writes and the
     * two spellings resolve the same type, a multi-word spelling included.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "ALTER TABLE users ALTER COLUMN id TYPE bigint USING id::bigint;|BIGINT",
            "ALTER TABLE users ALTER COLUMN id TYPE bigint USING (id::bigint);|BIGINT",
            "ALTER TABLE users ALTER COLUMN id TYPE timestamp with time zone "
                + "USING to_timestamp(id);|TIMESTAMP_WITH_TIME_ZONE",
            "ALTER TABLE users ALTER COLUMN id TYPE timestamp with time zone "
                + "USING (to_timestamp(id));|TIMESTAMP_WITH_TIME_ZONE",
            "ALTER TABLE users ALTER COLUMN id TYPE bigint "
                + "USING (CASE WHEN id > 0 THEN id ELSE 0 END);|BIGINT"
        }
    )
    void shouldResolveTheNewTypeOfAColumnBeforeItsUsingExpression(
        String statement,
        ColumnType expectedType
    ) {
        Schema schema = applied(statement);

        assertEquals(
            new Column("id", expectedType, false),
            table(schema, "users").columns().get(0)
        );
    }

    /**
     * A comma inside an array constructor belongs to the action that writes it,
     * as a comma inside parentheses does, so the action written after such a
     * default is the action PostgreSQL read there.
     */
    @Test
    void shouldReadTheActionAfterAnArrayConstructorDefault() {
        Schema schema = applied(
            "ALTER TABLE users ADD COLUMN tags text[] DEFAULT ARRAY['a','b'], "
                + "ADD COLUMN created_at timestamp with time zone;"
        );

        List<Column> columns = table(schema, "users").columns();

        assertEquals(
            new Column("tags", ColumnType.TEXT, true, null, null, true),
            columns.get(columns.size() - 2)
        );

        assertEquals(
            new Column("created_at", ColumnType.TIMESTAMP_WITH_TIME_ZONE, true),
            columns.get(columns.size() - 1)
        );
    }

    /**
     * {@code SET DATA TYPE} states the same command {@code TYPE} does and
     * retypes the column exactly as it does, in an action written after an
     * array constructor default as anywhere else.
     */
    @Test
    void shouldApplySetDataTypeAfterAnArrayConstructorDefault() {
        Schema schema = parser.parse(BASE_SCHEMA);

        Schema applied = parser.parse(
            schema,
            "ALTER TABLE users ADD COLUMN tags text[] DEFAULT ARRAY['a','b'], "
                + "ALTER COLUMN name SET DATA TYPE text;"
        );

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("email", ColumnType.VARCHAR, true),
                new Column("name", ColumnType.TEXT, true),
                new Column("tags", ColumnType.TEXT, true, null, null, true)
            ),
            table(applied, "users").columns()
        );
    }

    /**
     * A {@code SET DATA TYPE} resolves its new type by the same spelling rules
     * every declared type is read by, and the conversion expression written
     * after it belongs to the action rather than to the type.
     */
    @Test
    void shouldApplySetDataTypeWithAConversionExpression() {
        Schema schema = parser.parse(BASE_SCHEMA);

        Schema applied = parser.parse(
            schema,
            "ALTER TABLE users ALTER COLUMN name SET DATA TYPE varchar(10) USING name::text;"
        );

        assertEquals(
            new Column("name", ColumnType.VARCHAR, true),
            table(applied, "users").columns().get(2)
        );
    }

    /**
     * A {@code CREATE FOREIGN TABLE} states its columns as a
     * {@code CREATE TABLE} does, so the table it declares is modeled from them,
     * whatever server and options it names.
     */
    @Test
    void shouldModelTheColumnsOfACreateForeignTable() {
        Schema schema = parser.parse(
            "CREATE FOREIGN TABLE ft (id int NOT NULL, name text) "
                + "SERVER s OPTIONS (table_name 'x');"
        );

        assertEquals(List.of("ft"), tableNames(schema));

        assertEquals(
            List.of(
                new Column("id", ColumnType.INTEGER, false),
                new Column("name", ColumnType.TEXT, true)
            ),
            table(schema, "ft").columns()
        );
    }

    /**
     * A {@code DROP FOREIGN TABLE} is the inverse of the
     * {@code CREATE FOREIGN TABLE} a table was modeled from, so it removes that
     * table and frees its name for a later declaration.
     */
    @Test
    void shouldRemoveTheTableOfADroppedForeignTable() {
        Schema schema = parser.parse("""
            CREATE FOREIGN TABLE ft (id int NOT NULL) SERVER s;

            DROP FOREIGN TABLE ft;

            CREATE FOREIGN TABLE ft (label text) SERVER s OPTIONS (table_name 'x');
            """);

        assertEquals(List.of("ft"), tableNames(schema));

        assertEquals(
            List.of(new Column("label", ColumnType.TEXT, true)),
            table(schema, "ft").columns()
        );
    }

    /**
     * A {@code DROP FOREIGN TABLE} follows the rules of a {@code DROP TABLE}: a
     * name no earlier statement created fails, quoted as the statement writes
     * it, unless the statement declares {@code IF EXISTS}.
     */
    @Test
    void shouldDropAMissingForeignTableUnderTheDropTableRules() {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(schema, parser.parse(schema, "DROP FOREIGN TABLE IF EXISTS Missing;"));

        assertEquals(
            "Table not found in schema: Missing",
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, "DROP FOREIGN TABLE Missing;")
            )
                .getMessage()
        );
    }

    /**
     * A clause a column declaration writes after its type, {@code STORAGE},
     * {@code COMPRESSION}, and a foreign table's {@code OPTIONS} among them,
     * belongs to the declaration rather than to the type, whose own spelling
     * alone decides the type: a multi-word and an enum spelling read the same
     * way, in a {@code CREATE TABLE}, a {@code CREATE FOREIGN TABLE}, and an
     * {@code ADD COLUMN}.
     */
    @Test
    void shouldReadAColumnTypeWithoutTheClausesWrittenAfterIt() {
        Schema schema = parser.parse("""
            CREATE TYPE mood AS ENUM ('happy');

            CREATE TABLE created (
                plain      int STORAGE PLAIN,
                compressed text COMPRESSION pglz,
                stamped    timestamp with time zone STORAGE PLAIN,
                feeling    mood COMPRESSION pglz
            );

            CREATE FOREIGN TABLE imported (
                optioned int OPTIONS (column_name 'x') NOT NULL,
                stamped  timestamp with time zone OPTIONS (column_name 'y')
            ) SERVER s;

            ALTER TABLE created
                ADD COLUMN added int STORAGE PLAIN,
                ADD COLUMN added_stamp timestamp with time zone STORAGE PLAIN;
            """);

        assertEquals(
            List.of(
                new Column("plain", ColumnType.INTEGER, true),
                new Column("compressed", ColumnType.TEXT, true),
                new Column("stamped", ColumnType.TIMESTAMP_WITH_TIME_ZONE, true),
                new Column("feeling", ColumnType.ENUM, true, null, "mood"),
                new Column("added", ColumnType.INTEGER, true),
                new Column("added_stamp", ColumnType.TIMESTAMP_WITH_TIME_ZONE, true)
            ),
            table(schema, "created").columns()
        );

        assertEquals(
            List.of(
                new Column("optioned", ColumnType.INTEGER, false),
                new Column("stamped", ColumnType.TIMESTAMP_WITH_TIME_ZONE, true)
            ),
            table(schema, "imported").columns()
        );
    }

    /**
     * A type written with the {@code ARRAY} keyword, with or without a size, is
     * a one-dimensional array of its element type, exactly as {@code type[]} is,
     * in a column declaration and in a type change alike.
     */
    @Test
    void shouldMapATypeWrittenWithTheArrayKeywordAsAOneDimensionalArray() {
        Schema schema = parser.parse("""
            CREATE TABLE readings (
                plain  int ARRAY,
                sized  int ARRAY[3],
                single integer
            );

            ALTER TABLE readings ALTER COLUMN single TYPE int ARRAY;
            """);

        assertEquals(
            List.of(
                new Column("plain", ColumnType.INTEGER, true, null, null, true),
                new Column("sized", ColumnType.INTEGER, true, null, null, true),
                new Column("single", ColumnType.INTEGER, true, null, null, true)
            ),
            table(schema, "readings").columns()
        );
    }

    /**
     * A name a statement cannot resolve is quoted as the statement writes it,
     * because the parse tree reports only the name PostgreSQL would store, while
     * the name itself is still matched case-insensitively.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "ALTER TABLE users DROP COLUMN MissingCol;"
                + "|Column not found in table users: MissingCol",
            "ALTER TABLE Users ALTER COLUMN MissingCol SET NOT NULL;"
                + "|Column not found in table users: MissingCol",
            "ALTER TABLE users ALTER COLUMN MissingCol TYPE text;"
                + "|Column not found in table users: MissingCol",
            "ALTER TABLE users RENAME COLUMN MissingCol TO other;"
                + "|Column not found in table users: MissingCol",
            "ALTER TABLE users ADD PRIMARY KEY (MissingCol);"
                + "|Column not found in table users: MissingCol",
            "ALTER TABLE Payments RENAME TO Archive;"
                + "|Table not found in schema: Payments",
            "ALTER TABLE Payments SET SCHEMA archive;"
                + "|Table not found in schema: Payments",
            "DROP TABLE Payments;|Table not found in schema: Payments",
            "CREATE TABLE copy (LIKE Archive);|Table not found in schema: Archive",
            "ALTER TYPE Mood ADD VALUE 'x';|Type not found in schema: Mood",
            "ALTER TYPE Mood RENAME VALUE 'a' TO 'b';|Type not found in schema: Mood"
        }
    )
    void shouldQuoteTheWrittenNameOfAMissingObject(String statement, String message) {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(
            message,
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, statement)
            )
                .getMessage()
        );
    }

    /**
     * The written name is read from the token the grammar writes it at, so a
     * keyword of the statement, the altered table's own name, and a constraint's
     * name are never quoted in its place, however they are spelled.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '\'',
        value = {
            "ALTER TABLE users DROP COLUMN \"column\";"
                + "|Column not found in table users: column",
            "ALTER TABLE users ALTER \"alter\" SET NOT NULL;"
                + "|Column not found in table users: alter",
            "ALTER TABLE users ADD PRIMARY KEY (\"primary\");"
                + "|Column not found in table users: primary",
            "ALTER TABLE users RENAME COLUMN Users TO other;"
                + "|Column not found in table users: Users",
            "ALTER TABLE users ADD CONSTRAINT missingcol PRIMARY KEY (MissingCol);"
                + "|Column not found in table users: MissingCol",
            "DROP TABLE \"drop\";|Table not found in schema: drop",
            "DROP FOREIGN TABLE \"drop\";|Table not found in schema: drop"
        }
    )
    void shouldQuoteTheWrittenNameAtTheTokenTheGrammarWritesIt(
        String statement,
        String message
    ) {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(
            message,
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, statement)
            )
                .getMessage()
        );
    }

    /**
     * The identity form {@code pg_dump} writes for every identity column spans
     * several lines and names a sequence, and is ignored like the single-line
     * forms.
     */
    @Test
    void shouldIgnoreThePgDumpIdentityAlterTableAction() {
        Schema base = parser.parse(BASE_SCHEMA);

        Schema schema = applied("""
            ALTER TABLE ONLY public.users ALTER COLUMN id ADD GENERATED BY DEFAULT AS IDENTITY (
                SEQUENCE NAME public.users_id_seq
                START WITH 1
                INCREMENT BY 1
                NO MINVALUE
                NO MAXVALUE
                CACHE 1
            );
            """);

        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
    }

    /**
     * A {@code CREATE TYPE} that is not an enum is ignored rather than modeled,
     * so a column of that type is recorded with the canonical spelling of its
     * declared type, like a column of any type sqlcj cannot map.
     */
    @Test
    void shouldRecordAColumnOfAnIgnoredCompositeType() {
        Schema schema = parser.parse("""
            CREATE TYPE address AS (street TEXT, city TEXT);

            CREATE TABLE places (
                id       BIGINT NOT NULL,
                location address
            );
            """);

        assertTrue(schema.enums().isEmpty());

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("location", null, true, "ADDRESS")
            ),
            table(schema, "places").columns()
        );
    }

    /**
     * An {@code ALTER TABLE} action that states a constraint is accepted and
     * leaves the table unchanged, named or unnamed. An added {@code PRIMARY
     * KEY} marks the columns it lists non-null, which the key column of the
     * base schema already is, and records no constraint of its own.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE users ADD CONSTRAINT users_pkey PRIMARY KEY (id);",
            "ALTER TABLE users ADD PRIMARY KEY (id);",
            "ALTER TABLE users ADD CONSTRAINT users_email_key UNIQUE (email);",
            "ALTER TABLE users ADD UNIQUE (email);",
            "ALTER TABLE orders ADD CONSTRAINT orders_user_fk FOREIGN KEY (user_id) "
                + "REFERENCES users (id);",
            "ALTER TABLE orders ADD FOREIGN KEY (user_id) REFERENCES users (id);",
            "ALTER TABLE users ADD CONSTRAINT users_id_check CHECK (id > 0);",
            "ALTER TABLE users DROP CONSTRAINT users_email_key;",
            "ALTER TABLE users DROP CONSTRAINT IF EXISTS users_email_key;",
            "ALTER TABLE users RENAME CONSTRAINT users_email_key TO users_mail_key;"
        }
    )
    void shouldIgnoreConstraintAlterTableActions(String statement) {
        assertEquals(parser.parse(BASE_SCHEMA).tables(), applied(statement).tables());
    }

    /**
     * An added {@code PRIMARY KEY} whose columns the parser reads marks each of
     * them non-null, in its position, named or unnamed, and records no
     * constraint, because PostgreSQL sets {@code NOT NULL} on a key column.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE keys ADD PRIMARY KEY (id);",
            "ALTER TABLE keys ADD CONSTRAINT keys_pkey PRIMARY KEY (id);",
            "ALTER TABLE keys ADD CONSTRAINT keys_pkey PRIMARY KEY (\"id\");"
        }
    )
    void shouldMarkTheColumnsOfAnAddedPrimaryKeyNotNullable(String statement) {
        Schema schema = parser.parse(
            parser.parse("CREATE TABLE keys (id BIGINT, note TEXT);"),
            statement
        );

        Table keys = table(schema, "keys");

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("note", ColumnType.TEXT, true)
            ),
            keys.columns()
        );

        assertEquals(List.of(), keys.constraints());
    }

    /** An added composite key marks every column it lists. */
    @Test
    void shouldMarkEveryColumnOfAnAddedCompositeKeyNotNullable() {
        Schema schema = parser.parse(
            parser.parse("CREATE TABLE memberships (user_id BIGINT, group_id BIGINT, note TEXT);"),
            "ALTER TABLE memberships ADD PRIMARY KEY (user_id, group_id);"
        );

        assertEquals(
            List.of(
                new Column("user_id", ColumnType.BIGINT, false),
                new Column("group_id", ColumnType.BIGINT, false),
                new Column("note", ColumnType.TEXT, true)
            ),
            table(schema, "memberships").columns()
        );
    }

    /**
     * PostgreSQL leaves a key or identity column {@code NOT NULL} when its
     * constraint or its identity is dropped, so both actions stay ignored and
     * only a {@code DROP NOT NULL} makes such a column nullable again.
     */
    @Test
    void shouldKeepAKeyColumnNotNullableAfterItsKeyOrIdentityIsDropped() {
        Schema schema = parser.parse("""
            CREATE TABLE sessions (
                id   BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                note TEXT
            );

            ALTER TABLE sessions DROP CONSTRAINT sessions_pkey;
            ALTER TABLE sessions ALTER COLUMN id DROP IDENTITY;
            """);

        assertFalse(table(schema, "sessions").columns().get(0).nullable());

        assertTrue(
            table(
                parser.parse(schema, "ALTER TABLE sessions ALTER COLUMN id DROP NOT NULL;"),
                "sessions"
            )
                .columns()
                .get(0)
                .nullable()
        );
    }

    /**
     * An ignored constraint action still resolves its table, so an
     * {@code ALTER TABLE} of a table the schema does not model fails.
     */
    @Test
    void shouldReportTheMissingTableOfAnIgnoredConstraintAction() {
        assertEquals(
            "Table not found in schema: payments",
            failureMessage("ALTER TABLE payments ADD CONSTRAINT payments_pkey PRIMARY KEY (id);")
        );
    }

    /**
     * A modeled action beside an ignored constraint action of one
     * {@code ALTER TABLE} is still applied.
     */
    @Test
    void shouldApplyAModeledActionBesideAnIgnoredConstraintAction() {
        Schema schema = applied(
            "ALTER TABLE users ADD COLUMN age INTEGER, "
                + "ADD CONSTRAINT users_age_check CHECK (age > 0);"
        );

        Table users = table(schema, "users");

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("email", ColumnType.VARCHAR, true),
                new Column("name", ColumnType.VARCHAR, true),
                new Column("age", ColumnType.INTEGER, true)
            ),
            users.columns()
        );

        assertEquals(
            List.of(new Constraint(ConstraintType.UNIQUE, List.of("email"))),
            users.constraints()
        );
    }

    /**
     * A statement sqlcj rejects is reported in SQL terms, naming the statement
     * or the action, or stating PostgreSQL's own reason, and the line it begins
     * on, never a parser class.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "ALTER TABLE users ALTER COLUMN name SET DATA TYPE;"
                + "|syntax error at end of input at column 50",
            "ALTER TABLE users ADD COLUMN x int, SET SCHEMA archive;"
                + "|syntax error at or near \"SCHEMA\" at column 41",
            "ALTER TABLE users ALTER COLUMN name SET VISIBLE;"
                + "|syntax error at or near \"VISIBLE\" at column 41",
            "ALTER TABLE users ALTER COLUMN name SET FOO 1;"
                + "|syntax error at or near \"FOO\" at column 41",
            "ALTER TABLE users ALTER COLUMN name text;"
                + "|syntax error at or near \"text\" at column 37",
            "ALTER FOREIGN TABLE ft ADD COLUMN x integer;"
                + "|Unsupported schema statement: ALTER FOREIGN TABLE",
            "alter foreign table ft add column x integer;"
                + "|Unsupported schema statement: ALTER FOREIGN TABLE"
        }
    )
    void shouldRejectUnsupportedStatementsInSqlTerms(String statement, String message) {
        Schema schema = parser.parse(BASE_SCHEMA);

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, statement)
        );

        assertEquals(message, exception.getMessage());
        assertEquals(1, exception.line());
    }

    /**
     * A rejected {@code ALTER TABLE} action is reported at the line its own
     * statement begins on, after the ignored statements before it.
     */
    @Test
    void shouldReportTheLineOfARejectedAlterTableAction() {
        Schema schema = parser.parse(BASE_SCHEMA);

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, """
                ALTER TABLE users OWNER TO app;

                ALTER TABLE users ALTER COLUMN name SET VISIBLE;
                """)
        );

        assertEquals("syntax error at or near \"VISIBLE\" at column 41", exception.getMessage());
        assertEquals(3, exception.line());
    }

    /**
     * A function body that is not dollar-quoted ends at its own separator, so it
     * is ignored like any other function and the statements after it, including a
     * later dollar-quoted body, are applied.
     */
    @Test
    void shouldApplyTheStatementsAfterAFunctionBodyThatIsNotDollarQuoted() {
        Schema schema = parser.parse("""
            CREATE TABLE users (id BIGINT);
            CREATE FUNCTION one() RETURNS integer AS 'SELECT 1' LANGUAGE sql;
            CREATE TABLE later (id BIGINT);
            DROP TABLE users;
            CREATE FUNCTION touch() RETURNS trigger AS $$ BEGIN RETURN NEW; END; $$ LANGUAGE plpgsql;
            CREATE TABLE last (id BIGINT);
            """);

        assertEquals(List.of("later", "last"), tableNames(schema));
    }

    /**
     * The reported line is the line the rejected statement itself begins on,
     * even after comments that contain a statement separator and after a
     * multi-line dollar-quoted function body.
     */
    @Test
    void shouldReportTheLineOfARejectedStatementAfterCommentsAndAFunctionBody() {
        String sql = """
            -- a line comment with a ; separator
            /* a block comment
               with a ; separator */
            CREATE TABLE tags (
                id BIGINT NOT NULL
            );

            CREATE OR REPLACE FUNCTION touch() RETURNS trigger AS $$
            BEGIN
                RETURN NEW;
            END;
            $$ LANGUAGE plpgsql;

            -- another ; separator
            ALTER FOREIGN TABLE tags ADD COLUMN label TEXT;
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals("Unsupported schema statement: ALTER FOREIGN TABLE", exception.getMessage());
        assertEquals(15, exception.line());
    }

    /**
     * An {@code ALTER COLUMN} action PostgreSQL rejects is reported with
     * PostgreSQL's own reason at the line and column of the file it stands at,
     * after the ignored statements before it.
     */
    @Test
    void shouldRejectAnUnreadableAlterColumnActionAtItsFileLineAndColumn() {
        Schema schema = parser.parse(BASE_SCHEMA);

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, """
                CREATE INDEX users_email_idx ON users (email);

                ALTER TABLE users ALTER COLUMN name SET VISIBLE;
                """)
        );

        assertEquals("syntax error at or near \"VISIBLE\" at column 41", exception.getMessage());
        assertEquals(3, exception.line());
    }

    /**
     * An ignored action beside a rejected one does not make the statement
     * accepted, and the rejection stands at the column of the file the rejected
     * action stands at.
     */
    @Test
    void shouldRejectAnUnreadableAlterTableActionBesideAnIgnoredOne() {
        Schema schema = parser.parse(BASE_SCHEMA);

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(
                schema,
                "CREATE INDEX users_email_idx ON users (email); "
                    + "ALTER TABLE users ALTER COLUMN name SET VISIBLE, "
                    + "ADD CHECK (id > 0);\n"
            )
        );

        assertEquals("syntax error at or near \"VISIBLE\" at column 88", exception.getMessage());
        assertEquals(1, exception.line());
    }

    /** An unreadable {@code CREATE TYPE} is rejected at its file position too. */
    @Test
    void shouldRejectAnUnreadableCreateTypeAtItsFileLineAndColumn() {
        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse("""
                CREATE TABLE payments (id BIGINT NOT NULL);

                CREATE TYPE pair AS (a int, b);
                """)
        );

        assertEquals(
            "syntax error at or near \")\" at column 30",
            exception.getMessage()
        );
        assertEquals(3, exception.line());
    }

    /**
     * Each statement is parsed alone, so the statements before and after an
     * unreadable one are applied. A dollar-quoted body is kept whole whether its
     * delimiter is tagged or not, and whether the tag is glued to the body or
     * not, so DDL the body states is not modeled and a {@code DROP TABLE} it
     * states drops nothing.
     */
    @Test
    void shouldApplyTheStatementsAroundUnreadableOnesAndNotModelDdlInsideABody() {
        Schema schema = parser.parse("""
            CREATE TABLE users (id BIGINT NOT NULL);
            DO $$ BEGIN RAISE NOTICE 'start'; END $$;
            DO $do$ BEGIN RAISE NOTICE 'tagged'; END $do$;
            CREATE FUNCTION touch() RETURNS trigger AS $fn$BEGIN
                CREATE TABLE glued_inner (id BIGINT);
            END$fn$ LANGUAGE plpgsql;
            CREATE FUNCTION bump() RETURNS integer AS $body$
            BEGIN
                CREATE TABLE tagged_inner (id BIGINT);
                DROP TABLE users;
                RETURN 1;
            END
            $body$ LANGUAGE plpgsql;
            COMMENT ON TYPE stage_setting IS 'ignored';
            CREATE TABLE orders (id BIGINT NOT NULL);
            """);

        assertEquals(List.of("users", "orders"), tableNames(schema));
    }

    /**
     * A rejected statement keeps its own line after a blanked psql meta-command
     * line, unreadable statements, and a multi-line tagged body, each of which
     * the schema source keeps its line numbering through.
     */
    @Test
    void shouldReportTheLineOfARejectedStatementAfterUnreadableOnesAndATaggedBody() {
        String sql = """
            \\restrict aBcD1234
            CREATE TABLE users (id BIGINT NOT NULL);
            DO $$ BEGIN RAISE NOTICE 'start'; END $$;
            CREATE FUNCTION bump() RETURNS integer AS $body$
            BEGIN
                CREATE TABLE tagged_inner (id BIGINT);
                RETURN 1;
            END
            $body$ LANGUAGE plpgsql;
            COMMENT ON TYPE stage_setting IS 'ignored';
            ALTER FOREIGN TABLE users ADD COLUMN label TEXT;
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals("Unsupported schema statement: ALTER FOREIGN TABLE", exception.getMessage());
        assertEquals(11, exception.line());
    }

    /**
     * A psql meta-command line, which recent {@code pg_dump} releases write
     * around the dumped statements, is skipped rather than lexed, because its
     * first character is a lexical error.
     */
    @Test
    void shouldSkipPsqlMetaCommandLines() {
        Schema schema = parser.parse("""
            \\restrict aBcD1234

            CREATE TABLE users (
                id BIGINT NOT NULL
            );

            \\unrestrict aBcD1234
            """);

        assertEquals(List.of("users"), tableNames(schema));

        assertEquals(
            List.of(new Column("id", ColumnType.BIGINT, false)),
            table(schema, "users").columns()
        );
    }

    /**
     * The undo section of a MyBatis Migrations script, which MyBatis reads no
     * part of, states nothing, so the {@code DROP TABLE} that undoes the
     * migration leaves the created table in the schema.
     */
    @Test
    void shouldEndASchemaSourceAtTheMyBatisUndoMarker() {
        Schema schema = parser.parse("""
            CREATE TABLE shelves (
                shelf_id BIGINT NOT NULL
            );

            -- //@UNDO

            DROP TABLE shelves;
            """);

        assertEquals(List.of("shelves"), tableNames(schema));

        assertEquals(
            List.of(new Column("shelf_id", ColumnType.BIGINT, false)),
            table(schema, "shelves").columns()
        );
    }

    /**
     * Each line MyBatis Migrations reads as its undo marker ends the schema
     * source, by MyBatis's own rule: a comment opened by {@code --} or
     * {@code //}, then {@code //}, then {@code @UNDO}, with spaces and tabs
     * between the parts and any text after them.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "-- //@UNDO",
            "--//@UNDO",
            "-- // @UNDO",
            "-- //  @UNDO",
            "\t-- //@UNDO undo the migration",
            "// //@UNDO",
            "-- //@UNDOING"
        }
    )
    void shouldEndASchemaSourceAtEachLineMyBatisReadsAsItsUndoMarker(String marker) {
        Schema schema = parser.parse(
            """
                CREATE TABLE shelves (shelf_id BIGINT NOT NULL);
                %s
                DROP TABLE shelves;
                """
                .formatted(marker)
        );

        assertEquals(List.of("shelves"), tableNames(schema));
    }

    /**
     * A line MyBatis Migrations does not read as its undo marker is an ordinary
     * SQL comment, so the statements after it are applied.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "-- //@undo",
            "-- @UNDO",
            "--- //@UNDO",
            "-- / /@UNDO",
            "/* -- //@UNDO */"
        }
    )
    void shouldApplyTheStatementsAfterALineThatIsNotTheUndoMarker(String line) {
        Schema schema = parser.parse(
            """
                CREATE TABLE shelves (shelf_id BIGINT NOT NULL);
                %s
                DROP TABLE shelves;
                """
                .formatted(line)
        );

        assertEquals(List.of(), tableNames(schema));
    }

    /**
     * The undo marker is found on a line ended by {@code \r\n} as well, because
     * the line breaks are the ones the splitter counts.
     */
    @Test
    void shouldEndACarriageReturnSchemaSourceAtTheUndoMarker() {
        Schema schema = parser.parse(
            "CREATE TABLE shelves (shelf_id BIGINT NOT NULL);\r\n"
                + "-- //@UNDO\r\n"
                + "DROP TABLE shelves;\r\n"
        );

        assertEquals(List.of("shelves"), tableNames(schema));
    }

    /**
     * A statement sqlcj cannot read is not reported when it stands in the undo
     * section, because no part of that section is read.
     */
    @Test
    void shouldNotRejectAnUnreadableStatementAfterTheUndoMarker() {
        Schema schema = parser.parse("""
            CREATE TABLE shelves (shelf_id BIGINT NOT NULL);
            -- //@UNDO
            ALTER FOREIGN TABLE shelves ADD COLUMN label TEXT;
            """);

        assertEquals(List.of("shelves"), tableNames(schema));
    }

    /**
     * A statement sqlcj cannot read before the undo marker is still rejected at
     * its own line, because ending the source keeps every earlier position.
     */
    @Test
    void shouldRejectAnUnreadableStatementBeforeTheUndoMarkerAtItsOwnLine() {
        String sql = """
            CREATE TABLE shelves (shelf_id BIGINT NOT NULL);
            ALTER FOREIGN TABLE shelves ADD COLUMN label TEXT;
            -- //@UNDO
            DROP TABLE shelves;
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals("Unsupported schema statement: ALTER FOREIGN TABLE", exception.getMessage());
        assertEquals(2, exception.line());
    }

    /**
     * The changelog script MyBatis Migrations' {@code migrate init} writes
     * states nothing about the schema, so it leaves the tables it is applied to
     * untouched: its table is named by a variable alone, so the
     * {@code CREATE TABLE} that creates it and the {@code ALTER TABLE} that
     * adds its primary key are both ignored, and the {@code DROP TABLE} that
     * undoes them stands in the undo section, which is never read.
     */
    @Test
    void shouldApplyNothingOfTheMyBatisChangelogScript() {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(
            schema,
            parser.parse(schema, """
                -- // Create Changelog

                -- Default DDL for changelog table that will keep
                -- a record of the migrations that have been run.

                -- You can modify this to suit your database before
                -- running your first migration.

                -- Be sure that ID and DESCRIPTION fields exist in
                -- BigInteger and String compatible fields respectively.

                CREATE TABLE ${changelog} (
                ID NUMERIC(20,0) NOT NULL,
                APPLIED_AT VARCHAR(25) NOT NULL,
                DESCRIPTION VARCHAR(255) NOT NULL
                );

                ALTER TABLE ${changelog}
                ADD CONSTRAINT PK_${changelog}
                PRIMARY KEY (id);

                -- //@UNDO

                DROP TABLE ${changelog};
                """)
        );
    }

    /**
     * Every other statement that names a variable keeps the behavior it has
     * today, because the rule covers the changelog script's two statements
     * alone: an added column, an added column written beside an added
     * constraint, a variable schema, a variable in part of the name, and a
     * {@code DROP TABLE} are each still rejected, with PostgreSQL's own reason
     * for the variable it cannot read.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "ALTER TABLE ${changelog} ADD COLUMN note TEXT; "
                + "| org.sqlcj.schema.parser.SchemaParseException",
            "ALTER TABLE ${changelog} ADD CONSTRAINT pk PRIMARY KEY (id), ADD COLUMN note TEXT; "
                + "| org.sqlcj.schema.parser.SchemaParseException",
            "CREATE TABLE ${schema}.audit (id INT); "
                + "| org.sqlcj.schema.parser.SchemaParseException",
            "CREATE TABLE audit_${suffix} (id INT); "
                + "| org.sqlcj.schema.parser.SchemaParseException",
            "DROP TABLE ${changelog}; "
                + "| org.sqlcj.schema.parser.SchemaParseException"
        }
    )
    void shouldRejectEveryOtherStatementThatNamesAVariable(
        String statement,
        Class<? extends Throwable> expectedFailure
    ) {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertThrows(expectedFailure, () -> parser.parse(schema, statement));
    }

    /**
     * A statement PostgreSQL rejects that opens as neither table, type, nor
     * domain DDL is ignored, so a migration history that carries a tool's
     * placeholder, such as the role name of a {@code GRANT}, keeps loading.
     */
    @Test
    void shouldIgnoreAStatementWithAVariableThatIsNotTableOrTypeDdl() {
        Schema base = parser.parse(BASE_SCHEMA);
        Schema schema = applied("GRANT USAGE ON SCHEMA app TO ${app_user};");

        assertEquals(base.tables(), schema.tables());
        assertEquals(base.enums(), schema.enums());
        assertEquals(base.views(), schema.views());
    }

    /**
     * PostgreSQL counts the position of a failure in the bytes of the source as
     * UTF-8, so a statement with non-ASCII letters before the failure, a
     * non-BMP character among them, is still reported at the line and the
     * column the user wrote it at.
     */
    @Test
    void shouldReportASchemaSyntaxErrorAfterNonAsciiCharactersAtItsWrittenPosition() {
        String sql = """
            CREATE TABLE notes (id BIGINT NOT NULL);

            CREATE TYPE "\u00e9\u20ac\ud834\udd1e" AS (a int, b);
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals("syntax error at or near \")\" at column 32", exception.getMessage());
        assertEquals(3, exception.line());

        assertEquals(
            ')',
            sql.lines().toList().get(2).charAt(31),
            "column 32 of the written line holds the token the message names"
        );
    }

    /**
     * A tagged dollar-quoted body that is never closed fails the schema source
     * at the delimiter that opened it, because everything after it would belong
     * to that body.
     */
    @Test
    void shouldRejectAnUnterminatedDollarQuotedBody() {
        String sql = """
            CREATE TABLE users (id BIGINT NOT NULL);
            CREATE FUNCTION bump() RETURNS integer AS $body$
            BEGIN
                RETURN 1;
            END;
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals(
            "unterminated dollar-quoted string at or near "
                + "\"$body$\\nBEGIN\\n    RETURN 1;\\nEND;\\n\" at column 43",
            exception.getMessage()
        );
        assertEquals(2, exception.line());
    }

    /**
     * Each source is applied to the schema the previous ones left, and leaves
     * their schema untouched.
     */
    @Test
    void shouldComposeTheSchemaOfSeveralParsedSources() {
        Schema first = parser.parse("""
            CREATE TABLE users (
                id BIGINT NOT NULL
            );
            """);

        Schema second = parser.parse(
            first,
            "ALTER TABLE users ADD COLUMN name VARCHAR(255);"
        );

        Schema third = parser.parse(second, "ALTER TABLE users RENAME TO people;");

        assertEquals(List.of("people"), tableNames(third));

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("name", ColumnType.VARCHAR, true)
            ),
            third.tables().get(0).columns()
        );

        assertEquals(List.of("users"), tableNames(first));

        assertEquals(
            List.of(new Column("id", ColumnType.BIGINT, false)),
            first.tables().get(0).columns()
        );
    }

    @Test
    void shouldAppendAddedColumnsTypedLikeCreateTableColumns() {
        Schema schema = applied("""
            ALTER TABLE users ADD COLUMN created_at TIMESTAMPTZ NOT NULL;
            ALTER TABLE users ADD COLUMN revision SERIAL;
            ALTER TABLE users ADD COLUMN metadata XML;
            ALTER TABLE users ADD COLUMN tags varchar(20)[];
            """);

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("email", ColumnType.VARCHAR, true),
                new Column("name", ColumnType.VARCHAR, true),
                new Column("created_at", ColumnType.TIMESTAMP_WITH_TIME_ZONE, false),
                new Column("revision", ColumnType.INTEGER, false),
                new Column("metadata", null, true, "XML"),
                new Column("tags", ColumnType.VARCHAR, true, null, null, true)
            ),
            table(schema, "users").columns()
        );
    }

    @Test
    void shouldRecordTheColumnConstraintsOfAnAddedColumn() {
        Schema schema = applied("""
            ALTER TABLE orders ADD COLUMN code VARCHAR(32) UNIQUE;
            ALTER TABLE orders ADD COLUMN reference BIGINT PRIMARY KEY;
            """);

        assertEquals(
            List.of(
                new Constraint(ConstraintType.UNIQUE, List.of("code")),
                new Constraint(ConstraintType.PRIMARY_KEY, List.of("reference"))
            ),
            table(schema, "orders").constraints()
        );
    }

    /**
     * An added column is typed exactly as a {@code CREATE TABLE} column of the
     * same declaration, so an added key or identity column is non-null without
     * stating {@code NOT NULL}.
     */
    @Test
    void shouldModelAnAddedKeyOrIdentityColumnAsNotNullable() {
        Schema schema = applied("""
            ALTER TABLE orders ADD COLUMN reference BIGINT PRIMARY KEY;
            ALTER TABLE orders ADD COLUMN sequence BIGINT GENERATED ALWAYS AS IDENTITY;
            ALTER TABLE orders ADD COLUMN note TEXT;
            """);

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("user_id", ColumnType.BIGINT, false),
                new Column("reference", ColumnType.BIGINT, false),
                new Column("sequence", ColumnType.BIGINT, false),
                new Column("note", ColumnType.TEXT, true)
            ),
            table(schema, "orders").columns()
        );
    }

    @Test
    void shouldDropColumnAndTheConstraintsThatListIt() {
        Schema schema = applied("ALTER TABLE users DROP COLUMN email;");

        Table users = table(schema, "users");

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("name", ColumnType.VARCHAR, true)
            ),
            users.columns()
        );

        assertTrue(users.constraints().isEmpty());
    }

    @Test
    void shouldRenameColumnInItsPositionAndInItsConstraints() {
        Schema schema = applied(
            "ALTER TABLE users RENAME COLUMN email TO \"Email Address\";"
        );

        Table users = table(schema, "users");

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("Email Address", ColumnType.VARCHAR, true),
                new Column("name", ColumnType.VARCHAR, true)
            ),
            users.columns()
        );

        assertEquals(
            List.of(
                new Constraint(ConstraintType.UNIQUE, List.of("Email Address"))
            ),
            users.constraints()
        );
    }

    @Test
    void shouldRenameTableInItsPosition() {
        Schema schema = applied("ALTER TABLE users RENAME TO \"people\";");

        assertEquals(List.of("people", "orders"), tableNames(schema));

        Table people = table(schema, "people");

        assertEquals(3, people.columns().size());

        assertEquals(
            List.of(new Constraint(ConstraintType.UNIQUE, List.of("email"))),
            people.constraints()
        );
    }

    /**
     * A type change states no nullability, so the column keeps the nullability
     * it had, whether its new type is mapped or recorded.
     */
    @Test
    void shouldChangeColumnTypeInItsPositionKeepingItsNullability() {
        Schema schema = applied("""
            ALTER TABLE users ALTER COLUMN id TYPE INT4;
            ALTER TABLE users ALTER COLUMN email TYPE XML;
            """);

        assertEquals(
            List.of(
                new Column("id", ColumnType.INTEGER, false),
                new Column("email", null, true, "XML"),
                new Column("name", ColumnType.VARCHAR, true)
            ),
            table(schema, "users").columns()
        );
    }

    @Test
    void shouldChangeARecordedColumnTypeBackToAMappedType() {
        Schema schema = applied("""
            ALTER TABLE users ALTER COLUMN name TYPE XML;
            ALTER TABLE users ALTER COLUMN name SET NOT NULL;
            ALTER TABLE users ALTER COLUMN name TYPE TEXT;
            """);

        assertEquals(
            new Column("name", ColumnType.TEXT, false),
            table(schema, "users").columns().get(2)
        );
    }

    @Test
    void shouldSetAndDropColumnNullability() {
        Schema schema = applied("""
            ALTER TABLE users ALTER COLUMN name SET NOT NULL;
            ALTER TABLE users ALTER COLUMN id DROP NOT NULL;
            """);

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, true),
                new Column("email", ColumnType.VARCHAR, true),
                new Column("name", ColumnType.VARCHAR, false)
            ),
            table(schema, "users").columns()
        );
    }

    @Test
    void shouldApplyTheActionsOfOneAlterTableInOrder() {
        Schema schema = applied("""
            ALTER TABLE users
                DROP COLUMN email,
                ADD COLUMN status VARCHAR(32) NOT NULL,
                ALTER COLUMN name SET NOT NULL,
                ALTER COLUMN id TYPE INT4;
            """);

        Table users = table(schema, "users");

        assertEquals(
            List.of(
                new Column("id", ColumnType.INTEGER, false),
                new Column("name", ColumnType.VARCHAR, false),
                new Column("status", ColumnType.VARCHAR, false)
            ),
            users.columns()
        );

        assertTrue(users.constraints().isEmpty());
    }

    @Test
    void shouldDropEveryTableOfOneDropStatement() {
        Schema schema = applied("DROP TABLE orders, users;");

        assertTrue(schema.tables().isEmpty());
    }

    @Test
    void shouldIgnoreCreateTableIfNotExistsForAnExistingTable() {
        Schema schema = applied("""
            CREATE TABLE IF NOT EXISTS users (
                other BIGINT NOT NULL
            );
            """);

        assertEquals(List.of("users", "orders"), tableNames(schema));

        assertEquals(3, table(schema, "users").columns().size());
    }

    @Test
    void shouldIgnoreAddColumnIfNotExistsForAnExistingColumn() {
        Schema schema = applied("ALTER TABLE users ADD COLUMN IF NOT EXISTS name TEXT;");

        Table users = table(schema, "users");

        assertEquals(3, users.columns().size());

        assertEquals(
            new Column("name", ColumnType.VARCHAR, true),
            users.columns().get(2)
        );
    }

    @Test
    void shouldIgnoreDropTableIfExistsForAMissingTable() {
        Schema schema = applied("DROP TABLE IF EXISTS payments, orders;");

        assertEquals(List.of("users"), tableNames(schema));
    }

    @Test
    void shouldIgnoreAlterTableIfExistsForAMissingTable() {
        Schema schema = applied(
            "ALTER TABLE IF EXISTS payments ADD COLUMN total DECIMAL(10, 2);"
        );

        assertEquals(parser.parse(BASE_SCHEMA).tables(), schema.tables());
    }

    @Test
    void shouldIgnoreDropColumnIfExistsForAMissingColumn() {
        Schema schema = applied("ALTER TABLE users DROP COLUMN IF EXISTS nickname;");

        Table users = table(schema, "users");

        assertEquals(3, users.columns().size());

        assertEquals(
            List.of(new Constraint(ConstraintType.UNIQUE, List.of("email"))),
            users.constraints()
        );
    }

    /**
     * {@code ALTER TABLE IF EXISTS} covers only the table, so a missing column
     * of an existing table still fails.
     */
    @Test
    void shouldReportTheMissingColumnOfAnAlterTableIfExists() {
        assertEquals(
            "Column not found in table users: nickname",
            failureMessage("ALTER TABLE IF EXISTS users DROP COLUMN nickname;")
        );
    }

    @Test
    void shouldMatchTableAndColumnNamesCaseInsensitively() {
        Schema schema = applied("""
            ALTER TABLE USERS ALTER COLUMN NAME SET NOT NULL;
            ALTER TABLE Users RENAME COLUMN Email TO Mail;
            DROP TABLE Orders;
            """);

        assertEquals(List.of("users"), tableNames(schema));

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column(
                    "Mail",
                    ColumnType.VARCHAR,
                    true,
                    null,
                    null,
                    false,
                    false,
                    "mail"
                ),
                new Column("name", ColumnType.VARCHAR, false)
            ),
            table(schema, "users").columns(),
            "an undelimited rename stores the folded name"
        );
    }

    /**
     * Beside the name sqlcj knows a column by, which every generated name is
     * derived from, each column carries the name PostgreSQL stores for it: an
     * undelimited declaration folded to lower case, and a delimited one as it
     * is written, whatever letters, spaces, or keywords it holds.
     */
    @Test
    void shouldStoreTheFoldedNameOfEachCreatedColumn() {
        Schema schema = parser.parse("""
            CREATE TABLE "Items" (
                Mixed       BIGINT NOT NULL,
                "Delimited" VARCHAR(255),
                "two words" VARCHAR(255),
                "select"    BOOLEAN
            );
            """);

        assertEquals(
            List.of("Mixed", "Delimited", "two words", "select"),
            columnNames(schema, "Items")
        );

        assertEquals(
            List.of("mixed", "Delimited", "two words", "select"),
            columnSqlNames(schema, "Items")
        );
    }

    @Test
    void shouldStoreTheFoldedNameOfAnAddedColumn() {
        Schema schema = applied("""
            ALTER TABLE users ADD COLUMN Nickname VARCHAR(255);
            ALTER TABLE users ADD COLUMN "Handle" VARCHAR(255);
            """);

        assertEquals(
            List.of("id", "email", "name", "Nickname", "Handle"),
            columnNames(schema, "users")
        );

        assertEquals(
            List.of("id", "email", "name", "nickname", "Handle"),
            columnSqlNames(schema, "users")
        );
    }

    @Test
    void shouldStoreTheFoldedNameOfARenamedColumn() {
        Schema schema = applied("""
            ALTER TABLE users RENAME COLUMN email TO Mail;
            ALTER TABLE users RENAME COLUMN name TO "Full Name";
            """);

        assertEquals(
            List.of("id", "Mail", "Full Name"),
            columnNames(schema, "users")
        );

        assertEquals(
            List.of("id", "mail", "Full Name"),
            columnSqlNames(schema, "users")
        );
    }

    /**
     * A statement that changes a column in its position keeps the name
     * PostgreSQL stores for it, because none of them renames the column: a
     * type change, a nullability change, and a rename of the column's enum
     * type alike.
     */
    @Test
    void shouldKeepTheStoredNameOfEachChangedColumn() {
        Schema schema = parser.parse(
            parser.parse(
                enumSchema(),
                """
                    CREATE TABLE Notes (
                        Body    VARCHAR(255),
                        Feeling stage_setting NOT NULL,
                        Amount  INTEGER
                    );
                    """
            ),
            """
                ALTER TABLE Notes ALTER COLUMN Body TYPE TEXT;
                ALTER TABLE Notes ALTER COLUMN Amount SET NOT NULL;
                ALTER TABLE Notes ALTER COLUMN Feeling DROP NOT NULL;
                ALTER TYPE stage_setting RENAME TO Stage_Mood;
                """
        );

        assertEquals(
            List.of(
                new Column(
                    "Body",
                    ColumnType.TEXT,
                    true,
                    null,
                    null,
                    false,
                    false,
                    "body"
                ),
                new Column(
                    "Feeling",
                    ColumnType.ENUM,
                    true,
                    null,
                    "Stage_Mood",
                    false,
                    false,
                    "feeling"
                ),
                new Column(
                    "Amount",
                    ColumnType.INTEGER,
                    false,
                    null,
                    null,
                    false,
                    false,
                    "amount"
                )
            ),
            table(schema, "Notes").columns()
        );
    }

    @Test
    void shouldReportTheMissingTableOfAStatement() {
        assertEquals(
            "Table not found in schema: payments",
            failureMessage("ALTER TABLE payments ADD COLUMN total DECIMAL(10, 2);")
        );

        assertEquals(
            "Table not found in schema: payments",
            failureMessage("DROP TABLE payments;")
        );
    }

    @Test
    void shouldReportTheMissingColumnOfAnAlterTableAction() {
        assertEquals(
            "Column not found in table users: nickname",
            failureMessage("ALTER TABLE users DROP COLUMN nickname;")
        );

        assertEquals(
            "Column not found in table users: nickname",
            failureMessage("ALTER TABLE users RENAME COLUMN nickname TO handle;")
        );

        assertEquals(
            "Column not found in table users: nickname",
            failureMessage("ALTER TABLE users ALTER COLUMN nickname TYPE TEXT;")
        );

        assertEquals(
            "Column not found in table users: nickname",
            failureMessage("ALTER TABLE users ALTER COLUMN nickname SET NOT NULL;")
        );

        assertEquals(
            "Column not found in table users: nickname",
            failureMessage("ALTER TABLE users ALTER COLUMN nickname DROP NOT NULL;")
        );

        assertEquals(
            "Column not found in table users: nickname",
            failureMessage("ALTER TABLE users ADD PRIMARY KEY (nickname);")
        );
    }

    @Test
    void shouldReportAStatementThatRepeatsATableName() {
        assertEquals(
            "Table already exists in schema: users",
            failureMessage("""
                CREATE TABLE users (
                    id BIGINT NOT NULL
                );
                """)
        );

        assertEquals(
            "Table already exists in schema: orders",
            failureMessage("ALTER TABLE users RENAME TO orders;")
        );
    }

    @Test
    void shouldReportAStatementThatRepeatsAColumnName() {
        assertEquals(
            "Column already exists in table users: name",
            failureMessage("ALTER TABLE users ADD COLUMN name TEXT;")
        );

        assertEquals(
            "Column already exists in table users: name",
            failureMessage("ALTER TABLE users RENAME COLUMN email TO name;")
        );

        assertEquals(
            "Column already exists in table people: name",
            failureMessage("""
                CREATE TABLE people (
                    name TEXT,
                    name VARCHAR(255)
                );
                """)
        );
    }

    @Test
    void shouldReportSyntaxFailureWithItsReasonAndLocation() {
        String sql = """
            CREATE TABLE users (
             id BIGINT NOT NULL,
             name VARCHAR(255)
            ;
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals(
            "syntax error at or near \";\" at column 1",
            exception.getMessage()
        );
        assertEquals(4, exception.line());
    }

    /**
     * A syntax failure at the end of input has no token to quote, so the reason
     * states the end of input, at the position the input ended at.
     */
    @Test
    void shouldReportSyntaxFailureAtEndOfInputWithItsLocation() {
        String sql = """
            CREATE TABLE users (
             id BIGINT NOT NULL,
             name VARCHAR(255)
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals(
            "syntax error at end of input at column 1",
            exception.getMessage()
        );
        assertEquals(4, exception.line());
    }

    /**
     * A failure PostgreSQL's scanner states, such as an unterminated string
     * literal, is reported with PostgreSQL's own wording at the position in the
     * file it stopped at, and never names a parser class.
     */
    @Test
    void shouldReportLexicalFailureWithoutExceptionClassNames() {
        String sql = """
            CREATE TABLE users (
             id BIGINT NOT NULL,
             name VARCHAR(255) DEFAULT 'x);
            """;

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );

        assertEquals(
            "unterminated quoted string at or near \"'x);\\n\" at column 28",
            exception.getMessage()
        );
        assertEquals(3, exception.line());
        assertFalse(exception.getMessage().contains("org.sqlcj.pgparser"));
    }

    /**
     * A single-file schema of the kind published sqlc examples use loads whole:
     * its indexes and dollar-quoted function are accepted and ignored, its enum
     * type is modeled together with the column that names it, and its array
     * column is recorded as unsupported.
     */
    @Test
    void shouldLoadASingleFileSchemaWithEnumArrayIndexAndFunctionStatements() {
        Schema schema = parser.parse(SINGLE_FILE_SCHEMA);

        assertEquals(List.of("shelves", "records"), tableNames(schema));

        assertEquals(
            List.of(
                new EnumType(
                    "shelf_state",
                    List.of("stocked", "reserved", "retired")
                )
            ),
            schema.enums()
        );

        Table shelves = table(schema, "shelves");

        assertEquals(
            List.of(
                new Column("shelf_id", ColumnType.INTEGER, false),
                new Column("label", ColumnType.TEXT, false)
            ),
            shelves.columns()
        );

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("shelf_id")
                )
            ),
            shelves.constraints()
        );

        Table records = table(schema, "records");

        assertEquals(
            List.of(
                new Column("record_id", ColumnType.INTEGER, false),
                new Column("shelf_id", ColumnType.INTEGER, false),
                new Column("catalog_no", ColumnType.TEXT, false),
                new Column("state", ColumnType.ENUM, false, null, "shelf_state"),
                new Column(
                    "released_on",
                    ColumnType.TIMESTAMP_WITH_TIME_ZONE,
                    false
                ),
                new Column("genres", ColumnType.VARCHAR, false, null, null, true)
            ),
            records.columns()
        );

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("record_id")
                ),
                new Constraint(
                    ConstraintType.UNIQUE,
                    List.of("catalog_no")
                )
            ),
            records.constraints()
        );
    }

    /**
     * Migration files of the kind published sqlc examples use load in order and
     * unchanged: the {@code COMMENT ON TYPE} statement sqlcj does not model is
     * ignored beside the targets it reads, the enum type and the reshaping
     * statements are applied, the enum column is modeled from the declared type,
     * and the enum-array and text-array columns are recorded as unsupported.
     */
    @Test
    void shouldLoadTheMigrationFilesInOrder() {
        Schema schema = parser.parse(
            parser.parse(
                parser.parse(REGION_MIGRATION),
                STAGE_MIGRATION
            ),
            RESHAPE_STAGE_MIGRATION
        );

        assertEquals(List.of("region", "stage"), tableNames(schema));

        Table region = table(schema, "region");

        assertEquals(
            List.of(
                new Column("code", ColumnType.TEXT, false),
                new Column("title", ColumnType.TEXT, false)
            ),
            region.columns()
        );

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("code")
                )
            ),
            region.constraints()
        );

        Table stage = table(schema, "stage");

        assertEquals(
            List.of(
                new Column("id", ColumnType.INTEGER, false),
                new Column("handle", ColumnType.TEXT, false),
                new Column("setting", ColumnType.ENUM, false, null, "stage_setting"),
                new Column("past_settings", ColumnType.ENUM, true, null, "stage_setting", true),
                new Column("title", ColumnType.VARCHAR, false),
                new Column("region", ColumnType.TEXT, false),
                new Column("keywords", ColumnType.TEXT, true, null, null, true),
                new Column("opened_at", ColumnType.TIMESTAMP, false)
            ),
            stage.columns()
        );

        assertEquals(
            List.of(
                new Constraint(
                    ConstraintType.PRIMARY_KEY,
                    List.of("id")
                )
            ),
            stage.constraints()
        );
    }

    /**
     * {@code CREATE TYPE ... AS ENUM} adds the type with its labels in declared
     * order, and a later source sees it.
     */
    @Test
    void shouldAddEnumTypeWithItsDeclaredLabels() {
        Schema schema = parser.parse(
            parser.parse("CREATE TYPE stage_setting AS ENUM ('indoor', 'outdoor');"),
            "CREATE TYPE shelf_state AS ENUM ('stocked');"
        );

        assertEquals(
            List.of(
                new EnumType("stage_setting", List.of("indoor", "outdoor")),
                new EnumType("shelf_state", List.of("stocked"))
            ),
            schema.enums()
        );
    }

    /**
     * {@code ALTER TYPE ... ADD VALUE} inserts the label at the end by default
     * and directly before or after the stated neighbor otherwise, so the
     * modeled labels keep PostgreSQL's sort order.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "ALTER TYPE stage_setting ADD VALUE 'hybrid';|indoor,outdoor,hybrid",
            "ALTER TYPE stage_setting ADD VALUE 'hybrid' BEFORE 'indoor';|hybrid,indoor,outdoor",
            "ALTER TYPE stage_setting ADD VALUE 'hybrid' AFTER 'indoor';|indoor,hybrid,outdoor",
            "ALTER TYPE stage_setting ADD VALUE IF NOT EXISTS 'hybrid';|indoor,outdoor,hybrid"
        }
    )
    void shouldAddEnumLabelInItsStatedPosition(String statement, String labels) {
        Schema schema = parser.parse(enumSchema(), statement);

        assertEquals(
            List.of(new EnumType("stage_setting", List.of(labels.split(",")))),
            schema.enums()
        );
    }

    /**
     * {@code ADD VALUE IF NOT EXISTS} of a label the type already has changes
     * nothing. As PostgreSQL does, the existing label is decided before the
     * neighbor, so a neighbor the type does not have is not resolved at all.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TYPE stage_setting ADD VALUE IF NOT EXISTS 'indoor';",
            "ALTER TYPE stage_setting ADD VALUE IF NOT EXISTS 'indoor' BEFORE 'missing';"
        }
    )
    void shouldIgnoreAddValueIfNotExistsForAnExistingLabel(String statement) {
        Schema schema = parser.parse(enumSchema(), statement);

        assertEquals(
            List.of(new EnumType("stage_setting", List.of("indoor", "outdoor"))),
            schema.enums()
        );
    }

    /**
     * Each enum diagnostic names the type and, where it applies, the label. A
     * {@code public}-qualified name resolves as its unqualified name, so the
     * diagnostic names it unqualified.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "CREATE TYPE shelf_state AS ENUM ('new', 'new');|Label already exists in type shelf_state: new",
            "ALTER TYPE shelf_state ADD VALUE 'stocked';|Type not found in schema: shelf_state",
            "ALTER TYPE stage_setting ADD VALUE 'indoor';|Label already exists in type stage_setting: indoor",
            "ALTER TYPE stage_setting ADD VALUE 'hybrid' AFTER 'missing';|Label not found in type stage_setting: missing",
            "ALTER TYPE shelf_state RENAME VALUE 'stocked' TO 'kept';"
                + "|Type not found in schema: shelf_state",
            "ALTER TYPE stage_setting RENAME VALUE 'missing' TO 'covered';"
                + "|Label not found in type stage_setting: missing",
            "ALTER TYPE stage_setting RENAME VALUE 'indoor' TO 'outdoor';"
                + "|Label already exists in type stage_setting: outdoor",
            "ALTER TYPE public.shelf_state ADD VALUE 'stocked';"
                + "|Type not found in schema: shelf_state",
            "ALTER TYPE \"public\".\"shelf_state\" RENAME VALUE 'stocked' TO 'kept';"
                + "|Type not found in schema: shelf_state"
        }
    )
    void shouldReportTheEnumStatementItCannotApply(String statement, String message) {
        Schema schema = enumSchema();

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, statement)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A column of a declared enum type is modeled as an enum column carrying
     * the type's declared name, through every path that types a column: a
     * {@code CREATE TABLE} column, an added column, and a changed column type.
     * The type name is matched case-insensitively and without its SQL
     * identifier delimiters, as PostgreSQL resolves it.
     */
    @Test
    void shouldModelColumnsOfADeclaredEnumType() {
        Schema schema = parser.parse(
            enumSchema(),
            """
                CREATE TABLE stages (
                    id      SERIAL PRIMARY KEY,
                    setting STAGE_SETTING NOT NULL,
                    title   text
                );

                ALTER TABLE stages ADD COLUMN backstage "stage_setting";
                ALTER TABLE stages ALTER COLUMN title TYPE stage_setting;
                """
        );

        assertEquals(
            List.of(
                new Column("id", ColumnType.INTEGER, false),
                new Column("setting", ColumnType.ENUM, false, null, "stage_setting"),
                new Column("title", ColumnType.ENUM, true, null, "stage_setting"),
                new Column("backstage", ColumnType.ENUM, true, null, "stage_setting")
            ),
            table(schema, "stages").columns()
        );
    }

    /**
     * An enum column keeps its type through a rename and through a nullability
     * change, which state no type of their own.
     */
    @Test
    void shouldKeepTheEnumTypeOfARenamedAndRetypedColumn() {
        Schema schema = parser.parse(
            enumSchema(),
            """
                CREATE TABLE stages (
                    setting stage_setting
                );

                ALTER TABLE stages RENAME COLUMN setting TO stage_setting;
                ALTER TABLE stages ALTER COLUMN stage_setting SET NOT NULL;
                """
        );

        assertEquals(
            List.of(new Column("stage_setting", ColumnType.ENUM, false, null, "stage_setting")),
            table(schema, "stages").columns()
        );

        Schema nullable = parser.parse(
            schema,
            "ALTER TABLE stages ALTER COLUMN stage_setting DROP NOT NULL;"
        );

        assertEquals(
            List.of(new Column("stage_setting", ColumnType.ENUM, true, null, "stage_setting")),
            table(nullable, "stages").columns()
        );
    }

    /**
     * A label added after a table is created belongs to the one modeled type,
     * so the column declared earlier reads the added label too.
     */
    @Test
    void shouldApplyAnAddedLabelToAnEarlierEnumColumn() {
        Schema schema = parser.parse(
            enumSchema(),
            """
                CREATE TABLE stages (
                    setting stage_setting NOT NULL
                );

                ALTER TYPE stage_setting ADD VALUE 'hybrid' AFTER 'indoor';
                """
        );

        assertEquals(
            List.of(new Column("setting", ColumnType.ENUM, false, null, "stage_setting")),
            table(schema, "stages").columns()
        );

        assertEquals(
            List.of(new EnumType("stage_setting", List.of("indoor", "hybrid", "outdoor"))),
            schema.enums()
        );
    }

    /**
     * A one-dimensional array of a declared enum type is modeled as an array
     * column of that enum type, through every path that types a column. An
     * array of more dimensions and a type the schema does not declare stay
     * recorded with their declared type.
     */
    @Test
    void shouldModelEnumArraysAndRecordUndeclaredTypesAsUnsupported() {
        Schema schema = parser.parse(
            enumSchema(),
            """
                CREATE TABLE stages (
                    past_settings stage_setting[],
                    history       stage_setting[][],
                    state         shelf_state,
                    title         text
                );

                ALTER TABLE stages ADD COLUMN planned "STAGE_SETTING"[];
                ALTER TABLE stages ALTER COLUMN title TYPE stage_setting[];
                """
        );

        assertEquals(
            List.of(
                new Column("past_settings", ColumnType.ENUM, true, null, "stage_setting", true),
                new Column("history", null, true, "STAGE_SETTING[][]"),
                new Column("state", null, true, "SHELF_STATE"),
                new Column("title", ColumnType.ENUM, true, null, "stage_setting", true),
                new Column("planned", ColumnType.ENUM, true, null, "stage_setting", true)
            ),
            table(schema, "stages").columns()
        );
    }

    /**
     * {@code DROP TYPE} is ignored, because sqlcj's parser cannot read it and it
     * does not open as table or type DDL, so a modeled enum survives it and the
     * columns of that type stay modeled.
     */
    @Test
    void shouldIgnoreDropTypeAndKeepTheModeledEnum() {
        Schema schema = parser.parse(
            parser.parse(
                enumSchema(),
                "CREATE TABLE stages (setting stage_setting NOT NULL);"
            ),
            "DROP TYPE stage_setting;"
        );

        assertEquals(
            List.of(new EnumType("stage_setting", List.of("indoor", "outdoor"))),
            schema.enums()
        );

        assertEquals(
            List.of(new Column("setting", ColumnType.ENUM, false, null, "stage_setting")),
            table(schema, "stages").columns()
        );
    }

    /**
     * {@code ALTER TYPE ... RENAME VALUE} renames one label in its position, so
     * the modeled labels keep PostgreSQL's sort order.
     */
    @Test
    void shouldRenameAnEnumLabelInItsPosition() {
        Schema schema = parser.parse(
            parser.parse(
                enumSchema(),
                "ALTER TYPE stage_setting ADD VALUE 'covered' BEFORE 'outdoor';"
            ),
            "ALTER TYPE stage_setting RENAME VALUE 'covered' TO 'partly covered';"
        );

        assertEquals(
            List.of(
                new EnumType("stage_setting", List.of("indoor", "partly covered", "outdoor"))
            ),
            schema.enums()
        );
    }

    /**
     * {@code ALTER TYPE ... RENAME TO} renames the enum type in its position,
     * keeping its labels, and the columns of that type follow it, scalar and
     * array alike. A column of another enum type keeps its own type.
     */
    @Test
    void shouldRenameAModeledEnumAndTheColumnsOfIt() {
        Schema schema = parser.parse(
            parser.parse(
                parser.parse(enumSchema(), "CREATE TYPE shelf_state AS ENUM ('stocked');"),
                """
                    CREATE TABLE stages (
                        setting       stage_setting NOT NULL,
                        past_settings stage_setting[],
                        state         shelf_state
                    );
                    """
            ),
            "ALTER TYPE stage_setting RENAME TO stage_mood;"
        );

        assertEquals(
            List.of(
                new EnumType("stage_mood", List.of("indoor", "outdoor")),
                new EnumType("shelf_state", List.of("stocked"))
            ),
            schema.enums()
        );

        assertEquals(
            List.of(
                new Column("setting", ColumnType.ENUM, false, null, "stage_mood"),
                new Column("past_settings", ColumnType.ENUM, true, null, "stage_mood", true),
                new Column("state", ColumnType.ENUM, true, null, "shelf_state")
            ),
            table(schema, "stages").columns()
        );
    }

    /**
     * Both names of a rename are read without their SQL identifier delimiters,
     * as every other modeled name is.
     */
    @Test
    void shouldUnquoteBothNamesOfARenamedEnumType() {
        Schema schema = parser.parse(
            parser.parse(enumSchema(), "CREATE TABLE stages (setting stage_setting);"),
            "ALTER TYPE \"stage_setting\" RENAME TO \"Stage Mood\";"
        );

        assertEquals(
            List.of(new EnumType("Stage Mood", List.of("indoor", "outdoor"))),
            schema.enums()
        );

        assertEquals(
            List.of(new Column("setting", ColumnType.ENUM, true, null, "Stage Mood")),
            table(schema, "stages").columns()
        );
    }

    /**
     * An enum keeps the name PostgreSQL stores beside the written one: folded
     * for an undelimited name, as written for a delimited one, and kept by a
     * changed label.
     */
    @Test
    void shouldRecordTheNamePostgresStoresForAnEnumType() {
        Schema schema = parser.parse(
            new Schema(List.of()),
            """
                CREATE TYPE Mood AS ENUM ('ok');
                CREATE TYPE public."Stage Mood" AS ENUM ('dim');
                CREATE TYPE phase AS ENUM ('new');
                ALTER TYPE Mood ADD VALUE 'sad';
                ALTER TYPE Mood RENAME VALUE 'ok' TO 'happy';
                ALTER TYPE phase RENAME TO Step;
                """
        );

        assertEquals(
            List.of(
                new EnumType("Mood", List.of("happy", "sad"), "mood"),
                new EnumType("Stage Mood", List.of("dim"), "Stage Mood"),
                new EnumType("Step", List.of("new"), "step")
            ),
            schema.enums()
        );
    }

    /**
     * A {@code CREATE TYPE ... AS ENUM} of a name a modeled enum already has
     * replaces that enum in its position, because the {@code DROP TYPE} that
     * freed the name is never seen.
     */
    @Test
    void shouldReplaceAModeledEnumByCreateTypeInItsPosition() {
        Schema schema = parser.parse(
            parser.parse(enumSchema(), "CREATE TYPE shelf_state AS ENUM ('stocked');"),
            "CREATE TYPE stage_setting AS ENUM ('indoor', 'covered', 'outdoor');"
        );

        assertEquals(
            List.of(
                new EnumType("stage_setting", List.of("indoor", "covered", "outdoor")),
                new EnumType("shelf_state", List.of("stocked"))
            ),
            schema.enums()
        );
    }

    /**
     * The replace-an-enum migration that renames the old type away, declares
     * the new one under the original name, and retypes the column loads, and
     * the column ends as a column of the newly declared type. The
     * {@code DROP TYPE} of the renamed type is ignored, so that type stays
     * modeled.
     */
    @Test
    void shouldLoadTheMigrationThatRenamesTheReplacedEnumAway() {
        Schema schema = parser.parse(
            parser.parse(
                enumSchema(),
                "CREATE TABLE stages (setting stage_setting NOT NULL);"
            ),
            """
                ALTER TYPE stage_setting RENAME TO stage_setting_old;

                CREATE TYPE stage_setting AS ENUM ('indoor', 'covered', 'outdoor');

                ALTER TABLE stages
                    ALTER COLUMN setting TYPE stage_setting USING setting::text::stage_setting;

                DROP TYPE stage_setting_old;
                """
        );

        assertEquals(
            List.of(
                new EnumType("stage_setting_old", List.of("indoor", "outdoor")),
                new EnumType("stage_setting", List.of("indoor", "covered", "outdoor"))
            ),
            schema.enums()
        );

        assertEquals(
            List.of(new Column("setting", ColumnType.ENUM, false, null, "stage_setting")),
            table(schema, "stages").columns()
        );
    }

    /**
     * The replace-an-enum migration that declares the new type beside the old
     * one, retypes the columns, and renames the new type onto the original name
     * loads: the one modeled enum carries the original name and the new labels,
     * and both columns name it again.
     */
    @Test
    void shouldLoadTheMigrationThatRenamesTheNewEnumOntoTheReplacedName() {
        Schema schema = parser.parse(
            parser.parse(
                enumSchema(),
                """
                    CREATE TABLE stages (
                        setting       stage_setting NOT NULL,
                        past_settings stage_setting[]
                    );
                    """
            ),
            """
                CREATE TYPE stage_setting_new AS ENUM ('indoor', 'covered', 'outdoor');

                ALTER TABLE stages
                    ALTER COLUMN setting TYPE stage_setting_new
                        USING setting::text::stage_setting_new;

                ALTER TABLE stages
                    ALTER COLUMN past_settings TYPE stage_setting_new[]
                        USING past_settings::text[]::stage_setting_new[];

                DROP TYPE stage_setting;

                ALTER TYPE stage_setting_new RENAME TO stage_setting;
                """
        );

        assertEquals(
            List.of(
                new EnumType("stage_setting", List.of("indoor", "covered", "outdoor"))
            ),
            schema.enums()
        );

        assertEquals(
            List.of(
                new Column("setting", ColumnType.ENUM, false, null, "stage_setting"),
                new Column("past_settings", ColumnType.ENUM, true, null, "stage_setting", true)
            ),
            table(schema, "stages").columns()
        );
    }

    /**
     * {@code OWNER TO} and the attribute actions, which belong to a composite
     * type, cannot change a modeled enum and are ignored without the stated
     * type being resolved at all, so a type sqlcj does not model, qualified or
     * not, does not fail.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TYPE stage_setting OWNER TO app;",
            "ALTER TYPE status OWNER TO app;",
            "ALTER TYPE public.status OWNER TO app;",
            "ALTER TYPE stage_setting RENAME ATTRIBUTE a TO b;",
            "ALTER TYPE status RENAME ATTRIBUTE a TO b;",
            "ALTER TYPE stage_setting ADD ATTRIBUTE c text;",
            "ALTER TYPE stage_setting DROP ATTRIBUTE c;",
            "ALTER TYPE stage_setting ALTER ATTRIBUTE c TYPE int;",
            "ALTER TYPE status ADD ATTRIBUTE c text;"
        }
    )
    void shouldIgnoreTheAlterTypeActionsThatCannotChangeAModeledEnum(String statement) {
        Schema schema = parser.parse(enumSchema(), statement);

        assertEquals(
            List.of(new EnumType("stage_setting", List.of("indoor", "outdoor"))),
            schema.enums()
        );
    }

    /**
     * {@code RENAME TO} and {@code SET SCHEMA} of a type sqlcj does not model
     * are ignored, because such a type is none of its enum types.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TYPE status RENAME TO state;",
            "ALTER TYPE status SET SCHEMA archive;"
        }
    )
    void shouldIgnoreRenamingAndMovingATypeItDoesNotModel(String statement) {
        Schema schema = parser.parse(enumSchema(), statement);

        assertEquals(
            List.of(new EnumType("stage_setting", List.of("indoor", "outdoor"))),
            schema.enums()
        );
    }

    /**
     * {@code SET SCHEMA} of a modeled enum is rejected, because its columns
     * keep the type in a namespace sqlcj does not model. The failure names the
     * action and the line its own statement begins on.
     */
    @Test
    void shouldRejectSetSchemaOfAModeledEnum() {
        Schema schema = enumSchema();

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, """
                ALTER TYPE stage_setting OWNER TO app;

                ALTER TYPE stage_setting SET SCHEMA archive;
                """)
        );

        assertEquals("Unsupported ALTER TYPE action: SET SCHEMA archive", exception.getMessage());
        assertEquals(3, exception.line());
    }

    /**
     * {@code CREATE DOMAIN} models one domain over the type it is declared
     * over, under its unqualified or {@code public}-qualified name, so a
     * domain over a domain carries the same type its base does. A domain over
     * a type sqlcj does not map is modeled with no type, and a domain of a
     * schema sqlcj does not model is ignored.
     */
    @Test
    void shouldModelDomainsOverTheTypesTheyAreDeclaredOver() {
        Schema schema = parser.parse(
            enumSchema(),
            """
                CREATE DOMAIN positive AS integer CHECK (VALUE > 0);
                CREATE DOMAIN email_address AS citext;
                CREATE DOMAIN public.handle AS public.citext;
                CREATE DOMAIN "Email" AS text;
                CREATE DOMAIN tag_list AS text[];
                CREATE DOMAIN setting AS stage_setting;
                CREATE DOMAIN work_mail AS email_address;
                CREATE DOMAIN code AS CHAR(4);
                CREATE DOMAIN price AS money;
                CREATE DOMAIN reporting.secret AS integer;
                """
        );

        assertEquals(
            List.of(
                new DomainType("positive", ColumnType.INTEGER, null, false, false),
                new DomainType("email_address", ColumnType.CITEXT, null, false, false),
                new DomainType("handle", ColumnType.CITEXT, null, false, false),
                new DomainType("Email", ColumnType.TEXT, null, false, false),
                new DomainType("tag_list", ColumnType.TEXT, null, true, false),
                new DomainType("setting", ColumnType.ENUM, "stage_setting", false, false),
                new DomainType("work_mail", ColumnType.CITEXT, null, false, false),
                new DomainType("code", ColumnType.VARCHAR, null, false, true),
                new DomainType("price", null, null, false, false)
            ),
            schema.domains()
        );
    }

    /**
     * A {@code CREATE DOMAIN} of a name a modeled domain already has replaces
     * that domain in its position, because the {@code DROP DOMAIN} that freed
     * the name may be one sqlcj never sees.
     */
    @Test
    void shouldReplaceAModeledDomainByCreateDomainInItsPosition() {
        Schema schema = parser.parse(
            domainSchema(),
            "CREATE DOMAIN public.email_address AS text;"
        );

        assertEquals(
            List.of(
                new DomainType("positive", ColumnType.INTEGER, null, false, false),
                new DomainType("email_address", ColumnType.TEXT, null, false, false),
                new DomainType("tag_list", ColumnType.TEXT, null, true, false),
                new DomainType("price", null, null, false, false),
                new DomainType("setting", ColumnType.ENUM, "stage_setting", false, false)
            ),
            schema.domains()
        );
    }

    /**
     * A column whose declared type names a modeled domain is modeled as a
     * column of the domain's base type, through every path that types a
     * column, and a domain over an array type is an array column. The name is
     * matched case-insensitively and without its SQL identifier delimiters, as
     * PostgreSQL resolves it, and a {@code public}-qualified name resolves as
     * its unqualified name.
     *
     * <p>An array of a domain, a domain over a type sqlcj does not map, and a
     * domain name qualified with another schema are recorded with their
     * declared type.
     */
    @Test
    void shouldModelColumnsOfADeclaredDomain() {
        Schema schema = parser.parse(
            domainSchema(),
            """
                CREATE TABLE contacts (
                    id       positive,
                    email    EMAIL_ADDRESS NOT NULL,
                    optional "email_address",
                    labels   tag_list,
                    emails   email_address[],
                    amount   price,
                    external reporting.email_address
                );

                ALTER TABLE contacts ADD COLUMN backup public.email_address;
                ALTER TABLE contacts ALTER COLUMN optional TYPE tag_list;
                """
        );

        assertEquals(
            List.of(
                ofDomain("positive", new Column("id", ColumnType.INTEGER, true)),
                ofDomain("email_address", new Column("email", ColumnType.CITEXT, false)),
                ofDomain("tag_list", new Column("optional", ColumnType.TEXT, true, null, null, true)),
                ofDomain("tag_list", new Column("labels", ColumnType.TEXT, true, null, null, true)),
                new Column("emails", null, true, "EMAIL_ADDRESS[]"),
                new Column("amount", null, true, "PRICE"),
                new Column("external", null, true, "REPORTING.EMAIL_ADDRESS"),
                ofDomain("email_address", new Column("backup", ColumnType.CITEXT, true))
            ),
            table(schema, "contacts").columns()
        );
    }

    /**
     * A column of a domain over an enum type is an enum column of that type,
     * so it generates and reads the one Java enum of the enum type itself.
     */
    @Test
    void shouldModelAColumnOfADomainOverAnEnumType() {
        Schema schema = parser.parse(
            domainSchema(),
            "CREATE TABLE stages (setting setting NOT NULL, planned setting[]);"
        );

        assertEquals(
            List.of(
                ofDomain("setting", new Column("setting", ColumnType.ENUM, false, null, "stage_setting")),
                new Column("planned", null, true, "SETTING[]")
            ),
            table(schema, "stages").columns()
        );
    }

    /**
     * A column's nullability comes from its own declaration alone: a domain's
     * own {@code NOT NULL} never makes a column of it non-null, because
     * PostgreSQL reports the column itself as nullable.
     */
    @Test
    void shouldKeepTheOwnNullabilityOfAColumnOfANotNullDomain() {
        Schema schema = parser.parse(
            """
                CREATE DOMAIN required_text AS text NOT NULL;

                CREATE TABLE notes (
                    title    required_text,
                    subtitle required_text NOT NULL
                );
                """
        );

        assertEquals(
            List.of(
                ofDomain("required_text", new Column("title", ColumnType.TEXT, true)),
                ofDomain("required_text", new Column("subtitle", ColumnType.TEXT, false))
            ),
            table(schema, "notes").columns()
        );
    }

    /**
     * The two {@code CREATE DOMAIN} forms {@code pg_dump} writes that sqlcj's
     * parser cannot read, a domain with an operator check and one with a
     * collation and a default, are modeled from their own words: the words
     * before the first constraint word state the name and the base type alone
     * and are read again as a {@code CREATE DOMAIN} of their own.
     */
    @Test
    void shouldModelTheUnreadableCreateDomainFormsOfADump() {
        Schema schema = parser.parse(
            """
                CREATE DOMAIN public.email_address AS public.citext
                    CONSTRAINT email_address_check
                    CHECK ((VALUE OPERATOR(public.~~) '%@%'::public.citext));

                CREATE DOMAIN public.handle AS public.citext
                    COLLATE pg_catalog."C" NOT NULL DEFAULT 'anonymous'::text;

                CREATE TABLE users (
                    email  public.email_address NOT NULL,
                    handle public.handle
                );
                """
        );

        assertEquals(
            List.of(
                new DomainType("email_address", ColumnType.CITEXT, null, false, false),
                new DomainType("handle", ColumnType.CITEXT, null, false, false)
            ),
            schema.domains()
        );

        assertEquals(
            List.of(
                ofDomain("email_address", new Column("email", ColumnType.CITEXT, false)),
                ofDomain("handle", new Column("handle", ColumnType.CITEXT, true))
            ),
            table(schema, "users").columns()
        );
    }

    /**
     * A base type written with the {@code ARRAY} keyword is a one-dimensional
     * array of its element type, as {@code type[]} is, so a domain over it
     * carries that element type as an array and a column of the domain does
     * too.
     */
    @Test
    void shouldModelACreateDomainOverAnArrayWrittenWithTheArrayKeyword() {
        Schema schema = parser.parse(
            """
                CREATE DOMAIN tag_array AS integer ARRAY NOT NULL;

                CREATE TABLE stages (tags tag_array);
                """
        );

        assertEquals(
            List.of(new DomainType("tag_array", ColumnType.INTEGER, null, true, false)),
            schema.domains()
        );

        assertEquals(
            List.of(ofDomain("tag_array", new Column("tags", ColumnType.INTEGER, true, null, null, true))),
            table(schema, "stages").columns()
        );
    }

    /**
     * An unreadable {@code CREATE DOMAIN} of a domain qualified with a schema
     * sqlcj does not model is ignored, as a readable one is, before its words
     * are read any further.
     */
    @Test
    void shouldIgnoreAnUnreadableCreateDomainOfAnotherSchema() {
        Schema schema = domainSchema();

        assertEquals(
            schema,
            parser.parse(
                schema,
                "CREATE DOMAIN reporting.email_address AS text "
                    + "COLLATE pg_catalog.\"C\" NOT NULL DEFAULT 'x'::text;"
            )
        );
    }

    /**
     * An unreadable {@code CREATE DOMAIN} whose name is written unquoted with
     * non-ASCII letters is modeled over its base type, because the lexer
     * reports such a name as one identifier, as PostgreSQL reads it.
     */
    @Test
    void shouldModelAnUnreadableCreateDomainNamedWithNonAsciiLetters() {
        Schema schema = parser.parse(
            """
                CREATE DOMAIN café AS integer NOT NULL DEFAULT 0;

                CREATE TABLE orders (size café);
                """
        );

        assertEquals(
            List.of(new DomainType("café", ColumnType.INTEGER, null, false, false)),
            schema.domains()
        );

        assertEquals(
            List.of(ofDomain("café", new Column("size", ColumnType.INTEGER, true))),
            table(schema, "orders").columns()
        );
    }

    /**
     * {@code ALTER DOMAIN ... RENAME TO} and {@code ALTER TYPE ... RENAME TO}
     * both rename a modeled domain in its position, keeping the type it is
     * declared over, so a column declared afterwards resolves through the new
     * name. A column already resolved keeps the type its own statement gave
     * it and names the domain by its new name.
     */
    @Test
    void shouldRenameAModeledDomainThroughAlterDomainAndAlterType() {
        Schema schema = parser.parse(
            parser.parse(domainSchema(), "CREATE TABLE contacts (email email_address);"),
            """
                ALTER DOMAIN email_address RENAME TO mail_address;
                ALTER TYPE "mail_address" RENAME TO "Mail Address";
                ALTER TABLE contacts ADD COLUMN second "Mail Address";
                """
        );

        assertEquals(
            List.of(
                new DomainType("positive", ColumnType.INTEGER, null, false, false),
                new DomainType("Mail Address", ColumnType.CITEXT, null, false, false),
                new DomainType("tag_list", ColumnType.TEXT, null, true, false),
                new DomainType("price", null, null, false, false),
                new DomainType("setting", ColumnType.ENUM, "stage_setting", false, false)
            ),
            schema.domains()
        );

        assertEquals(
            List.of(
                ofDomain("Mail Address", new Column("email", ColumnType.CITEXT, true)),
                ofDomain("Mail Address", new Column("second", ColumnType.CITEXT, true))
            ),
            table(schema, "contacts").columns()
        );
    }

    /**
     * A rename onto the name of a modeled domain removes that domain, because
     * PostgreSQL holds one type of a name at a time, whether the renamed type
     * is a domain or an enum type.
     */
    @Test
    void shouldRemoveTheModeledDomainARenameTakesTheNameOf() {
        Schema renamedDomain = parser.parse(
            domainSchema(),
            "ALTER DOMAIN email_address RENAME TO tag_list;"
        );

        assertEquals(
            List.of(
                new DomainType("positive", ColumnType.INTEGER, null, false, false),
                new DomainType("tag_list", ColumnType.CITEXT, null, false, false),
                new DomainType("price", null, null, false, false),
                new DomainType("setting", ColumnType.ENUM, "stage_setting", false, false)
            ),
            renamedDomain.domains()
        );

        Schema renamedEnum = parser.parse(
            domainSchema(),
            "ALTER TYPE stage_setting RENAME TO positive;"
        );

        assertEquals(
            List.of(new EnumType("positive", List.of("indoor", "outdoor"))),
            renamedEnum.enums()
        );

        assertEquals(
            List.of(
                new DomainType("email_address", ColumnType.CITEXT, null, false, false),
                new DomainType("tag_list", ColumnType.TEXT, null, true, false),
                new DomainType("price", null, null, false, false),
                new DomainType("setting", ColumnType.ENUM, "positive", false, false)
            ),
            renamedEnum.domains()
        );
    }

    /**
     * Renaming an enum type renames it in every domain over it, so a column
     * declared afterwards still reads the one modeled enum.
     */
    @Test
    void shouldRenameARenamedEnumTypeInTheDomainsOverIt() {
        Schema schema = parser.parse(
            parser.parse(domainSchema(), "CREATE TABLE stages (setting setting);"),
            """
                ALTER TYPE stage_setting RENAME TO stage_mood;
                ALTER TABLE stages ADD COLUMN planned setting;
                """
        );

        assertEquals(
            List.of(new EnumType("stage_mood", List.of("indoor", "outdoor"))),
            schema.enums()
        );

        assertEquals(
            new DomainType("setting", ColumnType.ENUM, "stage_mood", false, false),
            schema.domains().get(schema.domains().size() - 1)
        );

        assertEquals(
            List.of(
                ofDomain("setting", new Column("setting", ColumnType.ENUM, true, null, "stage_mood")),
                ofDomain("setting", new Column("planned", ColumnType.ENUM, true, null, "stage_mood"))
            ),
            table(schema, "stages").columns()
        );
    }

    /**
     * A {@code CREATE TYPE ... AS ENUM} of a name a modeled domain has removes
     * that domain, and a {@code CREATE DOMAIN} of a name a modeled enum type
     * has resolves as the domain, because PostgreSQL holds one type of a name
     * at a time and a declaration resolves a domain before an enum type.
     */
    @Test
    void shouldResolveTheLastDeclaredTypeOfOneName() {
        Schema enumLast = parser.parse(
            parser.parse("CREATE DOMAIN mood AS integer;"),
            """
                CREATE TYPE mood AS ENUM ('good');

                CREATE TABLE stages (setting mood);
                """
        );

        assertEquals(List.of(), enumLast.domains());

        assertEquals(
            List.of(new Column("setting", ColumnType.ENUM, true, null, "mood")),
            table(enumLast, "stages").columns()
        );

        Schema domainLast = parser.parse(
            enumSchema(),
            """
                CREATE DOMAIN stage_setting AS integer;

                CREATE TABLE stages (setting stage_setting);
                """
        );

        assertEquals(
            List.of(new DomainType("stage_setting", ColumnType.INTEGER, null, false, false)),
            domainLast.domains()
        );

        assertEquals(
            List.of(ofDomain("stage_setting", new Column("setting", ColumnType.INTEGER, true))),
            table(domainLast, "stages").columns()
        );
    }

    /**
     * {@code DROP DOMAIN} removes every modeled domain it names, which sqlcj
     * decides from the statement's own words, because its parser reads no
     * {@code DROP DOMAIN} at all. A name sqlcj does not model is skipped, and
     * a column already resolved keeps the type its own statement gave it,
     * while a column declared afterwards is recorded with its declared type.
     */
    @Test
    void shouldDropTheModeledDomainsADropDomainNames() {
        Schema schema = parser.parse(
            parser.parse(domainSchema(), "CREATE TABLE contacts (email email_address);"),
            """
                DROP DOMAIN IF EXISTS email_address, public.positive, reporting.price, missing
                    CASCADE;

                ALTER TABLE contacts ADD COLUMN second email_address;
                """
        );

        assertEquals(
            List.of(
                new DomainType("tag_list", ColumnType.TEXT, null, true, false),
                new DomainType("price", null, null, false, false),
                new DomainType("setting", ColumnType.ENUM, "stage_setting", false, false)
            ),
            schema.domains()
        );

        assertEquals(
            List.of(
                ofDomain("email_address", new Column("email", ColumnType.CITEXT, true)),
                new Column("second", null, true, "EMAIL_ADDRESS")
            ),
            table(schema, "contacts").columns()
        );
    }

    /**
     * Every {@code DROP DOMAIN} form PostgreSQL accepts drops the modeled
     * domain it names, whatever case and SQL identifier delimiters it is
     * written with.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "DROP DOMAIN positive;",
            "DROP DOMAIN IF EXISTS positive;",
            "DROP DOMAIN positive CASCADE;",
            "drop domain positive restrict;",
            "DROP DOMAIN \"positive\";",
            "DROP DOMAIN public.positive;"
        }
    )
    void shouldDropAModeledDomainNamedAnyAcceptedWay(String statement) {
        assertEquals(
            List.of(
                new DomainType("email_address", ColumnType.CITEXT, null, false, false),
                new DomainType("tag_list", ColumnType.TEXT, null, true, false),
                new DomainType("price", null, null, false, false),
                new DomainType("setting", ColumnType.ENUM, "stage_setting", false, false)
            ),
            parser.parse(domainSchema(), statement).domains()
        );
    }

    /**
     * A {@code DROP DOMAIN} of a name written unquoted with non-ASCII letters
     * drops the domain it names, because the lexer reports such a name as one
     * identifier, as PostgreSQL reads it, so a column declared afterwards is
     * recorded with its declared type.
     */
    @Test
    void shouldDropAModeledDomainNamedWithNonAsciiLetters() {
        Schema schema = parser.parse(
            """
                CREATE DOMAIN café AS integer;

                DROP DOMAIN café;

                CREATE TABLE orders (size café);
                """
        );

        assertEquals(List.of(), schema.domains());

        assertEquals(
            List.of(new Column("size", null, true, "CAFÉ")),
            table(schema, "orders").columns()
        );
    }

    /**
     * A {@code DROP DOMAIN} PostgreSQL cannot read is rejected with
     * PostgreSQL's own reason, because it opens as domain DDL of the modeled
     * schema and sqlcj cannot tell what it would drop.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "DROP DOMAIN;|syntax error at end of input at column 12",
            "DROP DOMAIN positive CASCADE RESTRICT;"
                + "|syntax error at or near \"RESTRICT\" at column 30",
            "DROP DOMAIN positive,;|syntax error at end of input at column 22",
            "DROP DOMAIN (positive);|syntax error at or near \"(\" at column 13",
            "DROP DOMAIN positive.;|syntax error at end of input at column 22"
        }
    )
    void shouldRejectADropDomainPostgresCannotRead(String statement, String message) {
        Schema schema = domainSchema();

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, statement)
        );

        assertEquals(message, exception.getMessage());
        assertEquals(1, exception.line());
    }

    /**
     * Every {@code ALTER DOMAIN} action other than a rename of a modeled
     * domain leaves the domains unchanged: none of them can change the type a
     * column of the domain has, and a domain's own {@code NOT NULL} never
     * decides a column's nullability. An unreadable {@code ALTER DOMAIN} is
     * ignored as well, because it does not open as table or type DDL, and a
     * rename of a domain sqlcj does not model names none of its domains.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER DOMAIN email_address SET NOT NULL;",
            "ALTER DOMAIN email_address DROP NOT NULL;",
            "ALTER DOMAIN email_address SET DEFAULT 'x';",
            "ALTER DOMAIN email_address OWNER TO app;",
            "ALTER DOMAIN email_address SET SCHEMA archive;",
            "ALTER DOMAIN email_address ADD CONSTRAINT email_check CHECK (VALUE <> '');",
            "ALTER DOMAIN email_address ADD CONSTRAINT email_check "
                + "CHECK ((VALUE OPERATOR(public.~~) '%@%'::public.citext)) NOT VALID;",
            "ALTER DOMAIN reporting.email_address RENAME TO mail_address;",
            "ALTER DOMAIN missing RENAME TO mail_address;",
            "ALTER TYPE missing RENAME TO mail_address;"
        }
    )
    void shouldIgnoreTheDomainStatementsThatCannotChangeAModeledDomain(String statement) {
        Schema schema = domainSchema();

        assertEquals(schema, parser.parse(schema, statement));
    }

    /**
     * A {@code LIKE} copies its source's columns, types, and nullability, in
     * the position it stands in, whatever {@code INCLUDING} and
     * {@code EXCLUDING} options it states, and whether its source is named
     * unqualified or qualified with {@code public}.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TABLE events_copy (LIKE events);",
            "CREATE TABLE events_copy (LIKE events INCLUDING ALL);",
            "CREATE TABLE events_copy (LIKE events EXCLUDING ALL);",
            "CREATE TABLE events_copy "
                + "(LIKE events INCLUDING DEFAULTS EXCLUDING CONSTRAINTS INCLUDING IDENTITY);",
            "CREATE TABLE events_copy (LIKE public.events INCLUDING ALL);"
        }
    )
    void shouldCopyTheColumnsOfALikeSource(String statement) {
        Table copy = table(parser.parse(parser.parse(SOURCE_SCHEMA), statement), "events_copy");

        assertEquals(EVENT_COLUMNS, copy.columns());
        assertEquals(List.of(), copy.constraints());
        assertNull(copy.partitionOf());
    }

    /**
     * Every element of a {@code CREATE TABLE} list contributes its columns in
     * the written order, as PostgreSQL creates them, so a {@code LIKE} may
     * stand before or after a column definition and beside another
     * {@code LIKE}.
     */
    @Test
    void shouldModelTheColumnsOfAnElementListInWrittenOrder() {
        Schema source = parser.parse(SOURCE_SCHEMA);

        assertEquals(
            List.of("id", "tenant", "payload", "note"),
            columnNames(
                parser.parse(source, "CREATE TABLE c (LIKE events, note TEXT);"),
                "c"
            )
        );

        assertEquals(
            List.of("note", "id", "tenant", "payload"),
            columnNames(
                parser.parse(source, "CREATE TABLE c (note TEXT, LIKE events);"),
                "c"
            )
        );

        assertEquals(
            List.of("label", "id", "tenant", "payload"),
            columnNames(
                parser.parse(source, "CREATE TABLE c (LIKE tags, LIKE events);"),
                "c"
            )
        );
    }

    /**
     * A {@code LIKE} records the table's own table constraints, like any other
     * {@code CREATE TABLE}, and never its source's recorded constraints.
     */
    @Test
    void shouldRecordOnlyTheOwnConstraintsOfALikeTable() {
        Schema schema = parser.parse(
            parser.parse(SOURCE_SCHEMA),
            "CREATE TABLE events_copy (LIKE events INCLUDING ALL, UNIQUE (id));"
        );

        assertEquals(
            List.of(
                new Constraint(ConstraintType.PRIMARY_KEY, List.of("id")),
                new Constraint(ConstraintType.UNIQUE, List.of("tenant", "payload"))
            ),
            table(schema, "events").constraints()
        );

        assertEquals(
            List.of(new Constraint(ConstraintType.UNIQUE, List.of("id"))),
            table(schema, "events_copy").constraints()
        );
    }

    /**
     * A column name a {@code LIKE} repeats fails, as PostgreSQL rejects it,
     * whether it is repeated by a column definition or by a second
     * {@code LIKE}.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "CREATE TABLE c (LIKE events, tenant TEXT);"
                + "|Column already exists in table c: tenant",
            "CREATE TABLE c (tenant TEXT, LIKE events);"
                + "|Column already exists in table c: tenant",
            "CREATE TABLE c (LIKE events, LIKE events);"
                + "|Column already exists in table c: id"
        }
    )
    void shouldReportARepeatedColumnNameOfALikeSource(String statement, String message) {
        Schema schema = parser.parse(SOURCE_SCHEMA);

        assertEquals(
            message,
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, statement)
            )
                .getMessage()
        );
    }

    /**
     * A {@code LIKE} or {@code PARTITION OF} source sqlcj does not model fails
     * as a missing table, because the created table's columns would otherwise
     * be unknown.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TABLE c (LIKE archive);",
            "CREATE TABLE c PARTITION OF archive DEFAULT;"
        }
    )
    void shouldReportTheMissingSourceOfACreatedTable(String statement) {
        Schema schema = parser.parse(SOURCE_SCHEMA);

        assertEquals(
            "Table not found in schema: archive",
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, statement)
            )
                .getMessage()
        );
    }

    /**
     * A {@code PARTITION OF} copies its parent's columns, whatever bound it
     * states, and records its parent, which it keeps following.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TABLE events_2026 PARTITION OF events FOR VALUES FROM (1) TO (100);",
            "CREATE TABLE events_2026 PARTITION OF events FOR VALUES IN ('a', 'b');",
            "CREATE TABLE events_2026 PARTITION OF events "
                + "FOR VALUES WITH (MODULUS 4, REMAINDER 0);",
            "CREATE TABLE events_2026 PARTITION OF events DEFAULT;",
            "CREATE TABLE events_2026 PARTITION OF public.events DEFAULT;"
        }
    )
    void shouldCopyTheColumnsOfAPartitionParent(String statement) {
        Table partition = table(
            parser.parse(parser.parse(SOURCE_SCHEMA), statement),
            "events_2026"
        );

        assertEquals(EVENT_COLUMNS, partition.columns());
        assertEquals(List.of(), partition.constraints());
        assertEquals("events", partition.partitionOf());
    }

    /**
     * The table constraints a {@code PARTITION OF} may state are recorded as in
     * any other {@code CREATE TABLE}, beside the columns it copies.
     */
    @Test
    void shouldRecordTheTableConstraintsOfAPartition() {
        Table partition = table(
            parser.parse(
                parser.parse(SOURCE_SCHEMA),
                "CREATE TABLE events_2026 PARTITION OF events (PRIMARY KEY (id)) "
                    + "FOR VALUES FROM (1) TO (100);"
            ),
            "events_2026"
        );

        assertEquals(EVENT_COLUMNS, partition.columns());

        assertEquals(
            List.of(new Constraint(ConstraintType.PRIMARY_KEY, List.of("id"))),
            partition.constraints()
        );

        assertEquals("events", partition.partitionOf());
    }

    /**
     * A copied column keeps the nullability its source states, so a bare key
     * column reaches a {@code LIKE} and a partition non-null, and the created
     * table's own table-level key marks a column it copied.
     */
    @Test
    void shouldCopyAndMarkTheKeyColumnsOfACopiedTable() {
        Schema schema = parser.parse("""
            CREATE TABLE sessions (
                id   BIGINT PRIMARY KEY,
                note TEXT
            );

            CREATE TABLE sessions_copy (LIKE sessions);
            CREATE TABLE sessions_2026 PARTITION OF sessions DEFAULT;
            CREATE TABLE sessions_noted (LIKE sessions, PRIMARY KEY (note));
            """);

        List<Column> copied = List.of(
            new Column("id", ColumnType.BIGINT, false),
            new Column("note", ColumnType.TEXT, true)
        );

        assertEquals(copied, table(schema, "sessions").columns());
        assertEquals(copied, table(schema, "sessions_copy").columns());
        assertEquals(copied, table(schema, "sessions_2026").columns());

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("note", ColumnType.TEXT, false)
            ),
            table(schema, "sessions_noted").columns()
        );
    }

    /** An empty element list is a table without columns. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TABLE marker ();",
            "CREATE TABLE marker ( );"
        }
    )
    void shouldModelAnEmptyElementListAsATableWithoutColumns(String statement) {
        Table marker = table(parser.parse(parser.parse(SOURCE_SCHEMA), statement), "marker");

        assertEquals(List.of(), marker.columns());
        assertEquals(List.of(), marker.constraints());
        assertNull(marker.partitionOf());
    }

    /**
     * A temporary table filled from a query is no part of the schema, so the
     * statements that create, change, and drop it are ignored.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TEMP TABLE moved AS SELECT id FROM users;",
            "CREATE TEMPORARY TABLE IF NOT EXISTS moved ON COMMIT DROP AS SELECT id FROM users;",
            "CREATE TEMP TABLE moved AS SELECT id FROM users; DROP TABLE moved;",
            "CREATE TEMP TABLE moved AS SELECT id FROM users; DROP TABLE pg_temp.moved;",
            "SELECT id INTO TEMP moved FROM users; DROP TABLE moved;",
            "SELECT id INTO TEMP moved FROM users UNION SELECT id FROM orders; DROP TABLE moved;",
            "CREATE TEMP TABLE moved AS SELECT id FROM users; ALTER TABLE moved ADD COLUMN note TEXT; "
                + "ALTER TABLE moved RENAME COLUMN note TO notes; ALTER TABLE moved RENAME TO kept; "
                + "DROP TABLE kept;",
            "CREATE TEMP TABLE moved AS SELECT id FROM users; ALTER TABLE pg_temp.moved RENAME TO kept; "
                + "DROP TABLE kept;",
            "CREATE TEMP TABLE moved AS SELECT id FROM users; ALTER TABLE pg_temp.moved RENAME TO orders; "
                + "DROP TABLE orders;",
            "CREATE TABLE pg_temp.moved AS SELECT id FROM users; DROP TABLE moved;"
        }
    )
    void shouldIgnoreATemporaryTableFilledFromAQuery(String statements) {
        assertEquals(applied("").tables(), applied(statements).tables());
    }

    /**
     * While a temporary table exists, its unqualified name reads it and not the
     * schema's table of that name, as PostgreSQL resolves it.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE orders ADD COLUMN note TEXT;",
            "ALTER TABLE orders RENAME COLUMN id TO order_id;",
            "ALTER TABLE orders RENAME TO sales;",
            "DROP TABLE orders;"
        }
    )
    void shouldLeaveTheTableATemporaryOneHides(String statement) {
        String hidden = "CREATE TEMP TABLE orders AS SELECT id FROM users;";

        assertEquals(applied("").tables(), applied(hidden + statement).tables());
    }

    /**
     * A table of the schema is changed again once the temporary one of its name
     * is gone, where its schema is written, and in the next source.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TEMP TABLE orders AS SELECT id FROM users; DROP TABLE orders; DROP TABLE orders;",
            "CREATE TEMP TABLE orders AS SELECT id FROM users; DROP TABLE pg_temp.orders; DROP TABLE orders;",
            "CREATE TEMP TABLE orders AS SELECT id FROM users; DROP TABLE public.orders;",
            "BEGIN; CREATE TEMP TABLE orders ON COMMIT DROP AS SELECT id FROM users; COMMIT; DROP TABLE orders;",
            "BEGIN; CREATE TEMP TABLE orders ON COMMIT DROP AS SELECT id FROM users; ROLLBACK; DROP TABLE orders;",
            "CREATE TEMP TABLE moved AS SELECT id FROM users; DROP TABLE moved, orders;",
            "CREATE TEMP TABLE orders AS SELECT id FROM users; ALTER TABLE pg_temp.orders RENAME TO kept; "
                + "DROP TABLE orders;",
            "CREATE TEMP TABLE orders AS SELECT id FROM users; DISCARD TEMP; DROP TABLE orders;",
            "CREATE TEMP TABLE orders AS SELECT id FROM users; DISCARD ALL; DROP TABLE orders;"
        }
    )
    void shouldDropTheTableNoTemporaryOneHides(String statements) {
        assertEquals(
            List.of("users"),
            applied(statements).tables().stream().map(Table::name).toList()
        );
    }

    @Test
    void shouldRejectACopyOfATemporaryTablesColumns() {
        String hidden = "CREATE TEMP TABLE orders AS SELECT id AS x FROM users; ";

        assertEquals(
            "Unsupported CREATE TABLE clause: LIKE orders, which is a temporary table filled from a query",
            failureMessage(hidden + "CREATE TABLE copy (LIKE orders);")
        );
        assertEquals(
            "Unsupported CREATE TABLE clause: LIKE orders, which is a temporary table filled from a query",
            failureMessage(hidden + "CREATE FOREIGN TABLE copy (LIKE orders) SERVER other;")
        );
        assertEquals(3, applied(hidden + "CREATE TABLE copy (LIKE public.orders);").tables().size());
        assertEquals(2, applied(hidden + "CREATE TABLE IF NOT EXISTS users (LIKE orders);").tables().size());
        assertEquals(2, applied(hidden + "CREATE TABLE audit.copy (LIKE orders);").tables().size());
    }

    /**
     * A view that reads a temporary table is temporary itself, and one that reads
     * a {@code WITH} item or the schema's table of that name is not.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT * FROM orders|0",
            "SELECT * FROM pg_temp.orders|0",
            "SELECT id FROM users WHERE id IN (SELECT x FROM orders)|0",
            "WITH orders AS (SELECT * FROM orders) SELECT * FROM orders|0",
            "WITH a AS (SELECT 1), b AS (SELECT * FROM orders) SELECT * FROM a, b|0",
            "WITH orders AS (SELECT id FROM users) SELECT * FROM orders|1",
            "WITH orders AS (SELECT id FROM users), b AS (SELECT * FROM orders) SELECT * FROM b|1",
            "SELECT * FROM public.orders|1",
            "SELECT orders.id FROM users AS orders|1",
            "SELECT orders.id FROM users AS orders FOR SHARE OF orders|1"
        }
    )
    void shouldRecordOnlyAViewThatReadsNoTemporaryTable(String query, int recorded) {
        Schema schema = applied(
            "CREATE TEMP TABLE orders AS SELECT id AS x FROM users; CREATE VIEW v AS " + query + ";"
        );

        assertEquals(recorded, schema.views().size());
    }

    @Test
    void shouldForgetATemporaryTableAtTheEndOfItsSource() {
        Schema schema = applied("CREATE TEMP TABLE orders AS SELECT id FROM users;");

        assertEquals(1, parser.parse(schema, "DROP TABLE orders;").tables().size());
    }

    /**
     * A {@code CREATE TABLE} whose columns sqlcj cannot determine is rejected
     * naming the clause and the line its own statement begins on, and one
     * PostgreSQL cannot read at all with PostgreSQL's own reason.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "CREATE TABLE summary AS SELECT id FROM events;"
                + "|Unsupported CREATE TABLE clause: AS SELECT",
            "CREATE TABLE typed OF event_type;"
                + "|Unsupported CREATE TABLE clause: OF event_type",
            "CREATE TABLE typed OF public.event_type;"
                + "|Unsupported CREATE TABLE clause: OF public.event_type",
            "CREATE TABLE child (id BIGINT) INHERITS (events);"
                + "|Unsupported CREATE TABLE clause: INHERITS",
            "create table child (id bigint) inherits (events);"
                + "|Unsupported CREATE TABLE clause: INHERITS",
            "CREATE TABLE events_copy LIKE events;"
                + "|syntax error at or near \"LIKE\" at column 26"
        }
    )
    void shouldRejectTheCreateTableClausesWhoseColumnsItCannotDetermine(
        String statement,
        String message
    ) {
        Schema schema = parser.parse(SOURCE_SCHEMA);

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(
                schema,
                "CREATE INDEX events_tenant_idx ON events (tenant);\n\n" + statement + "\n"
            )
        );

        assertEquals(message, exception.getMessage());
        assertEquals(3, exception.line());
    }

    /**
     * PostgreSQL applies every column change of a partitioned table to its
     * partitions, so each modeled column action of a parent reaches its
     * partition, which keeps the columns its parent has.
     */
    @Test
    void shouldApplyEveryColumnActionOfAParentToItsPartition() {
        Schema schema = partitionedSchema();

        schema = parser.parse(schema, "ALTER TABLE events ADD COLUMN note TEXT;");

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("tenant", ColumnType.VARCHAR, false),
                new Column("payload", ColumnType.TEXT, true),
                new Column("note", ColumnType.TEXT, true)
            ),
            table(schema, "events_2026").columns()
        );

        for (
            String statement : List.of(
                "ALTER TABLE events DROP COLUMN payload;",
                "ALTER TABLE events RENAME COLUMN note TO remark;",
                "ALTER TABLE events ALTER COLUMN remark TYPE VARCHAR(16);",
                "ALTER TABLE events ALTER COLUMN remark SET NOT NULL;",
                "ALTER TABLE events ALTER COLUMN tenant DROP NOT NULL;"
            )
        ) {
            schema = parser.parse(schema, statement);

            assertEquals(
                table(schema, "events").columns(),
                table(schema, "events_2026").columns(),
                statement
            );
        }

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("tenant", ColumnType.VARCHAR, true),
                new Column("remark", ColumnType.VARCHAR, false)
            ),
            table(schema, "events_2026").columns()
        );
    }

    /**
     * An added {@code PRIMARY KEY} changes a modeled column, so it reaches the
     * partitions of the altered table, and theirs, as PostgreSQL applies such a
     * key to every partition.
     */
    @Test
    void shouldApplyAnAddedPrimaryKeyToThePartitionsOfAParent() {
        Schema schema = parser.parse("""
            CREATE TABLE readings (
                id   BIGINT,
                note TEXT
            );

            CREATE TABLE readings_2026 PARTITION OF readings FOR VALUES FROM (1) TO (100);
            CREATE TABLE readings_2026_01 PARTITION OF readings_2026 FOR VALUES FROM (1) TO (10);

            ALTER TABLE readings ADD CONSTRAINT readings_pkey PRIMARY KEY (id);
            """);

        for (String tableName : List.of("readings", "readings_2026", "readings_2026_01")) {
            assertEquals(
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("note", ColumnType.TEXT, true)
                ),
                table(schema, tableName).columns(),
                tableName
            );
        }
    }

    /** A column action of a parent reaches the partitions of its partitions. */
    @Test
    void shouldApplyAColumnActionToANestedPartition() {
        Schema schema = parser.parse(
            partitionedSchema(),
            "CREATE TABLE events_2026_01 PARTITION OF events_2026 FOR VALUES FROM (1) TO (10);"
        );

        assertEquals("events_2026", table(schema, "events_2026_01").partitionOf());

        schema = parser.parse(schema, "ALTER TABLE events ADD COLUMN note TEXT;");

        assertEquals(
            List.of("id", "tenant", "payload", "note"),
            columnNames(schema, "events_2026_01")
        );
    }

    /**
     * Renaming a partitioned table keeps its partitions, which name the new
     * name from then on and keep following their parent's column changes.
     */
    @Test
    void shouldKeepThePartitionLinkThroughARenameOfTheParent() {
        Schema schema = parser.parse(
            partitionedSchema(),
            "ALTER TABLE events RENAME TO event_log;"
        );

        assertEquals(List.of("tags", "event_log", "events_2026"), tableNames(schema));
        assertEquals("event_log", table(schema, "events_2026").partitionOf());

        schema = parser.parse(schema, "ALTER TABLE event_log ADD COLUMN note TEXT;");

        assertEquals(
            List.of("id", "tenant", "payload", "note"),
            columnNames(schema, "events_2026")
        );
    }

    /**
     * Dropping a partitioned table removes its partitions, recursively, as
     * PostgreSQL does, and keeps the order of the remaining tables.
     */
    @Test
    void shouldDropThePartitionsOfADroppedParent() {
        Schema schema = parser.parse(
            partitionedSchema(),
            "CREATE TABLE events_2026_01 PARTITION OF events_2026 FOR VALUES FROM (1) TO (10);"
        );

        assertEquals(
            List.of("tags"),
            tableNames(parser.parse(schema, "DROP TABLE events;"))
        );
    }

    /**
     * PostgreSQL resolves every name of one {@code DROP TABLE} before deleting
     * any of them, so naming a partitioned table before one of its partitions,
     * however that partition was linked and however deep it stands, removes
     * both instead of failing on the partition the parent's drop already
     * removed.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "CREATE TABLE events_2026 PARTITION OF events DEFAULT;"
                + "|DROP TABLE events, events_2026;",
            "CREATE TABLE events_2026 (id BIGINT NOT NULL);"
                + " ALTER TABLE events ATTACH PARTITION events_2026 DEFAULT;"
                + "|DROP TABLE events, events_2026;",
            "CREATE TABLE events_2026 PARTITION OF events DEFAULT;"
                + " CREATE TABLE events_2026_01 PARTITION OF events_2026 DEFAULT;"
                + "|DROP TABLE events, events_2026_01;"
        }
    )
    void shouldDropAParentNamedBeforeItsPartition(String partitions, String statement) {
        Schema schema = parser.parse(parser.parse(SOURCE_SCHEMA), partitions);

        assertEquals(
            List.of("tags"),
            tableNames(parser.parse(schema, statement))
        );
    }

    /**
     * {@code DETACH PARTITION} of a modeled partition ends the link, so the
     * parent's later column changes no longer reach it.
     */
    @Test
    void shouldStopPropagationAfterDetachPartition() {
        Schema schema = parser.parse(
            partitionedSchema(),
            "ALTER TABLE events DETACH PARTITION events_2026;"
        );

        assertNull(table(schema, "events_2026").partitionOf());

        schema = parser.parse(schema, "ALTER TABLE events ADD COLUMN note TEXT;");

        assertEquals(EVENT_COLUMNS, table(schema, "events_2026").columns());
    }

    /**
     * {@code ATTACH PARTITION} of a modeled table starts the link, so the
     * parent's later column changes reach it, whether the partition is named
     * unqualified or qualified with {@code public}.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE events ATTACH PARTITION events_2026 FOR VALUES FROM (1) TO (100);",
            "ALTER TABLE events ATTACH PARTITION public.events_2026 DEFAULT;"
        }
    )
    void shouldStartPropagationAfterAttachPartition(String statement) {
        Schema schema = parser.parse(
            parser.parse(SOURCE_SCHEMA),
            """
                CREATE TABLE events_2026 (
                    id      BIGINT NOT NULL,
                    tenant  VARCHAR(64) NOT NULL,
                    payload TEXT
                );
                """
        );

        schema = parser.parse(schema, statement);

        assertEquals("events", table(schema, "events_2026").partitionOf());

        schema = parser.parse(schema, "ALTER TABLE events ADD COLUMN note TEXT;");

        assertEquals(
            List.of("id", "tenant", "payload", "note"),
            columnNames(schema, "events_2026")
        );
    }

    /**
     * A {@code LIKE} copy is independent of its source afterwards, as in
     * PostgreSQL, so the source's later column changes do not reach it.
     */
    @Test
    void shouldNotFollowTheSourceOfALikeCopy() {
        Schema schema = parser.parse(
            parser.parse(SOURCE_SCHEMA),
            "CREATE TABLE events_copy (LIKE events);"
        );

        schema = parser.parse(schema, "ALTER TABLE events ADD COLUMN note TEXT;");

        assertEquals(EVENT_COLUMNS, table(schema, "events_copy").columns());
        assertNull(table(schema, "events_copy").partitionOf());
    }

    /**
     * A table name qualified with a schema other than {@code public} names a
     * table sqlcj leaves unmodeled rather than the modeled table of the same
     * unqualified name, so a {@code LIKE} or {@code PARTITION OF} source
     * written that way fails as a missing table: the created table's columns
     * would otherwise be unknown.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "CREATE TABLE c (LIKE reporting.events);"
                + "|Table not found in schema: reporting.events",
            "CREATE TABLE events_2026 PARTITION OF reporting.events DEFAULT;"
                + "|Table not found in schema: reporting.events"
        }
    )
    void shouldRejectASourceOrPartitionOfAnotherSchema(String statement, String message) {
        Schema schema = parser.parse(SOURCE_SCHEMA);

        assertEquals(
            message,
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, statement)
            )
                .getMessage()
        );
    }

    /**
     * An {@code ATTACH} or {@code DETACH PARTITION} partition qualified with a
     * schema other than {@code public} names a table sqlcj leaves unmodeled and
     * is ignored, like any other partition it does not model, so the modeled
     * table of the same unqualified name keeps its own link.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE events ATTACH PARTITION reporting.events_2026 DEFAULT;",
            "ALTER TABLE events DETACH PARTITION reporting.events_2026;"
        }
    )
    void shouldIgnoreAPartitionOfAnotherSchema(String statement) {
        Schema schema = partitionedSchema();

        assertEquals(schema, parser.parse(schema, statement));
        assertEquals("events", table(parser.parse(schema, statement), "events_2026").partitionOf());
    }

    /**
     * sqlcj models one namespace, so an unqualified and a
     * {@code public}-qualified table name are the same table: a
     * {@code CREATE TABLE}, an {@code ALTER TABLE}, and a {@code DROP TABLE}
     * written either way leave the same schema model. The qualifier is matched
     * without its SQL identifier delimiters and case-insensitively.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "users",
            "public.users",
            "\"public\".\"users\"",
            "PUBLIC.users",
            "\"PUBLIC\".users"
        }
    )
    void shouldModelAPublicQualifiedTableNameAsItsUnqualifiedName(String declaredName) {
        Schema schema = parser.parse(
            """
                CREATE TABLE %s (
                    id   BIGINT NOT NULL,
                    note TEXT
                );

                ALTER TABLE %s ADD COLUMN label VARCHAR(32);
                ALTER TABLE %s ALTER COLUMN note SET NOT NULL;
                """.formatted(declaredName, declaredName, declaredName)
        );

        assertEquals(List.of("users"), tableNames(schema));

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("note", ColumnType.TEXT, false),
                new Column("label", ColumnType.VARCHAR, true)
            ),
            table(schema, "users").columns()
        );

        assertEquals(
            List.of(),
            tableNames(parser.parse(schema, "DROP TABLE %s;".formatted(declaredName)))
        );
    }

    /**
     * A statement whose own table stands in a schema sqlcj does not model
     * cannot change what the schema models and is ignored before anything it
     * names is resolved, so neither its rejected clauses, its rejected actions,
     * nor its sources are resolved and a modeled table of the same unqualified
     * name is left alone.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TABLE reporting.users (code TEXT);",
            "CREATE TABLE IF NOT EXISTS reporting.users (code TEXT);",
            "CREATE TABLE reporting.copy (LIKE missing);",
            "CREATE TABLE reporting.copy PARTITION OF missing DEFAULT;",
            "CREATE TABLE reporting.copy OF missing_type;",
            "CREATE TABLE reporting.copy AS SELECT 1;",
            "ALTER TABLE reporting.users ADD COLUMN id TEXT;",
            "ALTER TABLE reporting.users DROP COLUMN id;",
            "ALTER TABLE reporting.users RENAME TO orders;",
            "ALTER TABLE reporting.users ALTER COLUMN name SET VISIBLE;",
            "ALTER TABLE reporting.users SET SCHEMA public;",
            "ALTER TABLE reporting.missing ADD COLUMN x INTEGER;",
            "ALTER TABLE \"reporting\".\"users\" DROP COLUMN id;",
            "DROP TABLE reporting.users;",
            "DROP TABLE reporting.missing;"
        }
    )
    void shouldIgnoreAStatementAboutATableOfAnotherSchema(String statement) {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(schema, parser.parse(schema, statement));
    }

    /**
     * A {@code DROP TABLE} carries on past a name qualified with a schema sqlcj
     * does not model, without failing, and removes the modeled tables it names
     * beside it.
     */
    @Test
    void shouldSkipTheDroppedNamesOfAnotherSchema() {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(
            List.of("users"),
            tableNames(parser.parse(schema, "DROP TABLE reporting.missing, orders;"))
        );
    }

    /**
     * An unreadable statement that opens as table or type DDL is ignored when
     * the object it names is qualified with a schema sqlcj does not model,
     * which is decided from the statement's tokens alone.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE reporting.users ALTER COLUMN name SET VISIBLE;",
            "ALTER TABLE ONLY reporting.users ALTER COLUMN name SET VISIBLE;",
            "ALTER TABLE IF EXISTS reporting.users ALTER COLUMN name SET VISIBLE;",
            "CREATE TABLE reporting.copy (id WITH OPTIONS NOT NULL);",
            "CREATE TABLE IF NOT EXISTS reporting.copy (id WITH OPTIONS NOT NULL);",
            "CREATE TYPE reporting.pair AS (a int, b);",
            "ALTER TYPE reporting.pair SET (RECEIVE = f);",
            "ALTER TYPE reporting.stage_setting ADD VALUE 'a', ADD VALUE 'b';"
        }
    )
    void shouldIgnoreAnUnreadableStatementQualifiedWithAnotherSchema(String statement) {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(schema, parser.parse(schema, statement));
    }

    /**
     * The same unreadable statements stay rejected when the object they name
     * stands in the one namespace sqlcj models, unqualified or
     * {@code public}-qualified.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE users ALTER COLUMN name SET VISIBLE;",
            "ALTER TABLE public.users ALTER COLUMN name SET VISIBLE;",
            "ALTER TABLE ONLY \"public\".\"users\" ALTER COLUMN name SET VISIBLE;",
            "CREATE TABLE public.copy (id WITH OPTIONS NOT NULL);",
            "CREATE TYPE public.pair AS (a int, b);"
        }
    )
    void shouldRejectAnUnreadableStatementOfTheModeledSchema(String statement) {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertThrows(SchemaParseException.class, () -> parser.parse(schema, statement));
    }

    /**
     * {@code ALTER TABLE ... SET SCHEMA public} leaves the table where it
     * already is, because sqlcj models that namespace.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE users SET SCHEMA public;",
            "ALTER TABLE users SET SCHEMA \"public\";",
            "ALTER TABLE users SET SCHEMA PUBLIC;"
        }
    )
    void shouldIgnoreSetSchemaPublicOfAModeledTable(String statement) {
        Schema schema = parser.parse(BASE_SCHEMA);

        assertEquals(schema, parser.parse(schema, statement));
    }

    /**
     * {@code ALTER TABLE ... SET SCHEMA} of any other schema moves the table
     * out of the one namespace sqlcj models, so the table is removed and the
     * remaining ones keep their order.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE users SET SCHEMA archive;",
            "ALTER TABLE users SET SCHEMA \"Archive\";"
        }
    )
    void shouldRemoveATableMovedToAnotherSchema(String statement) {
        assertEquals(List.of("orders"), tableNames(applied(statement)));
    }

    /**
     * {@code SET SCHEMA} of a table with modeled partitions is rejected naming
     * the action and the line its own statement begins on, because its
     * partitions would stay in the modeled namespace following a parent sqlcj
     * no longer models.
     */
    @Test
    void shouldRejectSetSchemaOfATableWithModeledPartitions() {
        Schema schema = partitionedSchema();

        SchemaParseException exception = assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, """
                ALTER TABLE events OWNER TO app;

                ALTER TABLE events SET SCHEMA archive;
                """)
        );

        assertEquals("Unsupported ALTER TABLE action: SET SCHEMA archive", exception.getMessage());
        assertEquals(3, exception.line());
    }

    /**
     * An unqualified and a {@code public}-qualified type name are the same
     * type, so a qualified {@code CREATE TYPE} replaces a modeled enum of that
     * name in its position rather than adding a second one, and every
     * {@code ALTER TYPE} action written that way acts on the modeled enum.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "stage_setting",
            "public.stage_setting",
            "\"public\".\"stage_setting\"",
            "PUBLIC.stage_setting"
        }
    )
    void shouldModelAPublicQualifiedTypeNameAsItsUnqualifiedName(String declaredName) {
        Schema schema = parser.parse(
            enumSchema(),
            """
                CREATE TYPE %s AS ENUM ('indoor', 'outdoor');

                ALTER TYPE %s ADD VALUE 'covered' BEFORE 'outdoor';
                ALTER TYPE %s RENAME VALUE 'indoor' TO 'inside';
                """.formatted(declaredName, declaredName, declaredName)
        );

        assertEquals(
            List.of(new EnumType("stage_setting", List.of("inside", "covered", "outdoor"))),
            schema.enums()
        );

        assertEquals(
            List.of(new EnumType("stage", List.of("inside", "covered", "outdoor"))),
            parser.parse(schema, "ALTER TYPE %s RENAME TO stage;".formatted(declaredName)).enums()
        );
    }

    /**
     * Every {@code CREATE TYPE} and {@code ALTER TYPE} of a type qualified with
     * a schema sqlcj does not model is ignored before anything it states is
     * resolved, so the modeled enum of the same unqualified name is left alone.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TYPE reporting.stage_setting AS ENUM ('indoor', 'indoor');",
            "ALTER TYPE reporting.stage_setting ADD VALUE 'covered';",
            "ALTER TYPE reporting.stage_setting ADD VALUE 'indoor';",
            "ALTER TYPE reporting.stage_setting ADD VALUE 'covered' AFTER 'missing';",
            "ALTER TYPE reporting.stage_setting RENAME VALUE 'indoor' TO 'inside';",
            "ALTER TYPE reporting.stage_setting RENAME TO stage;",
            "ALTER TYPE reporting.stage_setting SET SCHEMA public;",
            "ALTER TYPE reporting.stage_setting SET SCHEMA archive;",
            "ALTER TYPE \"reporting\".\"stage_setting\" ADD VALUE 'covered';"
        }
    )
    void shouldIgnoreATypeStatementOfAnotherSchema(String statement) {
        Schema schema = enumSchema();

        assertEquals(schema, parser.parse(schema, statement));
    }

    /**
     * {@code ALTER TYPE ... SET SCHEMA public} of a modeled enum leaves the
     * type where it already is, because sqlcj models that namespace.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TYPE stage_setting SET SCHEMA public;",
            "ALTER TYPE public.stage_setting SET SCHEMA \"public\";"
        }
    )
    void shouldIgnoreSetSchemaPublicOfAModeledEnum(String statement) {
        Schema schema = enumSchema();

        assertEquals(schema, parser.parse(schema, statement));
    }

    /**
     * A column whose declared type names a modeled enum qualified with
     * {@code public} is modeled as an enum column, scalar and array alike,
     * through every path that types a column, and a type qualified with any
     * other schema never resolves and is recorded with its declared text, as
     * an unmapped {@code public}-qualified type is.
     */
    @Test
    void shouldModelPublicQualifiedEnumColumnTypes() {
        Schema schema = parser.parse(
            enumSchema(),
            """
                CREATE TABLE stages (
                    setting  public.stage_setting NOT NULL,
                    covered  "public"."stage_setting",
                    past     public.stage_setting[],
                    quoted   "public"."stage_setting"[],
                    sized    public.stage_setting[4],
                    nested   public.stage_setting[][],
                    external reporting.stage_setting,
                    legacy   public.hstore[]
                );

                ALTER TABLE stages ADD COLUMN added public.stage_setting[];
                ALTER TABLE stages ALTER COLUMN covered TYPE "public"."stage_setting"[];
                """
        );

        assertEquals(
            List.of(
                new Column("setting", ColumnType.ENUM, false, null, "stage_setting"),
                new Column("covered", ColumnType.ENUM, true, null, "stage_setting", true),
                new Column("past", ColumnType.ENUM, true, null, "stage_setting", true),
                new Column("quoted", ColumnType.ENUM, true, null, "stage_setting", true),
                new Column("sized", ColumnType.ENUM, true, null, "stage_setting", true),
                new Column("nested", null, true, "PUBLIC.STAGE_SETTING[][]"),
                new Column("external", null, true, "REPORTING.STAGE_SETTING"),
                new Column("legacy", null, true, "PUBLIC.HSTORE[]"),
                new Column("added", ColumnType.ENUM, true, null, "stage_setting", true)
            ),
            table(schema, "stages").columns()
        );
    }

    /**
     * {@code citext} is an extension type, which {@code pg_dump} writes
     * qualified with the schema it was installed in, which is often not the
     * one the query group models, so a declaration of it is modeled under its
     * unqualified name and under any one schema qualifier alike, scalar and
     * array alike, through every path that types a column. A name of more
     * parts is recorded with its declared text, as any other unmapped type is.
     */
    @Test
    void shouldModelPublicQualifiedCitextColumnTypes() {
        Schema schema = parser.parse(
            """
                CREATE TABLE hosts (
                    handle   public.citext NOT NULL,
                    quoted   "public"."citext",
                    handles  public.citext[],
                    sized    public.citext[4],
                    nested   public.citext[][],
                    external reporting.citext
                );

                ALTER TABLE hosts ADD COLUMN added public.citext[];
                ALTER TABLE hosts ALTER COLUMN quoted TYPE "public"."citext"[];
                """
        );

        assertEquals(
            List.of(
                new Column("handle", ColumnType.CITEXT, false),
                new Column("quoted", ColumnType.CITEXT, true, null, null, true),
                new Column("handles", ColumnType.CITEXT, true, null, null, true),
                new Column("sized", ColumnType.CITEXT, true, null, null, true),
                new Column("nested", null, true, "PUBLIC.CITEXT[][]"),
                new Column("external", ColumnType.CITEXT, true),
                new Column("added", ColumnType.CITEXT, true, null, null, true)
            ),
            table(schema, "hosts").columns()
        );
    }

    /**
     * A query group that models a schema of its own models the tables, enum
     * types, and column types of that schema, named unqualified as a migration
     * history with a {@code search_path} writes them and qualified as
     * {@code pg_dump} writes them, exactly as it models {@code public}'s by
     * default.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "",
            "billing.",
            "\"billing\".",
            "BILLING."
        }
    )
    void shouldModelTheConfiguredNamespaceQualifiedAndUnqualifiedAlike(String qualifier) {
        Schema schema = parser.parse(
            new Schema("billing"),
            """
                CREATE TYPE %1$sinvoice_state AS ENUM ('draft', 'sent');

                CREATE TABLE %1$sinvoices (
                    id    BIGINT NOT NULL,
                    state %1$sinvoice_state NOT NULL,
                    note  TEXT
                );

                ALTER TABLE %1$sinvoices ADD COLUMN label VARCHAR(32);
                """.formatted(qualifier)
        );

        assertEquals("billing", schema.namespace());

        assertEquals(
            List.of(new EnumType("invoice_state", List.of("draft", "sent"))),
            schema.enums()
        );

        assertEquals(List.of("invoices"), tableNames(schema));

        assertEquals(
            List.of(
                new Column("id", ColumnType.BIGINT, false),
                new Column("state", ColumnType.ENUM, false, null, "invoice_state", false),
                new Column("note", ColumnType.TEXT, true),
                new Column("label", ColumnType.VARCHAR, true)
            ),
            table(schema, "invoices").columns()
        );

        assertEquals(
            List.of(),
            tableNames(parser.parse(schema, "DROP TABLE %sinvoices;".formatted(qualifier)))
        );
    }

    /**
     * {@code public} is a schema like any other: a group that models
     * {@code billing} ignores every statement whose own table or type stands in
     * {@code public}, so a {@code public} table of a modeled table's name is
     * left alone.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "CREATE TABLE public.invoices (code TEXT);",
            "ALTER TABLE public.invoices ADD COLUMN code TEXT;",
            "DROP TABLE public.invoices;",
            "CREATE TYPE public.invoice_state AS ENUM ('void');",
            "ALTER TYPE public.invoice_state ADD VALUE 'void';",
            "CREATE DOMAIN public.amount AS NUMERIC;",
            "DROP DOMAIN public.amount;",
            "CREATE VIEW public.open_invoices AS SELECT id FROM invoices;"
        }
    )
    void shouldIgnoreAPublicStatementUnderAConfiguredNamespace(String statement) {
        Schema schema = billingSchema();

        assertEquals(schema, parser.parse(schema, statement));
    }

    /**
     * {@code citext} stands in the schema its extension was installed in, which
     * is often not the one the group models, so a {@code citext} column of the
     * modeled schema, of {@code public}, and of any other one schema all map.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "citext",
            "public.citext",
            "billing.citext",
            "\"public\".\"citext\"",
            "extensions.citext"
        }
    )
    void shouldMapCitextOfAnySchemaUnderAConfiguredNamespace(String declaredType) {
        Schema schema = parser.parse(
            new Schema("billing"),
            """
                CREATE TABLE contacts (
                    handle %s NOT NULL
                );
                """.formatted(declaredType)
        );

        assertEquals(
            List.of(new Column("handle", ColumnType.CITEXT, false)),
            table(schema, "contacts").columns()
        );
    }

    /** The schema of a group that models {@code billing} rather than {@code public}. */
    private Schema billingSchema() {
        return parser.parse(
            new Schema("billing"),
            """
                CREATE TYPE invoice_state AS ENUM ('draft', 'sent');

                CREATE DOMAIN amount AS NUMERIC;

                CREATE TABLE invoices (
                    id    BIGINT NOT NULL,
                    state invoice_state NOT NULL,
                    total amount
                );
                """
        );
    }

    /** The schema whose {@code events} table the copying tests read. */
    private Schema partitionedSchema() {
        return parser.parse(
            parser.parse(SOURCE_SCHEMA),
            "CREATE TABLE events_2026 PARTITION OF events FOR VALUES FROM (1) TO (100);"
        );
    }

    private List<String> columnNames(Schema schema, String tableName) {
        return table(schema, tableName).columns().stream()
            .map(Column::name)
            .toList();
    }

    private List<String> columnSqlNames(Schema schema, String tableName) {
        return table(schema, tableName).columns().stream()
            .map(Column::sqlName)
            .toList();
    }

    /** A schema declaring the enum type the enum tests apply statements to. */
    private Schema enumSchema() {
        return parser.parse("CREATE TYPE stage_setting AS ENUM ('indoor', 'outdoor');");
    }

    /**
     * A schema declaring the enum type of {@link #enumSchema()} and one domain
     * over each kind of base the domain tests apply statements to.
     */
    private Schema domainSchema() {
        return parser.parse(
            enumSchema(),
            """
                CREATE DOMAIN positive AS integer;
                CREATE DOMAIN email_address AS citext;
                CREATE DOMAIN tag_list AS text[];
                CREATE DOMAIN price AS money;
                CREATE DOMAIN setting AS stage_setting;
                """
        );
    }

    /** The schema {@code statements} leave when applied to the base schema. */
    private Schema applied(String statements) {
        return parser.parse(parser.parse(BASE_SCHEMA), statements);
    }

    /** The message of the failure {@code statements} cause on the base schema. */
    private String failureMessage(String statements) {
        Schema schema = parser.parse(BASE_SCHEMA);

        return assertThrows(
            SchemaParseException.class,
            () -> parser.parse(schema, statements)
        )
            .getMessage();
    }

    private List<String> tableNames(Schema schema) {
        return schema.tables().stream()
            .map(Table::name)
            .toList();
    }

    /** The names of the views one schema records, in their recorded order. */
    private List<String> viewNames(Schema schema) {
        return schema.views().stream()
            .map(View::name)
            .toList();
    }

    private Table table(Schema schema, String tableName) {
        return schema.tables().stream()
            .filter(table -> table.name().equals(tableName))
            .findFirst()
            .orElseThrow();
    }

    @Test
    void shouldThrowSchemaParseExceptionForInvalidSql() {
        String sql = """
            CREATE TABLE users (
                id BIGINT NOT NULL,
            """;

        assertThrows(
            SchemaParseException.class,
            () -> parser.parse(sql)
        );
    }

    /**
     * A statement that names a table sqlcj does not model suggests the modeled
     * table closest to the written name, wherever that name is resolved.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ALTER TABLE usrs ADD COLUMN note TEXT;",
            "DROP TABLE usrs;",
            "CREATE TABLE copies (LIKE usrs);"
        }
    )
    void shouldSuggestTheClosestModeledTable(String statement) {
        assertEquals(
            "Table not found in schema: usrs. Did you mean 'users'?",
            failureMessage(statement)
        );
    }

    /** A name no modeled table is close to keeps the rejection unchanged. */
    @Test
    void shouldSuggestNoTableForAFarName() {
        assertEquals(
            "Table not found in schema: payments",
            failureMessage("DROP TABLE payments;")
        );
    }

    /**
     * A source qualified with a schema sqlcj does not model gets no suggestion,
     * because what fails is its schema and not its spelling.
     */
    @Test
    void shouldSuggestNoTableForASourceOfAnotherSchema() {
        Schema schema = parser.parse("CREATE TABLE authors (id BIGINT NOT NULL);");

        assertEquals(
            "Table not found in schema: x.authors",
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, "CREATE TABLE copies (LIKE x.authors);")
            )
                .getMessage()
        );
    }

    /**
     * Two equally close tables are a tie, which declaration order decides, so
     * the suggestion is deterministic.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "CREATE TABLE notes (id BIGINT); CREATE TABLE nodes (id BIGINT);|notes",
            "CREATE TABLE nodes (id BIGINT); CREATE TABLE notes (id BIGINT);|nodes"
        }
    )
    void shouldDecideATieBetweenTablesByDeclarationOrder(String declarations, String suggested) {
        Schema schema = parser.parse(declarations);

        assertEquals(
            "Table not found in schema: nores. Did you mean '%s'?".formatted(suggested),
            assertThrows(
                SchemaParseException.class,
                () -> parser.parse(schema, "DROP TABLE nores;")
            )
                .getMessage()
        );
    }

    /**
     * A column keeps the declared name of its domain through every change that
     * is not one of its type, in the tables that copy it as well, and records
     * none for another type, an array of a domain included.
     */
    @Test
    void shouldKeepTheDomainOfAColumn() {
        Schema schema = parser.parse(
            """
                CREATE TYPE state AS ENUM ('open');
                CREATE DOMAIN "Email" AS text;
                CREATE DOMAIN work_email AS "Email";
                CREATE DOMAIN phase AS state;
                CREATE TABLE people (
                    mail  public."Email",
                    work  work_email,
                    phase phase,
                    mails "Email"[],
                    name  text
                ) PARTITION BY LIST (name);
                CREATE TABLE copies (LIKE people);
                CREATE TABLE rest PARTITION OF people DEFAULT;
                ALTER TABLE people ALTER COLUMN mail SET NOT NULL;
                ALTER TABLE people RENAME COLUMN mail TO address;
                ALTER TYPE state RENAME TO status;
                ALTER TABLE people ADD COLUMN second email;
                """
        );

        assertEquals(
            Arrays.asList("Email", "work_email", "phase", null, null, "Email"),
            domains(schema, "people")
        );
        assertEquals(domains(schema, "people"), domains(schema, "rest"));
        assertEquals(
            Arrays.asList("Email", "work_email", "phase", null, null),
            domains(schema, "copies")
        );
    }

    /** A renamed domain is renamed on every column of it and of no other. */
    @ParameterizedTest
    @ValueSource(strings = { "ALTER DOMAIN email RENAME TO mail;", "ALTER TYPE email RENAME TO mail;" })
    void shouldRenameTheDomainOfAColumn(String rename) {
        Schema schema = parser.parse(
            """
                CREATE DOMAIN email AS text;
                CREATE DOMAIN work_email AS email;
                CREATE TABLE people (mail Email, work work_email, name text);
                """ + rename
        );

        assertEquals(Arrays.asList("mail", "work_email", null), domains(schema, "people"));
    }

    /** A changed type replaces the domain of its column. */
    @Test
    void shouldReplaceTheDomainOfARetypedColumn() {
        Schema schema = parser.parse(
            """
                CREATE DOMAIN email AS text;
                CREATE DOMAIN work_email AS text;
                CREATE TABLE people (a email, b email, c text);
                ALTER TABLE people
                    ALTER COLUMN a TYPE text,
                    ALTER COLUMN b TYPE work_email,
                    ALTER COLUMN c TYPE email;
                """
        );

        assertEquals(Arrays.asList(null, "work_email", "email"), domains(schema, "people"));
    }

    /** The same column, declared with the domain of the given name. */
    private Column ofDomain(String domain, Column column) {
        return new Column(
            column.name(),
            column.type(),
            column.nullable(),
            column.unsupportedType(),
            column.enumType(),
            column.array(),
            column.blankPadded(),
            column.sqlName(),
            domain,
            null
        );
    }

    private List<String> domains(Schema schema, String tableName) {
        return schema.tables()
            .stream()
            .filter(table -> table.name().equals(tableName))
            .flatMap(table -> table.columns().stream())
            .map(Column::domain)
            .toList();
    }
}
