package org.sqlcj.compiler;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.PGConnection;
import org.postgresql.ds.PGSimpleDataSource;
import org.postgresql.util.PSQLException;
import org.sqlcj.TestPostgres;
import org.sqlcj.config.Config;
import org.sqlcj.config.JavaConfig;
import org.sqlcj.config.SqlConfig;
import org.sqlcj.runtime.JdbcQueryExecutor;
import org.sqlcj.runtime.JdbcTransactions;
import org.sqlcj.runtime.QueryExecutor;
import org.sqlcj.runtime.exception.CheckViolationException;
import org.sqlcj.runtime.exception.ForeignKeyViolationException;
import org.sqlcj.runtime.exception.NotNullViolationException;
import org.sqlcj.runtime.exception.QueryCardinalityException;
import org.sqlcj.runtime.exception.QueryExecutionException;
import org.sqlcj.runtime.exception.QueryTimeoutException;
import org.sqlcj.runtime.exception.TransactionConflictException;
import org.sqlcj.runtime.exception.UniqueViolationException;
import org.sqlcj.runtime.exception.UnmappableValueException;
import org.sqlcj.runtime.type.SqlInterval;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Executes the compiler pipeline end to end against a real PostgreSQL
 * instance: the accepted schema snapshot is run as PostgreSQL DDL, the
 * generated Java is compiled, and the generated classes are executed through
 * the JDBC runtime.
 *
 * <p>The whole class is skipped when Docker is unavailable, so that
 * {@code mvn test} stays runnable without Docker. Setting
 * {@code -Dsqlcj.test.requireDocker=true}, as continuous integration does,
 * turns an unavailable Docker into a failure instead of a skip.
 */
@EnabledIf("dockerAvailable")
class PostgresIntegrationTest {

    /**
     * System property that forbids skipping these tests. Continuous
     * integration sets it so that a broken Docker environment fails the build
     * instead of silently reducing coverage.
     */
    private static final String REQUIRE_DOCKER_PROPERTY = "sqlcj.test.requireDocker";

    /** The configured query-group name, which generates {@code UsersRepository}. */
    private static final String GROUP = "Users";

    private static final String SCHEMA = """
        CREATE TABLE users
        (
            id          BIGINT PRIMARY KEY,
            code        INTEGER NOT NULL,
            score       SMALLINT,
            name        VARCHAR(255),
            bio         TEXT,
            active      BOOLEAN,
            birth_date  DATE,
            created_at  TIMESTAMP,
            balance     DECIMAL(10, 2),
            serial_id   SERIAL,
            revision    BIGSERIAL,
            external_id UUID,
            updated_at  TIMESTAMP(3) WITH TIME ZONE
        );
        """;

    /**
     * A snapshot whose table-level foreign key and check constraints are
     * accepted and ignored by the schema parser, together with the column
     * defaults and named constraints that surround them.
     */
    private static final String CONSTRAINT_SCHEMA = """
        CREATE TABLE customers
        (
            id   BIGINT       NOT NULL,
            name VARCHAR(255) NOT NULL,
            CONSTRAINT customers_pk PRIMARY KEY (id),
            CONSTRAINT customers_name_unique UNIQUE (name)
        );

        CREATE TABLE customer_orders
        (
            id          BIGINT  NOT NULL,
            customer_id BIGINT  NOT NULL,
            quantity    INTEGER NOT NULL DEFAULT 1,
            status      VARCHAR(32) DEFAULT 'new',
            created_at  TIMESTAMP   DEFAULT now(),
            PRIMARY KEY (id),
            CONSTRAINT customer_orders_customer_fk FOREIGN KEY (customer_id)
                REFERENCES customers (id) ON DELETE CASCADE,
            CONSTRAINT customer_orders_quantity_check CHECK (quantity > 0),
            CHECK (status <> '')
        );
        """;

    /**
     * A snapshot that declares every supported type through its PostgreSQL
     * spelling, including the serial spellings, which PostgreSQL fills from
     * their own sequences.
     */
    private static final String ALIAS_SCHEMA = """
        CREATE TABLE user_aliases
        (
            id           INT8 PRIMARY KEY,
            code         INT4 NOT NULL,
            score        INT2,
            label        CHARACTER VARYING(20),
            tag          CHAR(3),
            initials     CHARACTER(3),
            created_at   TIMESTAMP(3) WITHOUT TIME ZONE,
            updated_at   TIMESTAMPTZ,
            small_serial SMALLSERIAL,
            serial_two   SERIAL2,
            serial_four  SERIAL4,
            serial_eight SERIAL8
        );
        """;

    /**
     * A snapshot whose key column states neither {@code NOT NULL} nor a value
     * of its own, as PostgreSQL fills and forbids a null in an identity key.
     */
    private static final String IDENTITY_KEY_SCHEMA = """
        CREATE TABLE sessions
        (
            id   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
            note TEXT
        );
        """;

    /**
     * A snapshot of a membership relation, whose rows a read reaches only
     * through an {@code EXISTS} subquery.
     */
    private static final String MEMBERSHIP_SCHEMA = """
        CREATE TABLE teams
        (
            id   BIGINT PRIMARY KEY,
            name VARCHAR(255) NOT NULL
        );

        CREATE TABLE memberships
        (
            team_id BIGINT      NOT NULL,
            role    VARCHAR(32) NOT NULL
        );
        """;

    /**
     * A snapshot whose {@code orders} rows name the {@code customers} row they
     * belong to, which is the shape a column added to {@code orders} after
     * generation would otherwise shift the email of.
     */
    private static final String PROBE_SCHEMA = """
        CREATE TABLE customers
        (
            id    BIGINT PRIMARY KEY,
            email VARCHAR(255)
        );

        CREATE TABLE orders
        (
            id          BIGINT PRIMARY KEY,
            customer_id BIGINT NOT NULL,
            total       DECIMAL(10, 2)
        );
        """;

    /**
     * A snapshot of a table whose database copy holds one column it does not
     * state, which the test creates itself.
     */
    private static final String DRIFTED_ITEM_SCHEMA = """
        CREATE TABLE drifted_items
        (
            id    BIGINT PRIMARY KEY,
            label VARCHAR(255)
        );
        """;

    /**
     * A snapshot whose names PostgreSQL stores differently from their
     * declaration: the undelimited ones folded to lower case and the delimited
     * ones as they are written.
     */
    private static final String FOLDED_NAME_SCHEMA = """
        CREATE TABLE MixedItems
        (
            Item_Id BIGINT PRIMARY KEY,
            "Label" VARCHAR(255)
        );

        CREATE TABLE "DelimitedItems"
        (
            "Item Id" BIGINT PRIMARY KEY,
            Note      VARCHAR(255)
        );
        """;

    /**
     * A snapshot whose two tables share the {@code team_id} join column in two
     * widths, so a merged column takes the wider of them, as PostgreSQL
     * resolves it.
     */
    private static final String MERGED_JOIN_SCHEMA = """
        CREATE TABLE teams
        (
            team_id INTEGER PRIMARY KEY,
            name    VARCHAR(255) NOT NULL
        );

        CREATE TABLE memberships
        (
            team_id BIGINT      NOT NULL,
            role    VARCHAR(32) NOT NULL
        );
        """;

    /**
     * A snapshot that declares every accepted floating-point, binary, and time
     * spelling, the {@code FLOAT} spellings whose precision selects
     * {@code REAL} and {@code DOUBLE PRECISION} included, each of them nullable
     * so that one row can carry values and another can carry nulls.
     */
    private static final String MEASUREMENT_SCHEMA = """
        CREATE TABLE measurements
        (
            id        BIGINT PRIMARY KEY,
            amount    REAL,
            ratio     FLOAT4,
            rate      FLOAT(24),
            total     DOUBLE PRECISION,
            average   FLOAT8,
            weight    FLOAT,
            payload   BYTEA,
            opened_at TIME,
            closed_at TIME(3) WITHOUT TIME ZONE
        );
        """;

    /**
     * A snapshot declaring one column of every type a set operation resolves,
     * so that one branch can select each of them.
     */
    private static final String READING_SCHEMA = """
        CREATE TABLE readings
        (
            id          BIGINT PRIMARY KEY,
            tiny        SMALLINT,
            counted     INTEGER,
            total       BIGINT,
            amount      NUMERIC(10, 2),
            ratio       REAL,
            average     DOUBLE PRECISION,
            label       VARCHAR(50),
            note        TEXT,
            taken_on    DATE,
            taken_at    TIMESTAMP,
            recorded_at TIMESTAMPTZ
        );
        """;

    /**
     * A snapshot of a table that refers to itself, which a recursive query
     * walks from a root row down its children.
     */
    private static final String CATEGORY_SCHEMA = """
        CREATE TABLE categories
        (
            id        BIGINT PRIMARY KEY,
            parent_id BIGINT,
            name      VARCHAR(100) NOT NULL
        );
        """;

    /**
     * One set operation type rule: the two columns its branches select, the
     * Java type sqlcj resolves them to, and PostgreSQL's own name for the
     * column type it resolves the same query to.
     */
    private record SetOperationTypeRule(
        String name,
        String first,
        String second,
        Class<?> javaType,
        String postgresType
    ) {

        /** The set operation this rule resolves the result column type of. */
        private String sql() {
            return "SELECT %s AS value FROM readings UNION ALL SELECT %s FROM readings"
                .formatted(first, second);
        }
    }

    /**
     * Every type rule a set operation resolves by widening, in both branch
     * orders where the order decides the result, and both branch orders of the
     * character types, which resolve to the first branch's type.
     */
    private static final List<SetOperationTypeRule> SET_OPERATION_TYPE_RULES = List.of(
        new SetOperationTypeRule("WiderInteger", "tiny", "counted", Integer.class, "int4"),
        new SetOperationTypeRule("WiderBigint", "counted", "total", Long.class, "int8"),
        new SetOperationTypeRule("WiderNumeric", "total", "amount", BigDecimal.class, "numeric"),
        new SetOperationTypeRule("WiderReal", "amount", "ratio", Float.class, "float4"),
        new SetOperationTypeRule("WiderDouble", "ratio", "average", Double.class, "float8"),
        new SetOperationTypeRule("WidestDouble", "average", "tiny", Double.class, "float8"),
        new SetOperationTypeRule("NarrowerInteger", "counted", "tiny", Integer.class, "int4"),
        new SetOperationTypeRule(
            "WiderTimestamp",
            "taken_on",
            "taken_at",
            LocalDateTime.class,
            "timestamp"
        ),
        new SetOperationTypeRule(
            "WiderTimestamptz",
            "taken_at",
            "recorded_at",
            OffsetDateTime.class,
            "timestamptz"
        ),
        new SetOperationTypeRule(
            "WidestTimestamptz",
            "recorded_at",
            "taken_on",
            OffsetDateTime.class,
            "timestamptz"
        ),
        new SetOperationTypeRule(
            "NarrowerTimestamp",
            "taken_at",
            "taken_on",
            LocalDateTime.class,
            "timestamp"
        ),
        new SetOperationTypeRule("FirstVarchar", "label", "note", String.class, "varchar"),
        new SetOperationTypeRule("FirstText", "note", "label", String.class, "text")
    );

    /**
     * A snapshot declaring one nullable column of each JSON spelling, so that
     * one row can carry JSON text and another can carry nulls.
     */
    private static final String DOCUMENT_SCHEMA = """
        CREATE TABLE documents
        (
            id       BIGINT PRIMARY KEY,
            payload  JSON,
            config   JSONB
        );
        """;

    /**
     * A snapshot declaring the integer, text, and {@code JSONB} columns that
     * type a placeholder of {@code IS [NOT] DISTINCT FROM}, of a
     * regular-expression match, and of a comparison with a {@code ->>} result,
     * each nullable so that one row can carry nulls.
     */
    private static final String MATCH_SCHEMA = """
        CREATE TABLE probes
        (
            id   BIGINT PRIMARY KEY,
            n    INT,
            name TEXT,
            meta JSONB
        );
        """;

    /**
     * A snapshot declaring the columns an aggregate-typed {@code HAVING}
     * comparison, an {@code array_agg}, and a projected JSON text path read:
     * a grouping key, a numeric column, an enum column, and a nullable
     * {@code JSONB} column, so that one row can carry a JSON object, one a
     * JSON {@code null} key, and one no document at all.
     */
    private static final String SHIPMENT_SCHEMA = """
        CREATE TYPE shipment_state AS ENUM ('packed', 'shipped');

        CREATE TABLE shipments
        (
            id       BIGINT PRIMARY KEY,
            route_id BIGINT NOT NULL,
            weight   DECIMAL(10, 2),
            state    shipment_state,
            metadata JSONB
        );
        """;

    /**
     * A snapshot of enum types whose names only quotes reach — one with an
     * upper-case letter, one with a space, one that is a reserved word, and one
     * a rename gave such a name — beside one that needs none.
     */
    private static final String QUOTED_ENUM_SCHEMA = """
        CREATE TYPE "Kind" AS ENUM ('first', 'second');
        CREATE TYPE "User Role" AS ENUM ('first', 'second');
        CREATE TYPE "order" AS ENUM ('first', 'second');
        CREATE TYPE grade AS ENUM ('first', 'second');
        ALTER TYPE grade RENAME TO "Level";
        CREATE TYPE Mood AS ENUM ('first', 'second');

        CREATE TABLE labels
        (
            id    BIGINT PRIMARY KEY,
            kind  "Kind" NOT NULL,
            role  "User Role" NOT NULL,
            place "order" NOT NULL,
            level "Level" NOT NULL,
            mood  Mood NOT NULL
        );
        """;

    /**
     * A snapshot declaring a nullable scalar and a nullable one-dimensional
     * array column of {@code citext} and of each network address type, so that
     * one row can carry values of every one of them and another can carry
     * nulls. {@code citext} comes from an extension, which the schema installs
     * and the schema parser ignores.
     */
    private static final String NETWORK_SCHEMA = """
        CREATE EXTENSION IF NOT EXISTS citext;

        CREATE TABLE network_values
        (
            id        BIGINT PRIMARY KEY,
            handle    CITEXT,
            address   INET,
            network   CIDR,
            mac       MACADDR,
            mac8      MACADDR8,
            handles   CITEXT[],
            addresses INET[],
            networks  CIDR[],
            macs      MACADDR[],
            mac8s     MACADDR8[]
        );
        """;

    /**
     * A snapshot declaring a nullable scalar and a nullable one-dimensional
     * array {@code INTERVAL} column beside the instant an interval window is
     * measured from, so that one row can carry interval values, one can carry
     * nulls, and a read can filter on {@code now() - :age::interval}.
     */
    private static final String INTERVAL_SCHEMA = """
        CREATE TABLE duration_values
        (
            id         BIGINT PRIMARY KEY,
            age        INTERVAL,
            ages       INTERVAL[],
            created_at TIMESTAMP WITH TIME ZONE
        );
        """;

    /**
     * A snapshot that states {@code NOT NULL} for one scalar, one enum, one
     * {@code INTERVAL}, and one array column, beside
     * {@link #DRIFT_DATABASE_SCHEMA}, which is the same table as the database
     * holds it: every one of those columns allows {@code NULL} there. The two
     * together are schema drift between the snapshot sqlcj generates from and
     * the database the generated code runs against.
     */
    private static final String DRIFT_SCHEMA = """
        CREATE TYPE drift_setting AS ENUM ('indoor', 'outdoor');

        CREATE TABLE drifted
        (
            id      BIGINT PRIMARY KEY,
            counted INTEGER       NOT NULL,
            setting drift_setting NOT NULL,
            age     INTERVAL      NOT NULL,
            tags    TEXT[]        NOT NULL
        );
        """;

    /** The drifted table as the database holds it, with nullable columns. */
    private static final String DRIFT_DATABASE_SCHEMA = """
        CREATE TYPE drift_setting AS ENUM ('indoor', 'outdoor');

        CREATE TABLE drifted
        (
            id      BIGINT PRIMARY KEY,
            counted INTEGER,
            setting drift_setting,
            age     INTERVAL,
            tags    TEXT[]
        );
        """;

    /**
     * A snapshot declaring an enum type and a {@code NOT NULL} column of it,
     * which the database then gains one more label of. It is the drift a
     * migration leaves between a build generated before it and the database
     * after it: a row holding the added label carries a value the generated
     * enum cannot represent.
     */
    private static final String LABEL_DRIFT_SCHEMA = """
        CREATE TYPE drift_setting AS ENUM ('indoor', 'outdoor');

        CREATE TABLE drifted
        (
            id      BIGINT PRIMARY KEY,
            setting drift_setting NOT NULL
        );
        """;

    /**
     * A snapshot declaring one domain over each kind of base a domain may
     * have, beside the tables whose columns name them. The
     * {@code email_address} domain is written exactly as {@code pg_dump} does
     * for a domain with an operator check, which sqlcj's parser cannot read,
     * and {@code note} is a column of a {@code NOT NULL} domain read through a
     * left join.
     */
    private static final String DOMAIN_SCHEMA = """
        CREATE EXTENSION IF NOT EXISTS citext;

        CREATE TYPE stage_setting AS ENUM ('indoor', 'outdoor');

        CREATE DOMAIN public.email_address AS public.citext
            CONSTRAINT email_address_check
            CHECK ((VALUE OPERATOR(public.~~) '%@%'::public.citext));

        CREATE DOMAIN positive AS integer CHECK (VALUE > 0);

        CREATE DOMAIN contact_setting AS stage_setting;

        CREATE DOMAIN tag_list AS text[];

        CREATE DOMAIN required_text AS text NOT NULL;

        CREATE TABLE contacts
        (
            id       BIGINT PRIMARY KEY,
            email    public.email_address NOT NULL,
            priority positive,
            setting  contact_setting,
            tags     tag_list
        );

        CREATE TABLE contact_notes
        (
            id         BIGINT PRIMARY KEY,
            contact_id BIGINT,
            note       required_text NOT NULL
        );
        """;

    /**
     * A snapshot whose enum type is declared and then extended in the order the
     * statements state, so the modeled labels are PostgreSQL's own sort order.
     * The added labels are not used by this DDL itself, which PostgreSQL
     * forbids inside the transaction that adds them.
     */
    private static final String STAGE_EVENT_SCHEMA = """
        CREATE TYPE stage_setting AS ENUM ('indoor', 'outdoor');

        ALTER TYPE stage_setting ADD VALUE 'covered' BEFORE 'outdoor';

        ALTER TYPE stage_setting ADD VALUE 'open air' AFTER 'outdoor';

        ALTER TYPE stage_setting ADD VALUE IF NOT EXISTS 'indoor';

        CREATE TABLE stage_events
        (
            id      BIGINT PRIMARY KEY,
            setting stage_setting,
            title   VARCHAR(255)
        );
        """;

    /**
     * A snapshot that replaces its enum type the way a migration does: the
     * replacement is declared beside the original type, the enum column and the
     * enum array column are retyped, the original type is dropped, and the
     * replacement is renamed onto its name. One of its labels is then renamed,
     * so PostgreSQL and sqlcj both end with one type named
     * {@code stage_setting} carrying the replacement's labels.
     */
    private static final String REPLACED_STAGE_SETTING_SCHEMA = """
        CREATE TYPE stage_setting AS ENUM ('indoor', 'outdoor');

        CREATE TABLE stage_events
        (
            id      BIGINT PRIMARY KEY,
            setting stage_setting,
            past    stage_setting[],
            title   VARCHAR(255)
        );

        CREATE TYPE stage_setting_new AS ENUM ('indoor', 'covered', 'outdoor');

        ALTER TABLE stage_events
            ALTER COLUMN setting TYPE stage_setting_new
                USING setting::text::stage_setting_new;

        ALTER TABLE stage_events
            ALTER COLUMN past TYPE stage_setting_new[]
                USING past::text[]::stage_setting_new[];

        DROP TYPE stage_setting;

        ALTER TYPE stage_setting_new RENAME TO stage_setting;

        ALTER TYPE stage_setting RENAME VALUE 'covered' TO 'partly covered';
        """;

    /**
     * A snapshot declaring a one-dimensional array of every element type sqlcj
     * maps: each mapped scalar type other than {@code BYTEA}, {@code JSON}, and
     * {@code JSONB}, and a declared enum type.
     */
    private static final String ARRAY_SCHEMA = """
        CREATE TYPE stage_setting AS ENUM ('indoor', 'outdoor');

        CREATE TABLE array_values
        (
            id        BIGINT PRIMARY KEY,
            codes     INTEGER[],
            keys      BIGINT[],
            scores    SMALLINT[],
            flags     BOOLEAN[],
            labels    VARCHAR(20)[],
            notes     TEXT[],
            days      DATE[],
            times     TIME[],
            moments   TIMESTAMP[],
            instants  TIMESTAMPTZ[],
            amounts   NUMERIC(10, 2)[],
            ratios    REAL[],
            weights   DOUBLE PRECISION[],
            externals UUID[],
            past      stage_setting[],
            marks     CHAR(3)[]
        );
        """;

    /** The array columns of {@link #ARRAY_SCHEMA}, in schema order. */
    private static final List<String> ARRAY_COLUMNS = List.of(
        "codes",
        "keys",
        "scores",
        "flags",
        "labels",
        "notes",
        "days",
        "times",
        "moments",
        "instants",
        "amounts",
        "ratios",
        "weights",
        "externals",
        "past",
        "marks"
    );

    /**
     * A snapshot reproducing the schema constructs of sqlc's {@code booktest}
     * fixture with sqlcj's own names: two tables keyed by {@code SERIAL} with
     * an inline foreign key reference, a unique defaulted text column, an enum
     * column defaulting to a label, an integer column named {@code year}, a
     * {@code timestamptz} column, a {@code varchar[]} column defaulting to the
     * empty array, single- and two-column indexes, and a dollar-quoted
     * {@code plpgsql} function followed by one more index.
     */
    private static final String CATALOG_SCHEMA = """
        CREATE TABLE studios
        (
            studio_id SERIAL PRIMARY KEY,
            name      text NOT NULL DEFAULT ''
        );

        CREATE INDEX studios_name_idx ON studios (name);

        CREATE TYPE album_kind AS ENUM ('STUDIO', 'LIVE');

        CREATE TABLE albums
        (
            album_id   SERIAL PRIMARY KEY,
            studio_id  integer NOT NULL REFERENCES studios (studio_id),
            catalog_no text NOT NULL DEFAULT '' UNIQUE,
            kind       album_kind NOT NULL DEFAULT 'STUDIO',
            title      text NOT NULL DEFAULT '',
            year       integer NOT NULL DEFAULT 2000,
            released   timestamptz NOT NULL DEFAULT now(),
            tags       varchar[] NOT NULL DEFAULT '{}'
        );

        CREATE INDEX albums_title_year_idx ON albums (title, year);

        CREATE FUNCTION greet_listener(text) RETURNS text AS $$
        BEGIN
            RETURN CONCAT('hello ', $1);
        END;
        $$ LANGUAGE plpgsql;

        CREATE INDEX albums_kind_idx ON albums (kind);
        """;

    /**
     * Queries whose shapes mirror {@code booktest}'s {@code GetBook},
     * {@code CreateBook}, {@code UpdateBook}, and {@code UpdateBookISBN}: a
     * full-row read by key, a seven-column insert returning the full row, an
     * update of a text and an array column by key, and an update whose third
     * assignment binds {@code $4} while the key binds {@code $3}, together with
     * a read of unqualified columns over a {@code LEFT JOIN} filtered by a cast
     * array placeholder compared with {@code &&}.
     */
    private static final String CATALOG_QUERIES = """
        -- name: GetAlbum :one
        SELECT *
        FROM albums
        WHERE album_id = $1;

        -- name: CreateAlbum :one
        INSERT INTO albums (
            studio_id,
            catalog_no,
            kind,
            title,
            year,
            released,
            tags
        )
        VALUES (
            $1, $2, $3, $4, $5, $6, $7
        )
        RETURNING *;

        -- name: UpdateAlbum :exec
        UPDATE albums
        SET title = $1, tags = $2
        WHERE album_id = $3;

        -- name: UpdateAlbumCatalogNo :exec
        UPDATE albums
        SET title = $1, tags = $2, catalog_no = $4
        WHERE album_id = $3;

        -- name: ListAlbumsByTags :many
        SELECT album_id, title, name, catalog_no, tags
        FROM albums
        LEFT JOIN studios ON albums.studio_id = studios.studio_id
        WHERE tags && $1::varchar[];
        """;

    /**
     * Queries used by the caller-owned transaction tests: an affected-row
     * write, a returning write, and a read.
     */
    private static final String TRANSACTION_QUERIES = """
        -- name: InsertUser :exec
        INSERT INTO users (id, code, name)
        VALUES ($1, $2, $3);

        -- name: InsertUserReturningRow :one
        INSERT INTO users (id, code, name)
        VALUES ($1, $2, $3)
        RETURNING id, name;

        -- name: ListUserNames :many
        SELECT name
        FROM users
        ORDER BY id;
        """;

    /**
     * Queries used by the batch tests: a batch insert, update, and delete of
     * the {@code users} table.
     */
    private static final String BATCH_QUERIES = """
        -- name: InsertUsers :batchexec
        INSERT INTO users (id, code, name)
        VALUES ($1, $2, $3);

        -- name: RenameUsers :batchexec
        UPDATE users
        SET name = $2
        WHERE id = $1;

        -- name: DeleteUsers :batchexec
        DELETE
        FROM users
        WHERE id = $1;
        """;

    /**
     * One operation of every kind that sends SQL, used by the test that reads
     * the statement PostgreSQL records for the session: a read, an
     * affected-row write, a returning write, and a batch insert.
     */
    private static final String COMMENTED_QUERIES = """
        -- name: FindUserName :one
        SELECT name
        FROM users
        WHERE id = $1;

        -- name: RenameUser :exec
        UPDATE users
        SET name = $2
        WHERE id = $1;

        -- name: InsertUserReturningName :one
        INSERT INTO users (id, code, name)
        VALUES ($1, $2, $3)
        RETURNING name;

        -- name: InsertUsers :batchexec
        INSERT INTO users (id, code, name)
        VALUES ($1, $2, $3);
        """;

    /**
     * Writes used by the constraint tests, each declared once as a single
     * operation and once as a batch of the same statement, over the tables
     * whose unique, foreign-key, not-null, and check constraints they break.
     */
    private static final String CONSTRAINT_WRITE_QUERIES = """
        -- name: InsertCustomer :exec
        INSERT INTO customers (id, name)
        VALUES ($1, $2);

        -- name: InsertCustomers :batchexec
        INSERT INTO customers (id, name)
        VALUES ($1, $2);

        -- name: InsertOrder :exec
        INSERT INTO customer_orders (id, customer_id, quantity)
        VALUES ($1, $2, $3);

        -- name: InsertOrders :batchexec
        INSERT INTO customer_orders (id, customer_id, quantity)
        VALUES ($1, $2, $3);

        -- name: InsertUnnamedCustomer :exec
        INSERT INTO customers (id)
        VALUES ($1);

        -- name: InsertUnnamedCustomers :batchexec
        INSERT INTO customers (id)
        VALUES ($1);
        """;

    /**
     * Queries used by the conflict and timeout tests: one read that takes the
     * transaction's snapshot and the same write as a single operation and as a
     * batch.
     */
    private static final String CONFLICT_QUERIES = """
        -- name: ListUserNames :many
        SELECT name
        FROM users
        ORDER BY id;

        -- name: RenameUser :exec
        UPDATE users
        SET name = $2
        WHERE id = $1;

        -- name: RenameUsers :batchexec
        UPDATE users
        SET name = $2
        WHERE id = $1;
        """;

    /**
     * Queries used by the cardinality test: the same predicate on the
     * non-unique {@code code} column declared with each result annotation.
     */
    private static final String CARDINALITY_QUERIES = """
        -- name: GetUserByCode :one
        SELECT id, name
        FROM users
        WHERE code = $1;

        -- name: FindUserByCode :optional
        SELECT id, name
        FROM users
        WHERE code = $1;

        -- name: ListUsersByCode :many
        SELECT id, name
        FROM users
        WHERE code = $1
        ORDER BY id;
        """;

    /** The first migration file of the migration-directory fixture. */
    private static final String REGION_MIGRATION = """
        CREATE TABLE region (
            code  text PRIMARY KEY,
            title text NOT NULL
        );
        """;

    /**
     * The second migration file, without the {@code COMMENT ON TYPE} statement
     * sqlcj does not model, so that the directory loads.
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

        COMMENT ON TABLE stages IS 'Places where performances happen';
        COMMENT ON COLUMN stages.handle IS 'Appears in public links';
        """;

    /** The third migration file, which reshapes the table the second creates. */
    private static final String RESHAPE_STAGE_MIGRATION = """
        ALTER TABLE stages RENAME TO stage;
        ALTER TABLE stage DROP COLUMN legacy_code;
        ALTER TABLE stage ADD COLUMN opened_at TIMESTAMP NOT NULL DEFAULT now();
        """;

    /**
     * Queries over the tables the migration directory leaves, including an
     * insert that writes {@code NOW()} between its placeholders before
     * returning the generated key.
     */
    private static final String MIGRATED_QUERIES = """
        -- name: CreateRegion :one
        INSERT INTO region (code, title) VALUES ($1, $2) RETURNING *;

        -- name: GetStage :one
        SELECT id, handle, title, region, opened_at FROM stage WHERE handle = $1 AND region = $2;

        -- name: CreateStage :one
        INSERT INTO stage (handle, title, region, opened_at, setting, past_settings, keywords)
        VALUES ($1, $2, $3, NOW(), $4, $5, $6) RETURNING id;
        """;

    /**
     * A history whose later statements reach the view recorded before them: it
     * drops the {@code NOT NULL} of a column that view reads, renames the enum
     * type of another, and creates a second view afterwards.
     */
    private static final String JOURNAL_HISTORY = """
        CREATE TYPE journal_mood AS ENUM ('calm', 'tense');

        CREATE TABLE journal_entries (
            id   BIGINT NOT NULL,
            note text NOT NULL,
            mood journal_mood NOT NULL
        );

        CREATE VIEW journal_early AS
        SELECT id, note, mood FROM journal_entries;

        ALTER TABLE journal_entries ALTER COLUMN note DROP NOT NULL;

        ALTER TYPE journal_mood RENAME TO journal_feeling;

        CREATE VIEW journal_later AS
        SELECT id, note FROM journal_entries;
        """;

    /** Queries that read both views the journal history records. */
    private static final String JOURNAL_QUERIES = """
        -- name: ListJournalEarly :many
        SELECT id, note, mood FROM journal_early ORDER BY id;

        -- name: FindJournalLaterId :optional
        SELECT id FROM journal_later WHERE id = $1;
        """;

    private static final UUID EXTERNAL_ID = UUID.fromString("3f2504e0-4f89-11d3-9a0c-0305e82c3301");

    private static final OffsetDateTime UPDATED_AT = OffsetDateTime.of(
        2026,
        1,
        1,
        10,
        0,
        0,
        0,
        ZoneOffset.ofHours(3)
    );

    private static PostgreSQLContainer<?> postgres;

    private static DataSource dataSource;

    @TempDir
    Path tempDir;

    static boolean dockerAvailable() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();

        if (!available && Boolean.getBoolean(REQUIRE_DOCKER_PROPERTY)) {
            throw new IllegalStateException(
                "Docker is unavailable, but " + REQUIRE_DOCKER_PROPERTY + " requires these tests to run."
            );
        }

        return available;
    }

    @BeforeAll
    static void startPostgres() {
        postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE);

        postgres.start();

        PGSimpleDataSource postgresDataSource = new PGSimpleDataSource();

        postgresDataSource.setUrl(postgres.getJdbcUrl());
        postgresDataSource.setUser(postgres.getUsername());
        postgresDataSource.setPassword(postgres.getPassword());

        dataSource = postgresDataSource;
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    /**
     * Recreates the database state from the same schema snapshot text the
     * compiler accepts, so the snapshot is proven to be valid PostgreSQL DDL.
     */
    @BeforeEach
    void resetDatabase() throws Exception {
        execute("DROP TABLE IF EXISTS stage");
        execute("DROP TABLE IF EXISTS region");
        execute("DROP TABLE IF EXISTS stage_events");
        execute("DROP TABLE IF EXISTS array_values");
        execute("DROP TABLE IF EXISTS contact_notes");
        execute("DROP TABLE IF EXISTS contacts");
        execute("DROP DOMAIN IF EXISTS email_address");
        execute("DROP DOMAIN IF EXISTS positive");
        execute("DROP DOMAIN IF EXISTS contact_setting");
        execute("DROP DOMAIN IF EXISTS tag_list");
        execute("DROP DOMAIN IF EXISTS required_text");
        execute("DROP TYPE IF EXISTS stage_setting");
        execute("DROP TYPE IF EXISTS stage_setting_new");
        execute("DROP TABLE IF EXISTS albums");
        execute("DROP TABLE IF EXISTS studios");
        execute("DROP TYPE IF EXISTS album_kind");
        execute("DROP FUNCTION IF EXISTS greet_listener(text)");
        execute("DROP TABLE IF EXISTS orders");
        execute("DROP TABLE IF EXISTS customer_orders");
        execute("DROP TABLE IF EXISTS customers");
        execute("DROP TABLE IF EXISTS memberships");
        execute("DROP TABLE IF EXISTS teams");
        execute("DROP TABLE IF EXISTS measurements");
        execute("DROP TYPE IF EXISTS optional");
        execute("DROP TYPE IF EXISTS big_decimal");
        execute("DROP TYPE IF EXISTS local_date");
        execute("DROP TYPE IF EXISTS objects");
        execute("DROP TYPE IF EXISTS arrays");
        execute("DROP TYPE IF EXISTS nullable");
        execute("DROP TYPE IF EXISTS null_marked");
        execute("DROP TYPE IF EXISTS string");
        execute("DROP TABLE IF EXISTS readings");
        execute("DROP TABLE IF EXISTS categories");
        execute("DROP TABLE IF EXISTS documents");
        execute("DROP TABLE IF EXISTS shipments");
        execute("DROP TYPE IF EXISTS shipment_state");
        execute("DROP TABLE IF EXISTS probes");
        execute("DROP TABLE IF EXISTS network_values");
        execute("DROP TABLE IF EXISTS remarks");
        execute("DROP TABLE IF EXISTS duration_values");
        execute("DROP TABLE IF EXISTS drifted");
        execute("DROP TYPE IF EXISTS drift_setting");
        execute("DROP TABLE IF EXISTS drifted_items");
        execute("DROP TABLE IF EXISTS MixedItems");
        execute("DROP TABLE IF EXISTS \"DelimitedItems\"");
        execute("DROP TABLE IF EXISTS user_aliases");
        execute("DROP VIEW IF EXISTS journal_later");
        execute("DROP VIEW IF EXISTS journal_early");
        execute("DROP TABLE IF EXISTS journal_entries");
        execute("DROP TYPE IF EXISTS journal_feeling");
        execute("DROP TYPE IF EXISTS journal_mood");
        execute("DROP TABLE IF EXISTS users");
        execute(SCHEMA);
    }

    @Test
    void shouldExecuteGeneratedOneQueryAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: GetUser :one
            SELECT id, code, score, name, bio, active, birth_date, created_at, balance
            FROM users
            WHERE id = $1
              AND active = $2;
            """);

        execute("""
            INSERT INTO users
                (id, code, score, name, bio, active, birth_date, created_at, balance)
            VALUES
                (1, 42, 7, 'Alice', 'first user', TRUE, DATE '1990-01-15',
                 TIMESTAMP '2026-01-01 10:00:00', 100.50)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method method = repository.getClass().getMethod(
                "getUser",
                Long.class,
                Boolean.class
            );

            Object result = method.invoke(repository, 1L, Boolean.TRUE);

            assertNotNull(result);

            assertEquals(
                List.of(
                    "id",
                    "code",
                    "score",
                    "name",
                    "bio",
                    "active",
                    "birthDate",
                    "createdAt",
                    "balance"
                ),
                recordComponentNames(result)
            );

            assertEquals(1L, component(result, "id"));
            assertEquals(42, component(result, "code"));
            assertEquals((short) 7, component(result, "score"));
            assertEquals("Alice", component(result, "name"));
            assertEquals("first user", component(result, "bio"));
            assertEquals(true, component(result, "active"));
            assertEquals(LocalDate.of(1990, 1, 15), component(result, "birthDate"));
            assertEquals(
                LocalDateTime.of(2026, 1, 1, 10, 0),
                component(result, "createdAt")
            );
            assertEquals(
                new BigDecimal("100.50"),
                component(result, "balance")
            );
        }
    }

    @Test
    void shouldExecuteGeneratedManyQueryAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUsers :many
            SELECT id, name
            FROM users
            WHERE active = $1
            ORDER BY id;
            """);

        execute("""
            INSERT INTO users (id, code, name, active)
            VALUES
                (3, 3, 'Charlie', TRUE),
                (1, 1, 'Alice', TRUE),
                (2, 2, 'Bob', FALSE),
                (4, 4, 'Dora', TRUE)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method method = repository.getClass().getMethod(
                "listUsers",
                Boolean.class
            );

            Object result = method.invoke(repository, Boolean.TRUE);

            assertInstanceOf(List.class, result);

            List<?> users = (List<?>) result;

            assertEquals(3, users.size());

            assertEquals(List.of("id", "name"), recordComponentNames(users.get(0)));

            assertEquals(1L, component(users.get(0), "id"));
            assertEquals("Alice", component(users.get(0), "name"));
            assertEquals(3L, component(users.get(1), "id"));
            assertEquals("Charlie", component(users.get(1), "name"));
            assertEquals(4L, component(users.get(2), "id"));
            assertEquals("Dora", component(users.get(2), "name"));
        }
    }

    /**
     * Covers the text and null predicates end to end: a {@code LIKE} pattern on
     * a {@code VARCHAR} column, a case-insensitive {@code ILIKE} pattern on a
     * {@code TEXT} column, and both null tests are generated, compiled, and
     * executed against PostgreSQL.
     */
    @Test
    void shouldExecuteGeneratedTextAndNullPredicatesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: SearchUsersByName :many
            SELECT id, name
            FROM users
            WHERE name LIKE $1
            ORDER BY id;

            -- name: SearchUsersByBio :many
            SELECT id, name
            FROM users
            WHERE bio LIKE $1
            ORDER BY id;

            -- name: SearchUsersByBioIgnoringCase :many
            SELECT u.id, u.name
            FROM users u
            WHERE u.bio ILIKE $1
            ORDER BY u.id;

            -- name: ListUsersWithoutBio :many
            SELECT id, name
            FROM users
            WHERE bio IS NULL
            ORDER BY id;

            -- name: ListUsersWithBio :many
            SELECT id, name
            FROM users u
            WHERE u.bio IS NOT NULL
            ORDER BY id;
            """);

        execute("""
            INSERT INTO users (id, code, name, bio)
            VALUES
                (1, 1, 'Alice', 'Writes POETRY'),
                (2, 2, 'Albert', NULL),
                (3, 3, 'Bob', 'writes poetry too')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method searchByName = repository.getClass().getMethod(
                "searchUsersByName",
                String.class
            );

            Method searchByBio = repository.getClass().getMethod(
                "searchUsersByBio",
                String.class
            );

            Method searchByBioIgnoringCase = repository.getClass().getMethod(
                "searchUsersByBioIgnoringCase",
                String.class
            );

            assertEquals(
                List.of("Alice", "Albert"),
                names(searchByName.invoke(repository, "Al%"))
            );

            assertEquals(
                List.of("Alice"),
                names(searchByBio.invoke(repository, "%POETRY%"))
            );

            assertEquals(
                List.of("Alice", "Bob"),
                names(searchByBioIgnoringCase.invoke(repository, "%POETRY%"))
            );

            assertEquals(
                List.of("Albert"),
                names(
                    repository
                        .getClass()
                        .getMethod("listUsersWithoutBio")
                        .invoke(repository)
                )
            );

            assertEquals(
                List.of("Alice", "Bob"),
                names(
                    repository
                        .getClass()
                        .getMethod("listUsersWithBio")
                        .invoke(repository)
                )
            );
        }
    }

    /**
     * Covers the range predicates end to end: a {@code BETWEEN} range and a
     * {@code NOT BETWEEN} range whose bounds use out-of-order placeholder
     * indexes are generated, compiled, and executed against PostgreSQL, so a
     * swapped binding order would change the returned names.
     */
    @Test
    void shouldExecuteGeneratedRangePredicatesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUsersInCodeRange :many
            SELECT id, name
            FROM users
            WHERE code BETWEEN $1 AND $2
            ORDER BY id;

            -- name: ListUsersOutsideCodeRange :many
            SELECT id, name
            FROM users
            WHERE code NOT BETWEEN $2 AND $1
            ORDER BY id;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 5, 'Alice'),
                (2, 20, 'Bob'),
                (3, 40, 'Cara')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method inRange = repository.getClass().getMethod(
                "listUsersInCodeRange",
                Integer.class,
                Integer.class
            );

            Method outsideRange = repository.getClass().getMethod(
                "listUsersOutsideCodeRange",
                Integer.class,
                Integer.class
            );

            assertEquals(
                List.of("Bob"),
                names(inRange.invoke(repository, 10, 30))
            );

            assertEquals(
                List.of("Alice", "Cara"),
                names(outsideRange.invoke(repository, 30, 10))
            );
        }
    }

    /**
     * Covers the list predicate end to end: one {@code List} argument is bound
     * as one server array and PostgreSQL returns the rows whose id the list
     * contains, in the queried order, while an empty list contains no id and
     * matches no row. The list itself is a non-null parameter, so a
     * {@code null} list fails before the statement runs.
     */
    @Test
    void shouldExecuteGeneratedListPredicateAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUsersByIds :many
            SELECT id, name
            FROM users
            WHERE id = ANY($1)
            ORDER BY id;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 5, 'Alice'),
                (2, 20, 'Bob'),
                (3, 40, 'Cara')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method listByIds = repository.getClass().getMethod(
                "listUsersByIds",
                List.class
            );

            assertEquals(List.of(), names(listByIds.invoke(repository, List.of())));

            assertEquals(
                "Parameter 'id' of query 'ListUsersByIds' in UsersRepository must not be null",
                assertThrows(
                    InvocationTargetException.class,
                    () -> listByIds.invoke(repository, (List<Long>) null)
                )
                    .getCause()
                    .getMessage()
            );

            assertEquals(
                List.of("Bob"),
                names(listByIds.invoke(repository, List.of(2L)))
            );

            assertEquals(
                List.of("Alice", "Cara"),
                names(listByIds.invoke(repository, List.of(3L, 1L)))
            );
        }
    }

    /**
     * A list predicate over an enum column binds the labels of its generated
     * constants as one server array of the declared enum type, so PostgreSQL
     * returns the rows whose value the list contains.
     */
    @Test
    void shouldExecuteGeneratedEnumListPredicateAgainstPostgres() throws Exception {
        execute(STAGE_EVENT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            STAGE_EVENT_SCHEMA,
            """
                -- name: ListStageEventsBySettings :many
                SELECT id, setting, title
                FROM stage_events
                WHERE setting = ANY($1)
                ORDER BY id;
                """
        );

        execute("""
            INSERT INTO stage_events (id, setting, title)
            VALUES
                (1, 'indoor', 'Indoor Stage'),
                (2, 'covered', 'Covered Stage'),
                (3, 'outdoor', 'Outdoor Stage')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object[] constants = Class
                .forName("generated.enums.StageSetting", true, classLoader)
                .getEnumConstants();

            Object repository = newRepository(classLoader);

            Method listBySettings = repository.getClass().getMethod(
                "listStageEventsBySettings",
                List.class
            );

            Object rows = listBySettings.invoke(
                repository,
                List.of(constants[0], constants[2])
            );

            List<Object> titles = new ArrayList<>();

            for (Object row : (List<?>) rows) {
                titles.add(component(row, "title"));
            }

            assertEquals(List.of("Indoor Stage", "Outdoor Stage"), titles);
        }
    }

    /**
     * Covers pagination end to end: a {@code LIMIT ... OFFSET ...} page and the
     * same page written as {@code OFFSET ... LIMIT ...} are generated,
     * compiled, and executed against PostgreSQL, so a swapped binding order
     * would change the returned page.
     */
    @Test
    void shouldExecuteGeneratedPaginationAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUserPage :many
            SELECT id, name
            FROM users
            ORDER BY id
            LIMIT $1 OFFSET $2;

            -- name: ListUserPageWithLeadingOffset :many
            SELECT id, name
            FROM users
            ORDER BY id
            OFFSET $2 LIMIT $1;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 1, 'Alice'),
                (2, 2, 'Bob'),
                (3, 3, 'Cara'),
                (4, 4, 'Dora')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method page = repository.getClass().getMethod(
                "listUserPage",
                Integer.class,
                Integer.class
            );

            Method pageWithLeadingOffset = repository.getClass().getMethod(
                "listUserPageWithLeadingOffset",
                Integer.class,
                Integer.class
            );

            assertEquals(
                List.of("Bob", "Cara"),
                names(page.invoke(repository, 2, 1))
            );

            assertEquals(
                List.of("Bob", "Cara"),
                names(pageWithLeadingOffset.invoke(repository, 2, 1))
            );
        }
    }

    /**
     * Covers a dynamic sort end to end: one cast placeholder repeated in two
     * {@code ORDER BY} keys is generated, compiled, and executed against
     * PostgreSQL, so each of its two values returns the rows in its own order.
     */
    @Test
    void shouldExecuteGeneratedDynamicSortAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUsersSorted :many
            SELECT id, name
            FROM users
            ORDER BY
                CASE WHEN :sort::text = 'name' THEN name END,
                CASE WHEN :sort::text = 'id' THEN id END;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 1, 'Cara'),
                (2, 2, 'Alice'),
                (3, 3, 'Bob')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method listUsersSorted = repository.getClass().getMethod(
                "listUsersSorted",
                String.class
            );

            assertEquals(
                List.of("Alice", "Bob", "Cara"),
                names(listUsersSorted.invoke(repository, "name"))
            );

            assertEquals(
                List.of("Cara", "Alice", "Bob"),
                names(listUsersSorted.invoke(repository, "id"))
            );
        }
    }

    /**
     * Covers a cast page end to end: a {@code LIMIT ... OFFSET ...} page whose
     * values are cast placeholders, and the same page written as
     * {@code OFFSET ... LIMIT ...}, are generated, compiled, and executed
     * against PostgreSQL, so a swapped binding order would change the returned
     * page.
     */
    @Test
    void shouldExecuteGeneratedCastPaginationAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUserCastPage :many
            SELECT id, name
            FROM users
            ORDER BY id
            LIMIT $1::int OFFSET $2::int;

            -- name: ListUserCastPageWithLeadingOffset :many
            SELECT id, name
            FROM users
            ORDER BY id
            OFFSET $2::int LIMIT $1::int;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 1, 'Alice'),
                (2, 2, 'Bob'),
                (3, 3, 'Cara'),
                (4, 4, 'Dora')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method page = repository.getClass().getMethod(
                "listUserCastPage",
                Integer.class,
                Integer.class
            );

            Method pageWithLeadingOffset = repository.getClass().getMethod(
                "listUserCastPageWithLeadingOffset",
                Integer.class,
                Integer.class
            );

            assertEquals(
                List.of("Bob", "Cara"),
                names(page.invoke(repository, 2, 1))
            );

            assertEquals(
                List.of("Bob", "Cara"),
                names(pageWithLeadingOffset.invoke(repository, 2, 1))
            );
        }
    }

    /**
     * Covers a membership check end to end: a read whose {@code EXISTS}
     * subquery compares a cast placeholder is generated, compiled, and executed
     * against PostgreSQL, so the placeholder reaches the subquery and selects
     * the teams of the given role alone.
     */
    @Test
    void shouldExecuteGeneratedExistsSubqueryAgainstPostgres() throws Exception {
        execute(MEMBERSHIP_SCHEMA);

        Path classesDirectory = generateAndCompile(MEMBERSHIP_SCHEMA, """
            -- name: ListTeamsByRole :many
            SELECT id, name
            FROM teams
            WHERE EXISTS (
                SELECT 1
                FROM memberships
                WHERE memberships.team_id = teams.id
                  AND memberships.role = :role::varchar
            )
            ORDER BY id;
            """);

        execute("""
            INSERT INTO teams (id, name)
            VALUES (1, 'Platform'), (2, 'Billing'), (3, 'Support')
            """);

        execute("""
            INSERT INTO memberships (team_id, role)
            VALUES (1, 'owner'), (2, 'member'), (3, 'owner')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method listTeamsByRole = repository.getClass().getMethod(
                "listTeamsByRole",
                String.class
            );

            assertEquals(
                List.of("Platform", "Support"),
                names(listTeamsByRole.invoke(repository, "owner"))
            );

            assertEquals(
                List.of("Billing"),
                names(listTeamsByRole.invoke(repository, "member"))
            );
        }
    }

    /**
     * Covers predicate subqueries without a cast end to end: a membership
     * check over an {@code IN} query and a correlated {@code NOT EXISTS}
     * filter take their parameters from the subquery's own column, and both run
     * against PostgreSQL through the generated repository.
     */
    @Test
    void shouldExecuteGeneratedUncastPredicateSubqueriesAgainstPostgres() throws Exception {
        execute(MEMBERSHIP_SCHEMA);

        Path classesDirectory = generateAndCompile(MEMBERSHIP_SCHEMA, """
            -- name: ListTeamsOfRole :many
            SELECT id, name
            FROM teams
            WHERE id IN (
                SELECT team_id
                FROM memberships
                WHERE role = :role
            )
            ORDER BY id;

            -- name: ListTeamsWithoutRole :many
            SELECT id, name
            FROM teams
            WHERE NOT EXISTS (
                SELECT 1
                FROM memberships
                WHERE memberships.team_id = teams.id
                  AND memberships.role = :role
            )
            ORDER BY id;
            """);

        execute("""
            INSERT INTO teams (id, name)
            VALUES (1, 'Platform'), (2, 'Billing'), (3, 'Support')
            """);

        execute("""
            INSERT INTO memberships (team_id, role)
            VALUES (1, 'owner'), (2, 'member'), (3, 'owner')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method listTeamsOfRole = repository.getClass().getMethod(
                "listTeamsOfRole",
                String.class
            );

            Method listTeamsWithoutRole = repository.getClass().getMethod(
                "listTeamsWithoutRole",
                String.class
            );

            assertEquals(
                List.of("Platform", "Support"),
                names(listTeamsOfRole.invoke(repository, "owner"))
            );

            assertEquals(
                List.of("Billing"),
                names(listTeamsWithoutRole.invoke(repository, "owner"))
            );

            assertEquals(
                List.of("Platform", "Support"),
                names(listTeamsWithoutRole.invoke(repository, "member"))
            );
        }
    }

    /**
     * Covers named placeholders end to end: a read whose placeholders are named
     * and whose first name repeats is generated, compiled, and executed against
     * PostgreSQL, so its method parameters follow first-occurrence order while
     * each occurrence binds at its own textual position.
     */
    @Test
    void shouldExecuteGeneratedNamedPlaceholdersAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUsersByTerm :many
            SELECT id, name
            FROM users
            WHERE (name = :term OR bio = :term)
              AND id > :minId
            ORDER BY id
            OFFSET :skip LIMIT :pageSize;
            """);

        execute("""
            INSERT INTO users (id, code, name, bio)
            VALUES
                (1, 1, 'Alice', NULL),
                (2, 2, 'Alice', NULL),
                (3, 3, 'Bob', 'Alice'),
                (4, 4, 'Bob', NULL)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method listUsersByTerm = repository.getClass().getMethod(
                "listUsersByTerm",
                String.class,
                Long.class,
                Integer.class,
                Integer.class
            );

            assertEquals(
                List.of("Alice", "Bob"),
                names(listUsersByTerm.invoke(repository, "Alice", 0L, 1, 2))
            );

            assertEquals(
                List.of("Bob"),
                names(listUsersByTerm.invoke(repository, "Alice", 2L, 0, 1))
            );
        }
    }

    /**
     * Covers the cast-typed optional filter end to end: one named placeholder
     * typed by its cast both tests whether the filter is absent and compares
     * the column, so a null argument returns every row and a value returns
     * only the matching rows.
     */
    @Test
    void shouldExecuteGeneratedCastTypedOptionalFilterAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: ListUsersByName :many
            SELECT id, name
            FROM users
            WHERE (:name::text IS NULL OR name = :name)
            ORDER BY id;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 1, 'Alice'),
                (2, 2, 'Bob'),
                (3, 3, 'Alice')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method listUsersByName = repository.getClass().getMethod(
                "listUsersByName",
                String.class
            );

            assertEquals(
                List.of("Alice", "Bob", "Alice"),
                names(listUsersByName.invoke(repository, new Object[] { null }))
            );

            assertEquals(
                List.of("Alice", "Alice"),
                names(listUsersByName.invoke(repository, "Alice"))
            );
        }
    }

    /**
     * Covers parameter groups end to end: two queries share one {@code page}
     * group, one of them also taking a {@code criteria} group of optional
     * filters, with a cast filter the query repeats and an uncast list
     * criterion. Each generated record is built by name through its builder,
     * both queries return the expected rows, and a record built without one of
     * its non-null fields fails naming the record and the field.
     */
    @Test
    void shouldExecuteGeneratedParameterGroupsAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: SearchUsers :many
            SELECT id, name
            FROM users
            WHERE (:criteria.name::text IS NULL OR name ILIKE :criteria.name)
              AND (:criteria.codes IS NULL OR code = ANY (:criteria.codes))
            ORDER BY id
            LIMIT :page.size OFFSET :page.offset;

            -- name: ListUsers :many
            SELECT id, name
            FROM users
            ORDER BY id
            LIMIT :page.size OFFSET :page.offset;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 1, 'Alice'),
                (2, 2, 'Bob'),
                (3, 3, 'Alice')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Class<?> criteriaType = Class.forName(
                "generated.repositories.UsersRepository$Criteria",
                true,
                classLoader
            );

            Class<?> pageType = Class.forName(
                "generated.repositories.UsersRepository$Page",
                true,
                classLoader
            );

            Method searchUsers = repository.getClass().getMethod(
                "searchUsers",
                criteriaType,
                pageType
            );

            Method listUsers = repository.getClass().getMethod("listUsers", pageType);

            assertEquals(
                List.of("Alice", "Alice"),
                names(
                    searchUsers.invoke(
                        repository,
                        criteria(criteriaType, "Alice", null),
                        page(pageType, 10, 0)
                    )
                )
            );

            assertEquals(
                List.of("Bob"),
                names(
                    searchUsers.invoke(
                        repository,
                        criteria(criteriaType, null, List.of(2, 4)),
                        page(pageType, 10, 0)
                    )
                )
            );

            assertEquals(
                List.of("Bob", "Alice"),
                names(
                    searchUsers.invoke(
                        repository,
                        criteria(criteriaType, null, null),
                        page(pageType, 2, 1)
                    )
                )
            );

            assertEquals(
                List.of("Alice"),
                names(listUsers.invoke(repository, page(pageType, 1, 2)))
            );

            Object builder = pageType.getMethod("builder").invoke(null);

            InvocationTargetException failure = assertThrows(
                InvocationTargetException.class,
                () -> builder.getClass().getMethod("build").invoke(builder)
            );

            assertInstanceOf(NullPointerException.class, failure.getCause());

            assertEquals(
                "Field 'size' of UsersRepository.Page must not be null",
                failure.getCause().getMessage()
            );
        }
    }

    /**
     * Covers a query's own parameter record end to end: a wide {@code $N}
     * insert and a {@code :name} update, each asking for one record in its
     * header, are called with one record built by name through its builder and
     * write the expected rows; a batch row built through its builder writes the
     * row its constructor builds; and a record built without one of its
     * non-null components fails naming the parameter, the query, and the
     * repository.
     */
    @Test
    void shouldExecuteGeneratedParameterRecordsAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUser :exec params
            INSERT INTO users (id, code, score, name, bio, active, birth_date, balance)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8);

            -- name: UpdateUser :exec params
            UPDATE users
            SET name  = :name,
                bio   = :bio,
                score = :score
            WHERE id = :id;

            -- name: InsertUserCodes :batchexec
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3);

            -- name: ListUsers :many
            SELECT id, code, score, name, bio
            FROM users
            ORDER BY id;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Class<?> insertUserParams = paramsType(repository, "InsertUserParams");
            Class<?> updateUserParams = paramsType(repository, "UpdateUserParams");
            Class<?> insertUserCodesParams = paramsType(repository, "InsertUserCodesParams");

            assertEquals(
                1,
                repository
                    .getClass()
                    .getMethod("insertUser", insertUserParams)
                    .invoke(
                        repository,
                        built(
                            insertUserParams,
                            "id",
                            1L,
                            "code",
                            7,
                            "score",
                            (short) 3,
                            "name",
                            "Alice",
                            "bio",
                            "Reader",
                            "active",
                            true,
                            "birthDate",
                            LocalDate.of(1999, 1, 2),
                            "balance",
                            new BigDecimal("12.50")
                        )
                    )
            );

            assertEquals(
                1,
                repository
                    .getClass()
                    .getMethod("updateUser", updateUserParams)
                    .invoke(
                        repository,
                        built(
                            updateUserParams,
                            "name",
                            "Alice Second",
                            "bio",
                            null,
                            "score",
                            (short) 9,
                            "id",
                            1L
                        )
                    )
            );

            assertArrayEquals(
                new int[] { 1, 1 },
                batch(
                    repository,
                    "insertUserCodes",
                    List.of(
                        params(insertUserCodesParams, 2L, 8, "Bob"),
                        built(
                            insertUserCodesParams,
                            "id",
                            3L,
                            "code",
                            9,
                            "name",
                            "Cara"
                        )
                    )
                )
            );

            List<?> rows = (List<?>) repository.getClass().getMethod("listUsers").invoke(repository);

            assertEquals(List.of(1L, 2L, 3L), ids(rows));
            assertEquals(List.of("Alice Second", "Bob", "Cara"), names(rows));
            assertEquals(List.of(7, 8, 9), components(rows, "code"));
            assertEquals(Arrays.asList((short) 9, null, null), components(rows, "score"));
            assertEquals(Arrays.asList(null, null, null), components(rows, "bio"));

            Object builder = insertUserParams.getMethod("builder").invoke(null);

            InvocationTargetException failure = assertThrows(
                InvocationTargetException.class,
                () -> builder.getClass().getMethod("build").invoke(builder)
            );

            assertInstanceOf(NullPointerException.class, failure.getCause());

            assertEquals(
                "Parameter 'id' of query 'InsertUser' in UsersRepository must not be null",
                failure.getCause().getMessage()
            );
        }
    }

    /**
     * One generated record built by name: each pair of the arguments is one
     * component name and the value its setter takes, which the setter is
     * looked up by the component's own declared type.
     */
    private Object built(Class<?> recordType, Object... components) throws Exception {
        Object builder = recordType.getMethod("builder").invoke(null);

        for (int index = 0; index < components.length; index += 2) {
            String name = (String) components[index];

            builder = builder.getClass()
                .getMethod(name, componentType(recordType, name))
                .invoke(builder, components[index + 1]);
        }

        return builder.getClass().getMethod("build").invoke(builder);
    }

    /** The declared type of one component of a generated record. */
    private Class<?> componentType(Class<?> recordType, String name) {
        return Arrays.stream(recordType.getRecordComponents())
            .filter(component -> component.getName().equals(name))
            .<Class<?>>map(RecordComponent::getType)
            .findFirst()
            .orElseThrow();
    }

    /** One {@code criteria} record of the group query, built by name. */
    private Object criteria(Class<?> criteriaType, String name, List<Integer> codes)
        throws Exception {
        Object builder = criteriaType.getMethod("builder").invoke(null);

        builder = builder.getClass()
            .getMethod("name", String.class)
            .invoke(builder, name);

        builder = builder.getClass()
            .getMethod("codes", List.class)
            .invoke(builder, codes);

        return builder.getClass()
            .getMethod("build")
            .invoke(builder);
    }

    /** One {@code page} record of the group queries, built by name. */
    private Object page(Class<?> pageType, Integer size, Integer offset) throws Exception {
        Object builder = pageType.getMethod("builder").invoke(null);

        builder = builder.getClass()
            .getMethod("size", Integer.class)
            .invoke(builder, size);

        builder = builder.getClass()
            .getMethod("offset", Integer.class)
            .invoke(builder, offset);

        return builder.getClass()
            .getMethod("build")
            .invoke(builder);
    }

    /**
     * Covers the criteria filters whose uncast occurrences another occurrence
     * of the same parameter types end to end: a computed search pattern, an
     * uncast null test, and an uncast list criterion. The driver sends a null
     * argument without a type, so each runs with a null argument only because
     * the executable SQL states the parameter's type at the occurrence the
     * query itself leaves uncast, and each returns the matching rows for a
     * value.
     */
    @Test
    void shouldExecuteGeneratedCriteriaFiltersTypedByAnotherOccurrenceAgainstPostgres()
        throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: SearchUsers :many
            SELECT id, name
            FROM users
            WHERE (:q::text IS NULL OR name ILIKE '%' || :q || '%')
            ORDER BY id;

            -- name: ListUsersByName :many
            SELECT id, name
            FROM users
            WHERE (:name IS NULL OR name = :name)
            ORDER BY id;

            -- name: ListUsersByIds :many
            SELECT id, name
            FROM users
            WHERE (:ids IS NULL OR id = ANY(:ids))
            ORDER BY id;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 1, 'Alice'),
                (2, 2, 'Bob'),
                (3, 3, 'Cara')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method searchUsers = repository.getClass().getMethod("searchUsers", String.class);

            assertEquals(
                List.of("Alice", "Bob", "Cara"),
                names(searchUsers.invoke(repository, new Object[] { null }))
            );

            assertEquals(
                List.of("Alice", "Cara"),
                names(searchUsers.invoke(repository, "a"))
            );

            Method listUsersByName = repository.getClass().getMethod(
                "listUsersByName",
                String.class
            );

            assertEquals(
                List.of("Alice", "Bob", "Cara"),
                names(listUsersByName.invoke(repository, new Object[] { null }))
            );

            assertEquals(
                List.of("Bob"),
                names(listUsersByName.invoke(repository, "Bob"))
            );

            Method listUsersByIds = repository.getClass().getMethod(
                "listUsersByIds",
                List.class
            );

            List<Long> noIds = null;

            assertEquals(
                List.of("Alice", "Bob", "Cara"),
                names(listUsersByIds.invoke(repository, noIds))
            );

            assertEquals(
                List.of("Alice", "Cara"),
                names(listUsersByIds.invoke(repository, List.of(3L, 1L)))
            );
        }
    }

    /**
     * Covers the scalar count end to end: a {@code :one} count read is
     * generated, compiled, and executed against PostgreSQL, so it returns the
     * {@code Long} that counts the matching rows, which is {@code 0} when none
     * match.
     */
    @Test
    void shouldExecuteGeneratedScalarCountAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: CountUsersByName :one
            SELECT COUNT(*) AS total
            FROM users
            WHERE name LIKE $1;
            """);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 1, 'Alice'),
                (2, 2, 'Amy'),
                (3, 3, 'Bob')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method count = repository.getClass().getMethod(
                "countUsersByName",
                String.class
            );

            assertEquals(Long.class, count.getReturnType());

            assertEquals(2L, count.invoke(repository, "A%"));

            assertEquals(0L, count.invoke(repository, "Z%"));
        }
    }

    /**
     * Covers a grouped count end to end: a {@code :many} read whose projection
     * is a direct column beside an aliased {@code COUNT(*)} is generated,
     * compiled, and executed against PostgreSQL, so its result record exposes
     * the grouped column and the count in projection order.
     */
    @Test
    void shouldExecuteGeneratedGroupedCountAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: CountUsersByActive :many
            SELECT active, COUNT(*) AS users
            FROM users
            GROUP BY active
            ORDER BY active;
            """);

        execute("""
            INSERT INTO users (id, code, name, active)
            VALUES
                (1, 1, 'Alice', TRUE),
                (2, 2, 'Amy', TRUE),
                (3, 3, 'Bob', FALSE)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object result = repository
                .getClass()
                .getMethod("countUsersByActive")
                .invoke(repository);

            List<?> groups = (List<?>) result;

            assertEquals(2, groups.size());

            assertEquals(
                List.of("active", "users"),
                recordComponentNames(groups.get(0))
            );

            assertEquals(
                List.of(Boolean.class, Long.class),
                recordComponentTypes(groups.get(0))
            );

            assertEquals(Boolean.FALSE, component(groups.get(0), "active"));
            assertEquals(1L, component(groups.get(0), "users"));
            assertEquals(Boolean.TRUE, component(groups.get(1), "active"));
            assertEquals(2L, component(groups.get(1), "users"));
        }
    }

    /**
     * Covers the typed aggregates end to end: a {@code :one} read of a count,
     * a distinct count, a minimum, a maximum, a sum, and an average, none of
     * them cast, is generated, compiled, and executed against PostgreSQL, so
     * each component carries the Java type its aggregate produces and reads
     * its value for a matching filter. Over no matching row the counts are
     * {@code 0} and every other component is {@code null}.
     */
    @Test
    void shouldExecuteGeneratedAggregatesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: SummarizeUsersByName :one
            SELECT COUNT(id)            AS users,
                   COUNT(DISTINCT code) AS codes,
                   MIN(created_at)      AS first_created_at,
                   MAX(created_at)      AS last_created_at,
                   SUM(code)            AS code_total,
                   AVG(balance)         AS average_balance
            FROM users
            WHERE name LIKE $1;
            """);

        execute("""
            INSERT INTO users (id, code, name, created_at, balance)
            VALUES
                (1, 1, 'Alice', TIMESTAMP '2026-01-01 10:00:00', 10.50),
                (2, 1, 'Amy', TIMESTAMP '2026-02-02 11:00:00', 2.50),
                (3, 3, 'Bob', TIMESTAMP '2026-03-03 12:00:00', 100.00)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method summarize = repository.getClass().getMethod(
                "summarizeUsersByName",
                String.class
            );

            Object matching = summarize.invoke(repository, "A%");

            assertEquals(
                List.of(
                    "users",
                    "codes",
                    "firstCreatedAt",
                    "lastCreatedAt",
                    "codeTotal",
                    "averageBalance"
                ),
                recordComponentNames(matching)
            );

            assertEquals(
                List.of(
                    Long.class,
                    Long.class,
                    LocalDateTime.class,
                    LocalDateTime.class,
                    Long.class,
                    BigDecimal.class
                ),
                recordComponentTypes(matching)
            );

            assertEquals(2L, component(matching, "users"));
            assertEquals(1L, component(matching, "codes"));

            assertEquals(
                LocalDateTime.of(2026, 1, 1, 10, 0),
                component(matching, "firstCreatedAt")
            );

            assertEquals(
                LocalDateTime.of(2026, 2, 2, 11, 0),
                component(matching, "lastCreatedAt")
            );

            assertEquals(2L, component(matching, "codeTotal"));

            assertEquals(
                new BigDecimal("6.5"),
                ((BigDecimal) component(matching, "averageBalance")).stripTrailingZeros()
            );

            Object empty = summarize.invoke(repository, "Z%");

            assertEquals(0L, component(empty, "users"));
            assertEquals(0L, component(empty, "codes"));
            assertNull(component(empty, "firstCreatedAt"));
            assertNull(component(empty, "lastCreatedAt"));
            assertNull(component(empty, "codeTotal"));
            assertNull(component(empty, "averageBalance"));
        }
    }

    /**
     * Covers the unaliased aggregates end to end: a {@code :one} read of a
     * count, a maximum, an average, and a filtered count, none of them aliased
     * or cast, is generated, compiled, and executed against PostgreSQL through
     * a {@code WITH} body's wildcard, so each component carries the name
     * PostgreSQL gives the column, the Java type its aggregate produces, and
     * its value, which proves that the wildcard reads the columns the body
     * exposes. A single unaliased count returns the {@code Long} itself.
     */
    @Test
    void shouldExecuteGeneratedUnaliasedAggregatesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: SummarizeUsers :one
            WITH summary AS (SELECT count(*),
                                    max(created_at),
                                    avg(balance),
                                    count(*) FILTER (WHERE active) AS active_users
                             FROM users)
            SELECT *
            FROM summary;

            -- name: CountUsersByName :one
            SELECT count(*)
            FROM users
            WHERE name LIKE $1;
            """);

        execute("""
            INSERT INTO users (id, code, name, active, created_at, balance)
            VALUES
                (1, 1, 'Alice', TRUE, TIMESTAMP '2026-01-01 10:00:00', 10.50),
                (2, 2, 'Amy', FALSE, TIMESTAMP '2026-02-02 11:00:00', 2.25),
                (3, 3, 'Bob', TRUE, TIMESTAMP '2026-03-03 12:00:00', 99.75)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object summary = repository
                .getClass()
                .getMethod("summarizeUsers")
                .invoke(repository);

            assertEquals(
                List.of("count", "max", "avg", "activeUsers"),
                recordComponentNames(summary)
            );

            assertEquals(
                List.of(Long.class, LocalDateTime.class, BigDecimal.class, Long.class),
                recordComponentTypes(summary)
            );

            assertEquals(3L, component(summary, "count"));

            assertEquals(
                LocalDateTime.of(2026, 3, 3, 12, 0),
                component(summary, "max")
            );

            assertEquals(
                new BigDecimal("37.5"),
                ((BigDecimal) component(summary, "avg")).stripTrailingZeros()
            );

            assertEquals(2L, component(summary, "activeUsers"));

            Method count = repository.getClass().getMethod(
                "countUsersByName",
                String.class
            );

            assertEquals(Long.class, count.getReturnType());

            assertEquals(2L, count.invoke(repository, "A%"));
        }
    }

    /**
     * The total row of a {@code ROLLUP} reads {@code null} for a grouped column
     * the schema declares {@code NOT NULL}, directly and through a
     * {@code WITH} query.
     */
    @Test
    void shouldReadTheTotalRowOfARollupAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: CountByCode :many
            SELECT code, count(*) AS total
            FROM users
            GROUP BY ROLLUP (code)
            ORDER BY code;

            -- name: CountByCodeThroughWith :many
            WITH counted AS (SELECT code, count(*) AS total FROM users GROUP BY ROLLUP (code))
            SELECT code, total
            FROM counted
            ORDER BY code;
            """);

        execute("""
            INSERT INTO users (id, code, name, active, created_at, balance)
            VALUES
                (1, 1, 'Alice', TRUE, TIMESTAMP '2026-01-01 10:00:00', 10.50),
                (2, 2, 'Amy', FALSE, TIMESTAMP '2026-02-02 11:00:00', 2.25)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            for (String method : List.of("countByCode", "countByCodeThroughWith")) {
                List<?> rows = (List<?>) repository.getClass().getMethod(method).invoke(repository);

                assertEquals(3, rows.size());
                assertNotNull(component(rows.get(0), "code"));
                assertNull(component(rows.get(2), "code"));
                assertEquals(2L, component(rows.get(2), "total"));
            }
        }
    }

    /**
     * An enum type goes by a name PostgreSQL finds it under, both in a cast the
     * executable SQL writes and in the array the driver builds.
     */
    @Test
    void shouldFindEnumTypesUnderQuotedNames() throws Exception {
        execute(QUOTED_ENUM_SCHEMA);
        execute("""
            INSERT INTO labels (id, kind, role, place, level, mood) VALUES
                (1, 'first', 'first', 'first', 'first', 'first'),
                (2, 'second', 'second', 'second', 'second', 'second')
            """);

        Map<String, String> typesByColumn = Map.of(
            "kind",
            "Kind",
            "role",
            "UserRole",
            "place",
            "Order",
            "level",
            "Level",
            "mood",
            "Mood"
        );

        StringBuilder queries = new StringBuilder();

        for (String column : typesByColumn.keySet()) {
            queries.append(
                """
                    -- name: FindBy_%1$s :many
                    SELECT id FROM labels WHERE :value IS NULL OR %1$s = :value ORDER BY id;

                    -- name: FindAny_%1$s :many
                    SELECT id FROM labels WHERE %1$s = ANY(:values) ORDER BY id;

                    -- name: FindOptionalAny_%1$s :many
                    SELECT id FROM labels WHERE :values IS NULL OR %1$s = ANY(:values) ORDER BY id;

                    """.formatted(column)
            );
        }

        Path classesDirectory = generateAndCompile(QUOTED_ENUM_SCHEMA, queries.toString());

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            for (Map.Entry<String, String> entry : typesByColumn.entrySet()) {
                Class<?> enumType = enumClass(classLoader, entry.getValue());
                Object second = constant(enumType, "SECOND");
                String suffix = capitalized(entry.getKey());

                Method findBy = repository.getClass().getMethod("findBy" + suffix, enumType);
                Method findAny = repository.getClass().getMethod("findAny" + suffix, List.class);
                Method findOptionalAny = repository.getClass()
                    .getMethod("findOptionalAny" + suffix, List.class);

                assertEquals(List.of(2L), findBy.invoke(repository, second), suffix);
                assertEquals(List.of(1L, 2L), findBy.invoke(repository, (Object) null), suffix);
                assertEquals(List.of(2L), findAny.invoke(repository, List.of(second)), suffix);
                assertEquals(List.of(2L), findOptionalAny.invoke(repository, List.of(second)), suffix);
                assertEquals(List.of(1L, 2L), findOptionalAny.invoke(repository, (Object) null), suffix);
            }
        }
    }

    private static String capitalized(String name) {
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /**
     * Covers the three forms typed from an aggregate, a collected column, and
     * a JSON text path end to end: an uncast placeholder compared with a
     * {@code COUNT} and with a {@code SUM} in {@code HAVING} binds the value
     * PostgreSQL compares there, an {@code array_agg} of an enum column reads
     * a list of the generated enum, and a projected {@code ->>} and
     * {@code #>>} path each read a {@code String}. A JSON {@code null} key, an
     * absent document, and a group no row of which is counted read
     * {@code null}.
     */
    @Test
    void shouldExecuteGeneratedHavingAggregatesArraysAndJsonTextAgainstPostgres()
        throws Exception {
        execute(SHIPMENT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            SHIPMENT_SCHEMA,
            """
                -- name: InsertShipment :exec
                INSERT INTO shipments (id, route_id, weight, state, metadata)
                VALUES ($1, $2, $3, $4, $5);

                -- name: ListBusyRoutes :many
                SELECT route_id, count(id) AS shipped
                FROM shipments
                GROUP BY route_id
                HAVING count(id) > :least
                ORDER BY route_id;

                -- name: ListHeavyRoutes :many
                SELECT route_id
                FROM shipments
                GROUP BY route_id
                HAVING $1 < sum(weight)
                ORDER BY route_id;

                -- name: ListRouteStates :many
                SELECT route_id, array_agg(DISTINCT state ORDER BY state) AS states
                FROM shipments
                GROUP BY route_id
                ORDER BY route_id;

                -- name: CollectRouteStates :one
                SELECT array_agg(state ORDER BY id) AS states
                FROM shipments
                WHERE route_id = :routeId;

                -- name: ListShipmentLabels :many
                SELECT id,
                       metadata ->> 'label'            AS label,
                       metadata -> 'extra' #>> '{tag}' AS tag
                FROM shipments
                ORDER BY id;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> stateEnum = enumClass(classLoader, "ShipmentState");

            Object packed = constant(stateEnum, "PACKED");
            Object shipped = constant(stateEnum, "SHIPPED");

            Object repository = newRepository(classLoader);

            Method insert = repository.getClass().getMethod(
                "insertShipment",
                Long.class,
                Long.class,
                BigDecimal.class,
                stateEnum,
                String.class
            );

            insert.invoke(
                repository,
                1L,
                10L,
                new BigDecimal("5.00"),
                packed,
                "{\"label\": \"fast\", \"extra\": {\"tag\": \"air\"}}"
            );

            insert.invoke(
                repository,
                2L,
                10L,
                new BigDecimal("7.50"),
                shipped,
                "{\"label\": null}"
            );

            insert.invoke(repository, 3L, 20L, new BigDecimal("1.25"), packed, null);

            Method listBusyRoutes = repository.getClass().getMethod(
                "listBusyRoutes",
                Long.class
            );

            List<?> busy = (List<?>) listBusyRoutes.invoke(repository, 1L);

            assertEquals(1, busy.size());
            assertEquals(10L, component(busy.get(0), "routeId"));
            assertEquals(2L, component(busy.get(0), "shipped"));

            assertEquals(List.of(), listBusyRoutes.invoke(repository, 5L));

            assertEquals(
                List.of(10L),
                repository.getClass()
                    .getMethod("listHeavyRoutes", BigDecimal.class)
                    .invoke(repository, new BigDecimal("10.00"))
            );

            List<?> states = (List<?>) repository.getClass()
                .getMethod("listRouteStates")
                .invoke(repository);

            assertEquals(2, states.size());
            assertEquals(List.of(packed, shipped), component(states.get(0), "states"));
            assertEquals(List.of(packed), component(states.get(1), "states"));

            Method collectRouteStates = repository.getClass().getMethod(
                "collectRouteStates",
                Long.class
            );

            assertEquals(
                List.of(packed, shipped),
                component(collectRouteStates.invoke(repository, 10L), "states")
            );

            assertNull(component(collectRouteStates.invoke(repository, 99L), "states"));

            List<?> labels = (List<?>) repository.getClass()
                .getMethod("listShipmentLabels")
                .invoke(repository);

            assertEquals(3, labels.size());
            assertEquals("fast", component(labels.get(0), "label"));
            assertEquals("air", component(labels.get(0), "tag"));
            assertNull(component(labels.get(1), "label"));
            assertNull(component(labels.get(1), "tag"));
            assertNull(component(labels.get(2), "label"));
            assertNull(component(labels.get(2), "tag"));
        }
    }

    /**
     * Covers a cast projection end to end: a {@code :one} read whose single
     * projection is a cast aggregate is generated, compiled, and executed
     * against PostgreSQL, so its result record exposes one nullable
     * {@code BigDecimal} component that is {@code null} when no row matches.
     */
    @Test
    void shouldExecuteGeneratedCastProjectionAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: SumBalanceByName :one
            SELECT SUM(balance)::numeric AS total
            FROM users
            WHERE name LIKE $1;
            """);

        execute("""
            INSERT INTO users (id, code, name, balance)
            VALUES
                (1, 1, 'Alice', 10.50),
                (2, 2, 'Amy', 2.25),
                (3, 3, 'Bob', 100.00)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method sum = repository.getClass().getMethod(
                "sumBalanceByName",
                String.class
            );

            Object matching = sum.invoke(repository, "A%");

            assertEquals(List.of("total"), recordComponentNames(matching));
            assertEquals(List.of(BigDecimal.class), recordComponentTypes(matching));
            assertEquals(new BigDecimal("12.75"), component(matching, "total"));

            assertNull(component(sum.invoke(repository, "Z%"), "total"));
        }
    }

    @Test
    void shouldExecuteGeneratedWriteAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUser :exec
            INSERT INTO users (id, code, name, birth_date, created_at, balance)
            VALUES ($1, $2, $3, $4, $5, $6);

            -- name: GetUser :one
            SELECT id, code, name, birth_date, created_at, balance
            FROM users
            WHERE id = $1;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertUser",
                Long.class,
                Integer.class,
                String.class,
                LocalDate.class,
                LocalDateTime.class,
                BigDecimal.class
            );

            Object affectedRows = insertMethod.invoke(
                repository,
                5L,
                42,
                "Alice",
                LocalDate.of(1990, 1, 15),
                LocalDateTime.of(2026, 1, 1, 10, 0),
                new BigDecimal("100.50")
            );

            assertEquals(1, affectedRows);

            Method queryMethod = repository.getClass().getMethod("getUser", Long.class);

            Object result = queryMethod.invoke(repository, 5L);

            assertNotNull(result);

            assertEquals(5L, component(result, "id"));
            assertEquals(42, component(result, "code"));
            assertEquals("Alice", component(result, "name"));
            assertEquals(LocalDate.of(1990, 1, 15), component(result, "birthDate"));
            assertEquals(
                LocalDateTime.of(2026, 1, 1, 10, 0),
                component(result, "createdAt")
            );
            assertEquals(new BigDecimal("100.50"), component(result, "balance"));
        }
    }

    /**
     * Covers write values that bind no placeholder: {@code DEFAULT}, a literal,
     * {@code NULL}, {@code now()}, and {@code code + 1} contribute no method
     * parameter and reach PostgreSQL as written, while the placeholders beside
     * them keep their own numbering and textual binding order.
     */
    @Test
    void shouldExecuteGeneratedNonBindingWriteValuesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUserWithDefaults :exec
            INSERT INTO users (id, code, name, bio, serial_id, updated_at)
            VALUES ($1, $2, 'Anonymous', NULL, DEFAULT, now());

            -- name: CreateUser :one
            INSERT INTO users (bio, id, code, name, updated_at, serial_id)
            VALUES (:bio, :id, 1, 'Interleaved', now(), DEFAULT)
            RETURNING id, code, name, bio, serial_id, updated_at;

            -- name: TouchUser :exec
            UPDATE users
            SET code = code + 1,
                name = 'Touched',
                updated_at = now(),
                serial_id = DEFAULT,
                bio = $2
            WHERE id = $1;

            -- name: GetUser :one
            SELECT id, code, name, bio, serial_id, updated_at
            FROM users
            WHERE id = $1;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertWithDefaults = repository.getClass().getMethod(
                "insertUserWithDefaults",
                Long.class,
                Integer.class
            );

            assertEquals(1, insertWithDefaults.invoke(repository, 1L, 42));

            Method getUser = repository.getClass().getMethod("getUser", Long.class);

            Object inserted = getUser.invoke(repository, 1L);

            assertEquals(42, component(inserted, "code"));
            assertEquals("Anonymous", component(inserted, "name"));
            assertNull(component(inserted, "bio"));
            assertNotNull(component(inserted, "serialId"));
            assertInstanceOf(OffsetDateTime.class, component(inserted, "updatedAt"));

            Method createUser = repository.getClass().getMethod(
                "createUser",
                String.class,
                Long.class
            );

            Object returned = createUser.invoke(repository, "first note", 2L);

            assertNotNull(returned);

            assertEquals(
                List.of("id", "code", "name", "bio", "serialId", "updatedAt"),
                recordComponentNames(returned)
            );

            assertEquals(2L, component(returned, "id"));
            assertEquals(1, component(returned, "code"));
            assertEquals("Interleaved", component(returned, "name"));
            assertEquals("first note", component(returned, "bio"));
            assertNotNull(component(returned, "serialId"));
            assertInstanceOf(OffsetDateTime.class, component(returned, "updatedAt"));

            Method touchUser = repository.getClass().getMethod(
                "touchUser",
                Long.class,
                String.class
            );

            assertEquals(1, touchUser.invoke(repository, 1L, "touched"));

            Object touched = getUser.invoke(repository, 1L);

            assertEquals(43, component(touched, "code"));
            assertEquals("Touched", component(touched, "name"));
            assertEquals("touched", component(touched, "bio"));
        }
    }

    /**
     * Covers the accepted upsert shapes end to end: an {@code ON CONFLICT}
     * target of column names with a {@code DO NOTHING} and a {@code DO UPDATE}
     * action, with and without {@code RETURNING}, each executed over a new row
     * and then over a conflicting one.
     *
     * <p>{@code DO NOTHING} writes no row on conflict, so its {@code :exec}
     * form reports no affected row and its returning form finds none, while
     * {@code DO UPDATE} writes the proposed {@code EXCLUDED} value, the bound
     * placeholder, and the computed expression into the stored row.
     */
    @Test
    void shouldExecuteGeneratedUpsertsAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUserOrIgnore :exec
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT (id) DO NOTHING;

            -- name: InsertUserOrFind :optional
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT (id) DO NOTHING
            RETURNING id, name;

            -- name: UpsertUser :exec
            INSERT INTO users (id, code, name)
            VALUES (:id, :code, :name)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name,
                bio = :bio,
                code = users.code + 1;

            -- name: UpsertUserReturning :one
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name,
                bio = $4
            RETURNING id, code, name, bio;

            -- name: GetUser :one
            SELECT id, code, name, bio
            FROM users
            WHERE id = $1;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method getUser = repository.getClass().getMethod("getUser", Long.class);

            Method insertOrIgnore = repository.getClass().getMethod(
                "insertUserOrIgnore",
                Long.class,
                Integer.class,
                String.class
            );

            assertEquals(1, insertOrIgnore.invoke(repository, 1L, 10, "New"));
            assertEquals(0, insertOrIgnore.invoke(repository, 1L, 11, "Ignored"));

            Object kept = getUser.invoke(repository, 1L);

            assertEquals(10, component(kept, "code"));
            assertEquals("New", component(kept, "name"));

            Method insertOrFind = repository.getClass().getMethod(
                "insertUserOrFind",
                Long.class,
                Integer.class,
                String.class
            );

            Optional<?> inserted = assertInstanceOf(
                Optional.class,
                insertOrFind.invoke(repository, 2L, 20, "Returned")
            );

            assertEquals(2L, component(inserted.orElseThrow(), "id"));
            assertEquals("Returned", component(inserted.orElseThrow(), "name"));

            assertTrue(
                assertInstanceOf(
                    Optional.class,
                    insertOrFind.invoke(repository, 2L, 21, "Ignored")
                ).isEmpty()
            );

            Method upsertUser = repository.getClass().getMethod(
                "upsertUser",
                Long.class,
                Integer.class,
                String.class,
                String.class
            );

            assertEquals(1, upsertUser.invoke(repository, 3L, 30, "First", "first note"));

            Object created = getUser.invoke(repository, 3L);

            assertEquals(30, component(created, "code"));
            assertEquals("First", component(created, "name"));
            assertNull(component(created, "bio"));

            assertEquals(1, upsertUser.invoke(repository, 3L, 99, "Second", "second note"));

            Object updated = getUser.invoke(repository, 3L);

            assertEquals(31, component(updated, "code"));
            assertEquals("Second", component(updated, "name"));
            assertEquals("second note", component(updated, "bio"));

            Method upsertReturning = repository.getClass().getMethod(
                "upsertUserReturning",
                Long.class,
                Integer.class,
                String.class,
                String.class
            );

            Object returnedInsert = upsertReturning.invoke(
                repository,
                4L,
                40,
                "Fourth",
                "fourth note"
            );

            assertEquals(
                List.of("id", "code", "name", "bio"),
                recordComponentNames(returnedInsert)
            );

            assertEquals(4L, component(returnedInsert, "id"));
            assertEquals(40, component(returnedInsert, "code"));
            assertEquals("Fourth", component(returnedInsert, "name"));
            assertNull(component(returnedInsert, "bio"));

            Object returnedUpdate = upsertReturning.invoke(
                repository,
                4L,
                99,
                "Fourth Again",
                "fifth note"
            );

            assertEquals(4L, component(returnedUpdate, "id"));
            assertEquals(40, component(returnedUpdate, "code"));
            assertEquals("Fourth Again", component(returnedUpdate, "name"));
            assertEquals("fifth note", component(returnedUpdate, "bio"));
        }
    }

    /**
     * Covers a returned cast end to end: an upsert that returns
     * {@code (xmax = 0)::boolean AS inserted}, the idiom that reports whether
     * the row was inserted or updated, is typed by its cast and reads
     * {@code true} on the first call and {@code false} on the conflicting one,
     * beside a direct column and beside the target wildcard, whose component is
     * the shared row record.
     */
    @Test
    void shouldExecuteGeneratedCastReturningItemsAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: UpsertUserFlag :one
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name
            RETURNING id, (xmax = 0)::boolean AS inserted;

            -- name: UpsertUserRowFlag :one
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name
            RETURNING *, (xmax = 0)::boolean AS inserted;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method upsertFlag = repository.getClass().getMethod(
                "upsertUserFlag",
                Long.class,
                Integer.class,
                String.class
            );

            assertEquals("UpsertUserFlagResult", upsertFlag.getReturnType().getSimpleName());

            Object created = upsertFlag.invoke(repository, 1L, 10, "First");

            assertEquals(List.of("id", "inserted"), recordComponentNames(created));

            assertEquals(1L, component(created, "id"));
            assertEquals(true, component(created, "inserted"));

            Object conflicted = upsertFlag.invoke(repository, 1L, 11, "Second");

            assertEquals(1L, component(conflicted, "id"));
            assertEquals(false, component(conflicted, "inserted"));

            Method upsertRowFlag = repository.getClass().getMethod(
                "upsertUserRowFlag",
                Long.class,
                Integer.class,
                String.class
            );

            Object createdRow = upsertRowFlag.invoke(repository, 2L, 20, "Third");

            assertEquals(List.of("users", "inserted"), recordComponentNames(createdRow));

            Object row = component(createdRow, "users");

            assertEquals("UsersRow", row.getClass().getSimpleName());
            assertEquals(2L, component(row, "id"));
            assertEquals(20, component(row, "code"));
            assertEquals("Third", component(row, "name"));
            assertEquals(true, component(createdRow, "inserted"));

            Object conflictedRow = upsertRowFlag.invoke(repository, 2L, 21, "Fourth");

            assertEquals("Fourth", component(component(conflictedRow, "users"), "name"));
            assertEquals(20, component(component(conflictedRow, "users"), "code"));
            assertEquals(false, component(conflictedRow, "inserted"));
        }
    }

    /**
     * Covers the conflict clauses that name no column target end to end: a
     * {@code DO NOTHING} without a target, a named constraint with either
     * action, a conflict-target predicate selecting a partial unique index, and
     * a {@code DO UPDATE ... WHERE} predicate that compares a stored column
     * with the proposed {@code EXCLUDED} one and with a named placeholder.
     *
     * <p>PostgreSQL resolves the constraint name and matches the partial index
     * from the target predicate, and it applies the {@code DO UPDATE}
     * predicate itself, so the returning upsert writes and returns a row only
     * while that predicate holds.
     */
    @Test
    void shouldExecuteGeneratedConflictClausesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUserOrIgnore :exec
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT DO NOTHING;

            -- name: FindOrInsertUser :optional
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT ON CONSTRAINT users_pkey DO NOTHING
            RETURNING id, name;

            -- name: RenameUserOnConstraint :exec
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            ON CONFLICT ON CONSTRAINT users_pkey DO UPDATE
            SET name = EXCLUDED.name;

            -- name: InsertActiveUserOrIgnore :exec
            INSERT INTO users (id, code, name, active)
            VALUES ($1, $2, $3, TRUE)
            ON CONFLICT (code) WHERE active DO NOTHING;

            -- name: UpsertUserIfNewer :optional
            INSERT INTO users (id, code, name)
            VALUES (:id, :code, :name)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name
            WHERE users.code < EXCLUDED.code
              AND users.name <> :blocked
            RETURNING id, code, name;

            -- name: GetUser :one
            SELECT id, code, name
            FROM users
            WHERE id = $1;
            """);

        execute("CREATE UNIQUE INDEX users_active_code_key ON users (code) WHERE active");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method getUser = repository.getClass().getMethod("getUser", Long.class);

            Method insertOrIgnore = repository.getClass().getMethod(
                "insertUserOrIgnore",
                Long.class,
                Integer.class,
                String.class
            );

            assertEquals(1, insertOrIgnore.invoke(repository, 1L, 10, "New"));
            assertEquals(0, insertOrIgnore.invoke(repository, 1L, 11, "Ignored"));

            Object kept = getUser.invoke(repository, 1L);

            assertEquals(10, component(kept, "code"));
            assertEquals("New", component(kept, "name"));

            Method findOrInsert = repository.getClass().getMethod(
                "findOrInsertUser",
                Long.class,
                Integer.class,
                String.class
            );

            Optional<?> inserted = assertInstanceOf(
                Optional.class,
                findOrInsert.invoke(repository, 2L, 20, "Returned")
            );

            assertEquals(2L, component(inserted.orElseThrow(), "id"));
            assertEquals("Returned", component(inserted.orElseThrow(), "name"));

            assertTrue(
                assertInstanceOf(
                    Optional.class,
                    findOrInsert.invoke(repository, 2L, 21, "Ignored")
                ).isEmpty()
            );

            Method renameOnConstraint = repository.getClass().getMethod(
                "renameUserOnConstraint",
                Long.class,
                Integer.class,
                String.class
            );

            assertEquals(1, renameOnConstraint.invoke(repository, 2L, 22, "Renamed"));

            Object renamed = getUser.invoke(repository, 2L);

            assertEquals(20, component(renamed, "code"));
            assertEquals("Renamed", component(renamed, "name"));

            Method insertActiveOrIgnore = repository.getClass().getMethod(
                "insertActiveUserOrIgnore",
                Long.class,
                Integer.class,
                String.class
            );

            assertEquals(1, insertActiveOrIgnore.invoke(repository, 3L, 30, "Active"));
            assertEquals(0, insertActiveOrIgnore.invoke(repository, 4L, 30, "Skipped"));

            Method upsertIfNewer = repository.getClass().getMethod(
                "upsertUserIfNewer",
                Long.class,
                Integer.class,
                String.class,
                String.class
            );

            Object created = assertInstanceOf(
                Optional.class,
                upsertIfNewer.invoke(repository, 5L, 50, "First", "Blocked")
            ).orElseThrow();

            assertEquals(List.of("id", "code", "name"), recordComponentNames(created));

            assertEquals(5L, component(created, "id"));
            assertEquals(50, component(created, "code"));
            assertEquals("First", component(created, "name"));

            Object updated = assertInstanceOf(
                Optional.class,
                upsertIfNewer.invoke(repository, 5L, 60, "Second", "Blocked")
            ).orElseThrow();

            assertEquals(50, component(updated, "code"));
            assertEquals("Second", component(updated, "name"));

            assertTrue(
                assertInstanceOf(
                    Optional.class,
                    upsertIfNewer.invoke(repository, 5L, 70, "Third", "Second")
                ).isEmpty()
            );

            Object unchanged = getUser.invoke(repository, 5L);

            assertEquals(50, component(unchanged, "code"));
            assertEquals("Second", component(unchanged, "name"));
        }
    }

    /**
     * Covers null parameter binding and null result reading for every nullable
     * column type of the schema snapshot: the row is written through the
     * generated write method with null arguments and read back through the
     * generated read method.
     */
    @Test
    void shouldBindAndReadNullValuesThroughGeneratedCode() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUser :exec
            INSERT INTO users
                (id, code, score, name, bio, active, birth_date, created_at, balance,
                 external_id, updated_at)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11);

            -- name: GetUser :one
            SELECT id, code, score, name, bio, active, birth_date, created_at, balance,
                   external_id, updated_at
            FROM users
            WHERE id = $1;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertUser",
                Long.class,
                Integer.class,
                Short.class,
                String.class,
                String.class,
                Boolean.class,
                LocalDate.class,
                LocalDateTime.class,
                BigDecimal.class,
                UUID.class,
                OffsetDateTime.class
            );

            Object affectedRows = insertMethod.invoke(
                repository,
                6L,
                42,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
            );

            assertEquals(1, affectedRows);

            Method queryMethod = repository.getClass().getMethod("getUser", Long.class);

            Object result = queryMethod.invoke(repository, 6L);

            assertNotNull(result);

            assertEquals(6L, component(result, "id"));
            assertEquals(42, component(result, "code"));
            assertNull(component(result, "score"));
            assertNull(component(result, "name"));
            assertNull(component(result, "bio"));
            assertNull(component(result, "active"));
            assertNull(component(result, "birthDate"));
            assertNull(component(result, "createdAt"));
            assertNull(component(result, "balance"));
            assertNull(component(result, "externalId"));
            assertNull(component(result, "updatedAt"));
        }
    }

    /**
     * Covers the PostgreSQL round trip of the serial, UUID, and
     * timestamptz mappings: every value is written through the generated
     * write method and read back through the generated read method.
     *
     * <p>PostgreSQL normalizes a {@code timestamptz} to the session time zone,
     * so the read value is compared by instant rather than by offset.
     */
    @Test
    void shouldRoundTripSerialUuidAndTimestampWithTimeZoneValues() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUser :exec
            INSERT INTO users (id, code, serial_id, revision, external_id, updated_at)
            VALUES ($1, $2, $3, $4, $5, $6);

            -- name: GetUser :one
            SELECT id, serial_id, revision, external_id, updated_at
            FROM users
            WHERE id = $1;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertUser",
                Long.class,
                Integer.class,
                Integer.class,
                Long.class,
                UUID.class,
                OffsetDateTime.class
            );

            Object affectedRows = insertMethod.invoke(
                repository,
                7L,
                42,
                101,
                202L,
                EXTERNAL_ID,
                UPDATED_AT
            );

            assertEquals(1, affectedRows);

            Method queryMethod = repository.getClass().getMethod("getUser", Long.class);

            Object result = queryMethod.invoke(repository, 7L);

            assertNotNull(result);

            assertEquals(
                List.of("id", "serialId", "revision", "externalId", "updatedAt"),
                recordComponentNames(result)
            );

            assertEquals(7L, component(result, "id"));
            assertEquals(101, component(result, "serialId"));
            assertEquals(202L, component(result, "revision"));
            assertEquals(EXTERNAL_ID, component(result, "externalId"));

            OffsetDateTime updatedAt = assertInstanceOf(
                OffsetDateTime.class,
                component(result, "updatedAt")
            );

            assertEquals(UPDATED_AT.toInstant(), updatedAt.toInstant());
        }
    }

    /**
     * Proves that a snapshot declaring the PostgreSQL type spellings is valid
     * PostgreSQL DDL and round trips through generated code: the non-serial
     * columns are written through the generated write method and read back with
     * the Java types the spellings map to, while the omitted serial columns are
     * filled by their sequences.
     *
     * <p>PostgreSQL blank-pads a {@code character} value to the declared
     * length, so {@code "ab"} written into {@code CHAR(3)} reads back as
     * {@code "ab "}. A {@code timestamptz} is normalized to the session time
     * zone, so it is compared by instant.
     */
    @Test
    void shouldRoundTripPostgresTypeSpellingValues() throws Exception {
        execute(ALIAS_SCHEMA);

        Path classesDirectory = generateAndCompile(
            ALIAS_SCHEMA,
            """
                -- name: InsertUserAlias :exec
                INSERT INTO user_aliases
                    (id, code, score, label, tag, initials, created_at, updated_at)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8);

                -- name: GetUserAlias :one
                SELECT id, code, score, label, tag, initials, created_at, updated_at,
                       small_serial, serial_two, serial_four, serial_eight
                FROM user_aliases
                WHERE id = $1;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertUserAlias",
                Long.class,
                Integer.class,
                Short.class,
                String.class,
                String.class,
                String.class,
                LocalDateTime.class,
                OffsetDateTime.class
            );

            Object affectedRows = insertMethod.invoke(
                repository,
                8L,
                42,
                (short) 7,
                "gold",
                "ab",
                "xyz",
                LocalDateTime.of(2026, 1, 1, 10, 0),
                UPDATED_AT
            );

            assertEquals(1, affectedRows);

            Object result = repository
                .getClass()
                .getMethod("getUserAlias", Long.class)
                .invoke(repository, 8L);

            assertNotNull(result);

            assertEquals(
                List.of(
                    "id",
                    "code",
                    "score",
                    "label",
                    "tag",
                    "initials",
                    "createdAt",
                    "updatedAt",
                    "smallSerial",
                    "serialTwo",
                    "serialFour",
                    "serialEight"
                ),
                recordComponentNames(result)
            );

            assertEquals(
                List.of(
                    Long.class,
                    Integer.class,
                    Short.class,
                    String.class,
                    String.class,
                    String.class,
                    LocalDateTime.class,
                    OffsetDateTime.class,
                    Short.class,
                    Short.class,
                    Integer.class,
                    Long.class
                ),
                recordComponentTypes(result)
            );

            assertEquals(8L, component(result, "id"));
            assertEquals(42, component(result, "code"));
            assertEquals((short) 7, component(result, "score"));
            assertEquals("gold", component(result, "label"));
            assertEquals("ab ", component(result, "tag"));
            assertEquals("xyz", component(result, "initials"));
            assertEquals(
                LocalDateTime.of(2026, 1, 1, 10, 0),
                component(result, "createdAt")
            );

            OffsetDateTime updatedAt = assertInstanceOf(
                OffsetDateTime.class,
                component(result, "updatedAt")
            );

            assertEquals(UPDATED_AT.toInstant(), updatedAt.toInstant());

            assertEquals((short) 1, component(result, "smallSerial"));
            assertEquals((short) 1, component(result, "serialTwo"));
            assertEquals(1, component(result, "serialFour"));
            assertEquals(1L, component(result, "serialEight"));
        }
    }

    /**
     * Proves that the floating-point, binary, and time spellings round trip
     * through generated code: one row is written with non-null values and one
     * with nulls, and both are read back as {@code Float}, {@code Double},
     * {@code byte[]}, and {@code LocalTime} components. A {@code FLOAT(24)}
     * column round trips as a {@code Float} and a {@code FLOAT} column as a
     * {@code Double}, which is the type each precision selects.
     */
    @Test
    void shouldRoundTripFloatingPointBinaryAndTimeValues() throws Exception {
        execute(MEASUREMENT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            MEASUREMENT_SCHEMA,
            """
                -- name: InsertMeasurement :exec
                INSERT INTO measurements
                    (id, amount, ratio, rate, total, average, weight, payload,
                     opened_at, closed_at)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10);

                -- name: GetMeasurement :one
                SELECT id, amount, ratio, rate, total, average, weight, payload,
                       opened_at, closed_at
                FROM measurements
                WHERE id = $1;
                """
        );

        byte[] payload = { 1, 2, 3, -128 };

        LocalTime openedAt = LocalTime.of(9, 30);
        LocalTime closedAt = LocalTime.of(17, 45, 30);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertMeasurement",
                Long.class,
                Float.class,
                Float.class,
                Float.class,
                Double.class,
                Double.class,
                Double.class,
                byte[].class,
                LocalTime.class,
                LocalTime.class
            );

            assertEquals(
                1,
                insertMethod.invoke(
                    repository,
                    1L,
                    1.5f,
                    2.25f,
                    5.75f,
                    3.5d,
                    4.125d,
                    6.0625d,
                    payload,
                    openedAt,
                    closedAt
                )
            );

            assertEquals(
                1,
                insertMethod.invoke(
                    repository,
                    2L,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null
                )
            );

            Method queryMethod = repository.getClass().getMethod("getMeasurement", Long.class);

            Object result = queryMethod.invoke(repository, 1L);

            assertNotNull(result);

            assertEquals(
                List.of(
                    "id",
                    "amount",
                    "ratio",
                    "rate",
                    "total",
                    "average",
                    "weight",
                    "payload",
                    "openedAt",
                    "closedAt"
                ),
                recordComponentNames(result)
            );

            assertEquals(
                List.of(
                    Long.class,
                    Float.class,
                    Float.class,
                    Float.class,
                    Double.class,
                    Double.class,
                    Double.class,
                    byte[].class,
                    LocalTime.class,
                    LocalTime.class
                ),
                recordComponentTypes(result)
            );

            assertEquals(1.5f, component(result, "amount"));
            assertEquals(2.25f, component(result, "ratio"));
            assertEquals(5.75f, component(result, "rate"));
            assertEquals(3.5d, component(result, "total"));
            assertEquals(4.125d, component(result, "average"));
            assertEquals(6.0625d, component(result, "weight"));
            assertArrayEquals(
                payload,
                assertInstanceOf(byte[].class, component(result, "payload"))
            );
            assertEquals(openedAt, component(result, "openedAt"));
            assertEquals(closedAt, component(result, "closedAt"));

            Object nullResult = queryMethod.invoke(repository, 2L);

            assertNotNull(nullResult);

            assertEquals(2L, component(nullResult, "id"));
            assertNull(component(nullResult, "amount"));
            assertNull(component(nullResult, "ratio"));
            assertNull(component(nullResult, "rate"));
            assertNull(component(nullResult, "total"));
            assertNull(component(nullResult, "average"));
            assertNull(component(nullResult, "weight"));
            assertNull(component(nullResult, "payload"));
            assertNull(component(nullResult, "openedAt"));
            assertNull(component(nullResult, "closedAt"));
        }
    }

    /**
     * Proves that enum values round trip through generated code: the generated
     * constants carry PostgreSQL's own labels in its own sort order, a null and
     * a non-null value are written as {@code INSERT} values and read back as
     * constants of the generated enum, and an equality predicate matches by
     * label. The compared parameter is non-null, so a null argument fails
     * before the statement runs.
     */
    @Test
    void shouldRoundTripEnumValues() throws Exception {
        execute(STAGE_EVENT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            STAGE_EVENT_SCHEMA,
            """
                -- name: InsertStageEvent :exec
                INSERT INTO stage_events (id, setting, title)
                VALUES ($1, $2, $3);

                -- name: GetStageEvent :one
                SELECT id, setting, title
                FROM stage_events
                WHERE id = $1;

                -- name: FindStageEventBySetting :optional
                SELECT id, setting, title
                FROM stage_events
                WHERE setting = $1;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> stageSetting = Class.forName(
                "generated.enums.StageSetting",
                true,
                classLoader
            );

            assertTrue(stageSetting.isEnum());

            Object[] constants = stageSetting.getEnumConstants();

            assertEquals(
                List.of("INDOOR", "COVERED", "OUTDOOR", "OPEN_AIR"),
                Arrays.stream(constants).map(Object::toString).toList()
            );

            Method value = stageSetting.getMethod("value");

            List<Object> labels = new ArrayList<>();

            for (Object constant : constants) {
                labels.add(value.invoke(constant));
            }

            assertEquals(enumLabels("stage_setting"), labels);

            Object covered = constants[1];

            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertStageEvent",
                Long.class,
                stageSetting,
                String.class
            );

            assertEquals(1, insertMethod.invoke(repository, 1L, covered, "Covered Stage"));
            assertEquals(1, insertMethod.invoke(repository, 2L, null, null));

            Method queryMethod = repository.getClass().getMethod("getStageEvent", Long.class);

            Object result = queryMethod.invoke(repository, 1L);

            assertNotNull(result);

            assertEquals(
                List.of("id", "setting", "title"),
                recordComponentNames(result)
            );

            assertEquals(
                List.of(Long.class, stageSetting, String.class),
                recordComponentTypes(result)
            );

            assertEquals(covered, component(result, "setting"));
            assertEquals("Covered Stage", component(result, "title"));

            Object nullResult = queryMethod.invoke(repository, 2L);

            assertNotNull(nullResult);

            assertEquals(2L, component(nullResult, "id"));
            assertNull(component(nullResult, "setting"));

            Method findMethod = repository.getClass().getMethod(
                "findStageEventBySetting",
                stageSetting
            );

            Optional<?> found = assertInstanceOf(
                Optional.class,
                findMethod.invoke(repository, covered)
            );

            assertEquals(1L, component(found.orElseThrow(), "id"));

            assertEquals(
                "Parameter 'setting' of query 'FindStageEventBySetting' in UsersRepository"
                    + " must not be null",
                assertThrows(
                    InvocationTargetException.class,
                    () -> findMethod.invoke(repository, new Object[] { null })
                )
                    .getCause()
                    .getMessage()
            );
        }
    }

    /**
     * Proves that a schema whose enum types are named exactly like the JDK,
     * runtime, and JSpecify types generated code writes generates code that
     * compiles and runs: every one of the eight generated enums is bound and
     * read back as its own constant by the {@code :one} insert that returns
     * the whole row, the {@code :optional} read, and the {@code :many} read,
     * the nullable enum column round trips as a constant and as {@code null},
     * and the {@code :exec} update rewrites each of them beside its nullable
     * text, numeric, and date columns.
     */
    @Test
    void shouldRoundTripEnumTypesNamedLikeTheTypesGeneratedCodeWrites() throws Exception {
        String schema = fixture("/shadowed-names/schema.sql");

        execute(schema);

        Path classesDirectory = generateAndCompile(
            schema,
            fixture("/shadowed-names/queries.sql")
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> optionalEnum = enumClass(classLoader, "Optional");
            Class<?> bigDecimalEnum = enumClass(classLoader, "BigDecimal");
            Class<?> localDateEnum = enumClass(classLoader, "LocalDate");
            Class<?> objectsEnum = enumClass(classLoader, "Objects");
            Class<?> arraysEnum = enumClass(classLoader, "Arrays");
            Class<?> nullableEnum = enumClass(classLoader, "Nullable");
            Class<?> nullMarkedEnum = enumClass(classLoader, "NullMarked");
            Class<?> stringEnum = enumClass(classLoader, "String");

            Object repository = newRepository(classLoader);

            Method insert = repository.getClass().getMethod(
                "insertMeasurement",
                String.class,
                String.class,
                BigDecimal.class,
                BigDecimal.class,
                LocalDate.class,
                LocalDate.class,
                optionalEnum,
                bigDecimalEnum,
                localDateEnum,
                objectsEnum,
                arraysEnum,
                nullableEnum,
                nullMarkedEnum,
                stringEnum,
                optionalEnum
            );

            Object inserted = insert.invoke(
                repository,
                "first",
                "a note",
                new BigDecimal("1.50"),
                new BigDecimal("2.50"),
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 2),
                constant(optionalEnum, "PRESENT"),
                constant(bigDecimalEnum, "SMALL"),
                constant(localDateEnum, "TODAY"),
                constant(objectsEnum, "ONE"),
                constant(arraysEnum, "EMPTY"),
                constant(nullableEnum, "MAYBE"),
                constant(nullMarkedEnum, "MARKED"),
                constant(stringEnum, "TEXT"),
                constant(optionalEnum, "ABSENT")
            );

            assertNotNull(inserted);

            assertEquals("first", component(inserted, "label"));
            assertEquals("a note", component(inserted, "note"));
            assertEquals(new BigDecimal("1.50"), component(inserted, "total"));
            assertEquals(new BigDecimal("2.50"), component(inserted, "balance"));
            assertEquals(LocalDate.of(2026, 1, 1), component(inserted, "takenOn"));
            assertEquals(LocalDate.of(2026, 2, 2), component(inserted, "closedOn"));

            assertEquals(constant(optionalEnum, "PRESENT"), component(inserted, "presence"));
            assertEquals(constant(bigDecimalEnum, "SMALL"), component(inserted, "magnitude"));
            assertEquals(constant(localDateEnum, "TODAY"), component(inserted, "dayKind"));
            assertEquals(constant(objectsEnum, "ONE"), component(inserted, "countKind"));
            assertEquals(constant(arraysEnum, "EMPTY"), component(inserted, "listKind"));
            assertEquals(constant(nullableEnum, "MAYBE"), component(inserted, "maybeKind"));
            assertEquals(constant(nullMarkedEnum, "MARKED"), component(inserted, "markKind"));
            assertEquals(constant(stringEnum, "TEXT"), component(inserted, "textKind"));
            assertEquals(constant(optionalEnum, "ABSENT"), component(inserted, "sparePresence"));

            Object second = insert.invoke(
                repository,
                "second",
                null,
                new BigDecimal("3.50"),
                null,
                LocalDate.of(2026, 3, 3),
                null,
                constant(optionalEnum, "ABSENT"),
                constant(bigDecimalEnum, "LARGE"),
                constant(localDateEnum, "TOMORROW"),
                constant(objectsEnum, "MANY"),
                constant(arraysEnum, "FILLED"),
                constant(nullableEnum, "NEVER"),
                constant(nullMarkedEnum, "UNMARKED"),
                constant(stringEnum, "BLANK"),
                null
            );

            assertNotNull(second);

            assertNull(component(second, "note"));
            assertNull(component(second, "balance"));
            assertNull(component(second, "closedOn"));
            assertNull(component(second, "sparePresence"));

            assertEquals(constant(stringEnum, "BLANK"), component(second, "textKind"));

            Long id = assertInstanceOf(Long.class, component(inserted, "id"));

            Method find = repository.getClass().getMethod("findMeasurement", Long.class);

            Object found = assertInstanceOf(Optional.class, find.invoke(repository, id))
                .orElseThrow();

            assertEquals(constant(optionalEnum, "PRESENT"), component(found, "presence"));
            assertEquals(constant(stringEnum, "TEXT"), component(found, "textKind"));
            assertEquals(constant(optionalEnum, "ABSENT"), component(found, "sparePresence"));

            List<?> all = assertInstanceOf(
                List.class,
                repository.getClass().getMethod("listMeasurements").invoke(repository)
            );

            assertEquals(2, all.size());

            assertEquals(constant(nullableEnum, "MAYBE"), component(all.get(0), "maybeKind"));
            assertEquals(constant(nullableEnum, "NEVER"), component(all.get(1), "maybeKind"));

            Method update = repository.getClass().getMethod(
                "updateMeasurementKinds",
                Long.class,
                optionalEnum,
                bigDecimalEnum,
                localDateEnum,
                objectsEnum,
                arraysEnum,
                nullableEnum,
                nullMarkedEnum,
                stringEnum,
                optionalEnum,
                String.class,
                BigDecimal.class,
                LocalDate.class
            );

            assertEquals(
                1,
                update.invoke(
                    repository,
                    id,
                    constant(optionalEnum, "ABSENT"),
                    constant(bigDecimalEnum, "LARGE"),
                    constant(localDateEnum, "TOMORROW"),
                    constant(objectsEnum, "MANY"),
                    constant(arraysEnum, "FILLED"),
                    constant(nullableEnum, "NEVER"),
                    constant(nullMarkedEnum, "UNMARKED"),
                    constant(stringEnum, "BLANK"),
                    null,
                    null,
                    null,
                    null
                )
            );

            Object updated = assertInstanceOf(Optional.class, find.invoke(repository, id))
                .orElseThrow();

            assertEquals(constant(optionalEnum, "ABSENT"), component(updated, "presence"));
            assertEquals(constant(bigDecimalEnum, "LARGE"), component(updated, "magnitude"));
            assertEquals(constant(localDateEnum, "TOMORROW"), component(updated, "dayKind"));
            assertEquals(constant(objectsEnum, "MANY"), component(updated, "countKind"));
            assertEquals(constant(arraysEnum, "FILLED"), component(updated, "listKind"));
            assertEquals(constant(nullableEnum, "NEVER"), component(updated, "maybeKind"));
            assertEquals(constant(nullMarkedEnum, "UNMARKED"), component(updated, "markKind"));
            assertEquals(constant(stringEnum, "BLANK"), component(updated, "textKind"));

            assertNull(component(updated, "sparePresence"));
            assertNull(component(updated, "note"));
            assertNull(component(updated, "balance"));
            assertNull(component(updated, "closedOn"));
        }
    }

    /** The generated enum of one enum type, loaded from the compiled tree. */
    private Class<?> enumClass(URLClassLoader classLoader, String typeName) throws Exception {
        Class<?> enumClass = Class.forName("generated.enums." + typeName, true, classLoader);

        assertTrue(enumClass.isEnum(), typeName);

        return enumClass;
    }

    /** One constant of a generated enum, by its generated name. */
    private Object constant(Class<?> enumClass, String constantName) {
        return Arrays.stream(enumClass.getEnumConstants())
            .filter(constant -> constant.toString().equals(constantName))
            .findFirst()
            .orElseThrow();
    }

    /** The text of one fixture file of the test resources. */
    private String fixture(String resource) throws Exception {
        URL url = PostgresIntegrationTest.class.getResource(resource);

        assertNotNull(url, "missing fixture: " + resource);

        return Files.readString(Path.of(url.toURI()));
    }

    /**
     * Proves that a bare identity key, declared without {@code NOT NULL}, round
     * trips as a value end to end: PostgreSQL accepts the snapshot as written,
     * the generated {@code RETURNING id} returns the {@code Long} PostgreSQL
     * generated instead of a record, a {@code SELECT id} returns a
     * {@code List} of them, and the table's row record carries a non-null
     * {@code id}.
     */
    @Test
    void shouldReturnTheValueOfABareIdentityKeyAgainstPostgres() throws Exception {
        execute(IDENTITY_KEY_SCHEMA);

        Path classesDirectory = generateAndCompile(
            IDENTITY_KEY_SCHEMA,
            """
                -- name: InsertSession :one
                INSERT INTO sessions (note)
                VALUES ($1)
                RETURNING id;

                -- name: ListSessionIds :many
                SELECT id
                FROM sessions
                ORDER BY id;

                -- name: ListSessions :many
                SELECT *
                FROM sessions
                ORDER BY id;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertSession = repository.getClass().getMethod(
                "insertSession",
                String.class
            );

            assertEquals(Long.class, insertSession.getReturnType());

            assertEquals(1L, insertSession.invoke(repository, "first"));
            assertEquals(2L, insertSession.invoke(repository, new Object[] { null }));

            assertEquals(
                List.of(1L, 2L),
                repository.getClass().getMethod("listSessionIds").invoke(repository)
            );

            List<?> rows = (List<?>) repository
                .getClass()
                .getMethod("listSessions")
                .invoke(repository);

            assertEquals(
                List.of(Long.class, String.class),
                recordComponentTypes(rows.get(0))
            );

            assertEquals(1L, component(rows.get(0), "id"));
            assertEquals("first", component(rows.get(0), "note"));
            assertEquals(2L, component(rows.get(1), "id"));
            assertNull(component(rows.get(1), "note"));
        }
    }

    /**
     * Proves the replace-an-enum migration end to end: the schema that renames
     * the replacement type onto the replaced name and then renames one of its
     * labels is run as PostgreSQL DDL, and the generated enum carries the
     * labels PostgreSQL ends with, in its own sort order. A list predicate over
     * the retyped column binds its labels as a server array of the renamed
     * type, which PostgreSQL would reject under the replacement's own name, and
     * the enum array column is read back as constants of the generated enum.
     */
    @Test
    void shouldExecuteGeneratedCodeOverAReplacedEnumTypeAgainstPostgres() throws Exception {
        execute(REPLACED_STAGE_SETTING_SCHEMA);

        Path classesDirectory = generateAndCompile(
            REPLACED_STAGE_SETTING_SCHEMA,
            """
                -- name: ListStageEventsBySettings :many
                SELECT id, setting, past, title
                FROM stage_events
                WHERE setting = ANY($1)
                ORDER BY id;
                """
        );

        execute("""
            INSERT INTO stage_events (id, setting, past, title)
            VALUES
                (1, 'indoor', '{indoor}', 'Indoor Stage'),
                (2, 'partly covered', '{indoor,outdoor}', 'Covered Stage'),
                (3, 'outdoor', '{outdoor,indoor}', 'Outdoor Stage')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> stageSetting = Class.forName(
                "generated.enums.StageSetting",
                true,
                classLoader
            );

            Object[] constants = stageSetting.getEnumConstants();

            assertEquals(
                List.of("INDOOR", "PARTLY_COVERED", "OUTDOOR"),
                Arrays.stream(constants).map(Object::toString).toList()
            );

            Method value = stageSetting.getMethod("value");

            List<Object> labels = new ArrayList<>();

            for (Object constant : constants) {
                labels.add(value.invoke(constant));
            }

            assertEquals(enumLabels("stage_setting"), labels);

            Object repository = newRepository(classLoader);

            Object rows = repository.getClass()
                .getMethod("listStageEventsBySettings", List.class)
                .invoke(repository, List.of(constants[0], constants[2]));

            List<Object> titles = new ArrayList<>();

            for (Object row : (List<?>) rows) {
                titles.add(component(row, "title"));
            }

            assertEquals(List.of("Indoor Stage", "Outdoor Stage"), titles);

            Object first = ((List<?>) rows).get(0);

            assertEquals(constants[0], component(first, "setting"));
            assertEquals(List.of(constants[0]), component(first, "past"));

            assertEquals(
                List.of(constants[2], constants[0]),
                component(((List<?>) rows).get(1), "past")
            );
        }
    }

    /**
     * Proves that a one-dimensional array round trips through generated code
     * for every element type sqlcj maps: a non-empty list holding a
     * {@code null} element, an empty list, and a {@code null} list are written
     * and read back as {@code List} components of the element's Java type. A
     * {@code TIMESTAMP WITH TIME ZONE} element is compared by instant, because
     * PostgreSQL normalizes the stored value to the session time zone, and a
     * {@code CHAR(n)} element is compared with its stored value, which
     * PostgreSQL pads to the declared length.
     */
    @Test
    void shouldRoundTripArrayValues() throws Exception {
        execute(ARRAY_SCHEMA);

        Path classesDirectory = generateAndCompile(
            ARRAY_SCHEMA,
            """
                -- name: InsertArrayValues :exec
                INSERT INTO array_values (
                    id, codes, keys, scores, flags, labels, notes, days, times,
                    moments, instants, amounts, ratios, weights, externals, past,
                    marks
                )
                VALUES (
                    $1, $2, $3, $4, $5, $6, $7, $8, $9,
                    $10, $11, $12, $13, $14, $15, $16, $17
                );

                -- name: GetArrayValues :one
                SELECT *
                FROM array_values
                WHERE id = $1;

                -- name: FindArrayValuesByMarks :one
                SELECT id
                FROM array_values
                WHERE marks = $1;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> stageSetting = Class.forName(
                "generated.enums.StageSetting",
                true,
                classLoader
            );

            Object[] constants = stageSetting.getEnumConstants();

            List<List<?>> values = List.of(
                Arrays.asList(1, null, 3),
                Arrays.asList(10L, null, 30L),
                Arrays.asList((short) 1, null, (short) 3),
                Arrays.asList(true, null, false),
                Arrays.asList("first", null, "second"),
                Arrays.asList("note one", null, "note two"),
                Arrays.asList(LocalDate.of(2026, 1, 15), null, LocalDate.of(2026, 2, 20)),
                Arrays.asList(LocalTime.of(10, 15, 30), null, LocalTime.of(23, 59)),
                Arrays.asList(
                    LocalDateTime.of(2026, 1, 1, 10, 0),
                    null,
                    LocalDateTime.of(2026, 2, 1, 11, 30)
                ),
                Arrays.asList(
                    OffsetDateTime.of(2026, 1, 1, 10, 0, 0, 0, ZoneOffset.UTC),
                    null,
                    OffsetDateTime.of(2026, 2, 1, 11, 30, 0, 0, ZoneOffset.ofHours(2))
                ),
                Arrays.asList(new BigDecimal("100.50"), null, new BigDecimal("200.25")),
                Arrays.asList(1.5f, null, 2.5f),
                Arrays.asList(1.25, null, 2.5),
                Arrays.asList(
                    UUID.fromString("0f2a0e2e-95f0-4a0f-8f07-2b0f2f3c9a11"),
                    null,
                    UUID.fromString("7c9a1f4e-6b3d-4a5e-9f2b-1d8c0a6e4b22")
                ),
                Arrays.asList(constants[0], null, constants[1]),
                Arrays.asList("ab", null, "c")
            );

            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertArrayValues",
                arrayParameterTypes()
            );

            assertEquals(1, insertMethod.invoke(repository, arguments(1L, values)));
            assertEquals(1, insertMethod.invoke(repository, arguments(2L, emptyLists())));
            assertEquals(1, insertMethod.invoke(repository, arguments(3L, nullLists())));

            Method queryMethod = repository.getClass().getMethod("getArrayValues", Long.class);

            Object filled = queryMethod.invoke(repository, 1L);

            List<String> componentNames = new ArrayList<>();

            componentNames.add("id");
            componentNames.addAll(ARRAY_COLUMNS);

            assertEquals(componentNames, recordComponentNames(filled));

            for (String column : ARRAY_COLUMNS) {
                assertInstanceOf(List.class, component(filled, column));
            }

            for (int index = 0; index < ARRAY_COLUMNS.size(); index++) {
                String column = ARRAY_COLUMNS.get(index);

                if (column.equals("instants") || column.equals("marks")) {
                    continue;
                }

                assertEquals(values.get(index), component(filled, column), column);
            }

            List<?> instants = (List<?>) component(filled, "instants");

            assertEquals(3, instants.size());
            assertNull(instants.get(1));

            assertTrue(
                ((OffsetDateTime) values.get(9).get(0))
                    .isEqual((OffsetDateTime) instants.get(0))
            );

            assertTrue(
                ((OffsetDateTime) values.get(9).get(2))
                    .isEqual((OffsetDateTime) instants.get(2))
            );

            assertEquals(
                Arrays.asList("ab ", null, "c  "),
                component(filled, "marks"),
                "marks"
            );

            Method findByMarks = repository.getClass().getMethod(
                "findArrayValuesByMarks",
                List.class
            );

            assertEquals(
                1L,
                findByMarks.invoke(repository, values.get(values.size() - 1)),
                "a single primary-key column returns its value"
            );

            Object empty = queryMethod.invoke(repository, 2L);

            for (String column : ARRAY_COLUMNS) {
                assertEquals(List.of(), component(empty, column), column);
            }

            Object missing = queryMethod.invoke(repository, 3L);

            for (String column : ARRAY_COLUMNS) {
                assertNull(component(missing, column), column);
            }
        }
    }

    /** The parameter types of the generated array insert: an id and 16 lists. */
    private Class<?>[] arrayParameterTypes() {
        Class<?>[] parameterTypes = new Class<?>[ARRAY_COLUMNS.size() + 1];

        parameterTypes[0] = Long.class;

        Arrays.fill(parameterTypes, 1, parameterTypes.length, List.class);

        return parameterTypes;
    }

    private Object[] arguments(long id, List<List<?>> values) {
        List<Object> arguments = new ArrayList<>();

        arguments.add(id);
        arguments.addAll(values);

        return arguments.toArray();
    }

    private List<List<?>> emptyLists() {
        return repeated(List.of());
    }

    private List<List<?>> nullLists() {
        return repeated(null);
    }

    /** One list per array column, each the same value. */
    private List<List<?>> repeated(List<?> value) {
        List<List<?>> lists = new ArrayList<>();

        for (int index = 0; index < ARRAY_COLUMNS.size(); index++) {
            lists.add(value);
        }

        return lists;
    }

    /**
     * Proves that a cast subscript of an array column reads and filters by one
     * element through generated code: the projection is a {@code String}
     * component rather than the column's {@code List}, and the cast placeholder
     * compared with the subscript takes the element's Java type.
     */
    @Test
    void shouldReadAndFilterASubscriptedArrayElement() throws Exception {
        execute(ARRAY_SCHEMA);
        execute(
            "INSERT INTO array_values (id, labels) VALUES (1, ARRAY['first', 'second'])"
        );

        Path classesDirectory = generateAndCompile(
            ARRAY_SCHEMA,
            """
                -- name: FindFirstLabel :optional
                SELECT labels[1]::text AS first
                FROM array_values
                WHERE labels[1] = :label::text;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method findFirstLabel = repository.getClass().getMethod(
                "findFirstLabel",
                String.class
            );

            Optional<?> found = assertInstanceOf(
                Optional.class,
                findFirstLabel.invoke(repository, "first")
            );

            Object row = found.orElseThrow();

            assertEquals(List.of("first"), recordComponentNames(row));
            assertEquals(List.of(String.class), recordComponentTypes(row));
            assertEquals("first", component(row, "first"));

            assertTrue(
                assertInstanceOf(
                    Optional.class,
                    findFirstLabel.invoke(repository, "second")
                ).isEmpty()
            );
        }
    }

    /**
     * Proves that JSON text round trips through generated code: one row is
     * written with JSON values and one with nulls, both are read back as
     * {@code String} components, and a {@code JSONB} equality predicate matches
     * by value rather than by text. {@code JSON} keeps the text as written and
     * {@code JSONB} reads back as PostgreSQL normalizes it. The equality
     * predicate is proven on {@code JSONB} alone, because PostgreSQL defines no
     * {@code json = json} operator, and its parameter is non-null, so a null
     * argument fails before the statement runs.
     */
    @Test
    void shouldRoundTripJsonValues() throws Exception {
        execute(DOCUMENT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            DOCUMENT_SCHEMA,
            """
                -- name: InsertDocument :exec
                INSERT INTO documents (id, payload, config)
                VALUES ($1, $2, $3);

                -- name: GetDocument :one
                SELECT id, payload, config
                FROM documents
                WHERE id = $1;

                -- name: FindDocumentByConfig :optional
                SELECT id, payload, config
                FROM documents
                WHERE config = $1;
                """
        );

        String payload = "{\"b\":  2,\n \"a\": 1}";
        String config = "{\"b\": 2, \"a\": 1}";

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertDocument",
                Long.class,
                String.class,
                String.class
            );

            assertEquals(1, insertMethod.invoke(repository, 1L, payload, config));
            assertEquals(1, insertMethod.invoke(repository, 2L, null, null));

            Method queryMethod = repository.getClass().getMethod("getDocument", Long.class);

            Object result = queryMethod.invoke(repository, 1L);

            assertNotNull(result);

            assertEquals(
                List.of("id", "payload", "config"),
                recordComponentNames(result)
            );

            assertEquals(
                List.of(Long.class, String.class, String.class),
                recordComponentTypes(result)
            );

            assertEquals(payload, component(result, "payload"));
            assertEquals("{\"a\": 1, \"b\": 2}", component(result, "config"));

            Object nullResult = queryMethod.invoke(repository, 2L);

            assertNotNull(nullResult);

            assertEquals(2L, component(nullResult, "id"));
            assertNull(component(nullResult, "payload"));
            assertNull(component(nullResult, "config"));

            Method findMethod = repository.getClass().getMethod(
                "findDocumentByConfig",
                String.class
            );

            Optional<?> found = assertInstanceOf(
                Optional.class,
                findMethod.invoke(repository, "{\"a\":1,   \"b\":2}")
            );

            assertEquals(1L, component(found.orElseThrow(), "id"));

            assertEquals(
                "Parameter 'config' of query 'FindDocumentByConfig' in UsersRepository"
                    + " must not be null",
                assertThrows(
                    InvocationTargetException.class,
                    () -> findMethod.invoke(repository, new Object[] { null })
                )
                    .getCause()
                    .getMessage()
            );
        }
    }

    /**
     * Proves that the JSONB key-existence operators run as written: the
     * executed statement writes each of them doubled, which the PostgreSQL
     * driver reads as the operator rather than as a placeholder, so a literal
     * key, a literal key list, a key list beside another predicate, and a
     * {@code text[]} list bound from a parameter all select the rows whose
     * {@code JSONB} column has those keys.
     */
    @Test
    void shouldRunJsonbKeyExistenceOperators() throws Exception {
        execute(DOCUMENT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            DOCUMENT_SCHEMA,
            """
                -- name: InsertDocument :exec
                INSERT INTO documents (id, payload, config)
                VALUES ($1, $2, $3);

                -- name: FindDocumentsWithKey :many
                SELECT id
                FROM documents
                WHERE config ? 'vip'
                ORDER BY id;

                -- name: FindDocumentsWithAnyKey :many
                SELECT id
                FROM documents
                WHERE config ?| array['a','b']
                ORDER BY id;

                -- name: FindDocumentsWithAllKeys :many
                SELECT id
                FROM documents
                WHERE config ?& array['a'] AND id = :id
                ORDER BY id;

                -- name: FindDocumentsByKeys :many
                SELECT id
                FROM documents
                WHERE config ?| :keys
                ORDER BY id;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertDocument",
                Long.class,
                String.class,
                String.class
            );

            insertMethod.invoke(repository, 1L, null, "{\"vip\": true, \"a\": 1}");
            insertMethod.invoke(repository, 2L, null, "{\"a\": 1, \"b\": 2}");
            insertMethod.invoke(repository, 3L, null, "{\"c\": 3}");

            assertEquals(
                List.of(1L),
                repository.getClass()
                    .getMethod("findDocumentsWithKey")
                    .invoke(repository)
            );

            assertEquals(
                List.of(1L, 2L),
                repository.getClass()
                    .getMethod("findDocumentsWithAnyKey")
                    .invoke(repository)
            );

            assertEquals(
                List.of(2L),
                repository.getClass()
                    .getMethod("findDocumentsWithAllKeys", Long.class)
                    .invoke(repository, 2L)
            );

            assertEquals(
                List.of(2L, 3L),
                repository.getClass()
                    .getMethod("findDocumentsByKeys", List.class)
                    .invoke(repository, List.of("b", "c"))
            );
        }
    }

    /**
     * Proves that a placeholder the compared column types runs without a cast
     * under {@code IS [NOT] DISTINCT FROM} and the regular-expression matches
     * {@code ~}, {@code ~*}, {@code !~}, and {@code !~*}, and that a
     * placeholder compared with a {@code ->>} result binds {@code text}: each
     * query selects the rows PostgreSQL 16 matches for it, including a
     * {@code null} argument of {@code IS [NOT] DISTINCT FROM}, which the
     * operator reads as a value of its own.
     */
    @Test
    void shouldRunColumnTypedPredicateOperators() throws Exception {
        execute(MATCH_SCHEMA);

        Path classesDirectory = generateAndCompile(
            MATCH_SCHEMA,
            """
                -- name: InsertProbe :exec
                INSERT INTO probes (id, n, name, meta)
                VALUES ($1, $2, $3, $4);

                -- name: FindProbesDistinctFromN :many
                SELECT id
                FROM probes
                WHERE n IS DISTINCT FROM :n
                ORDER BY id;

                -- name: FindProbesNotDistinctFromN :many
                SELECT id
                FROM probes
                WHERE n IS NOT DISTINCT FROM :n
                ORDER BY id;

                -- name: FindProbesMatching :many
                SELECT id
                FROM probes
                WHERE name ~ :pattern
                ORDER BY id;

                -- name: FindProbesMatchingAnyCase :many
                SELECT id
                FROM probes
                WHERE name ~* :pattern
                ORDER BY id;

                -- name: FindProbesNotMatching :many
                SELECT id
                FROM probes
                WHERE name !~ :pattern
                ORDER BY id;

                -- name: FindProbesNotMatchingAnyCase :many
                SELECT id
                FROM probes
                WHERE name !~* :pattern
                ORDER BY id;

                -- name: FindProbesByMetaKey :many
                SELECT id
                FROM probes
                WHERE meta ->> 'k' = :v
                ORDER BY id;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertProbe",
                Long.class,
                Integer.class,
                String.class,
                String.class
            );

            insertMethod.invoke(repository, 1L, 1, "Alpha", "{\"k\": \"one\"}");
            insertMethod.invoke(repository, 2L, 2, "beta", "{\"k\": \"two\"}");
            insertMethod.invoke(repository, 3L, null, null, null);

            Method distinct = repository.getClass().getMethod(
                "findProbesDistinctFromN",
                Integer.class
            );

            assertEquals(List.of(2L, 3L), distinct.invoke(repository, 1));
            assertEquals(List.of(1L, 2L), distinct.invoke(repository, new Object[] { null }));

            Method notDistinct = repository.getClass().getMethod(
                "findProbesNotDistinctFromN",
                Integer.class
            );

            assertEquals(List.of(1L), notDistinct.invoke(repository, 1));
            assertEquals(List.of(3L), notDistinct.invoke(repository, new Object[] { null }));

            assertEquals(
                List.of(1L),
                repository.getClass()
                    .getMethod("findProbesMatching", String.class)
                    .invoke(repository, "^Al")
            );

            assertEquals(
                List.of(1L),
                repository.getClass()
                    .getMethod("findProbesMatchingAnyCase", String.class)
                    .invoke(repository, "^al")
            );

            assertEquals(
                List.of(2L),
                repository.getClass()
                    .getMethod("findProbesNotMatching", String.class)
                    .invoke(repository, "^Al")
            );

            assertEquals(
                List.of(2L),
                repository.getClass()
                    .getMethod("findProbesNotMatchingAnyCase", String.class)
                    .invoke(repository, "^al")
            );

            assertEquals(
                List.of(2L),
                repository.getClass()
                    .getMethod("findProbesByMetaKey", String.class)
                    .invoke(repository, "two")
            );
        }
    }

    /**
     * Proves that {@code citext} and the network address types round trip
     * through generated code as their PostgreSQL text: one row is written with
     * a value of every scalar and array column and one with nulls, both are
     * read back as {@code String} and {@code List<String>} components, and the
     * parameters are typed by the database rather than as {@code varchar}. A
     * {@code citext} equality, a {@code LIKE} pattern, and an
     * {@code = ANY(citext[])} list therefore all match ignoring case, and an
     * {@code inet} ordering comparison runs, which a parameter bound as
     * {@code varchar} would be rejected for.
     */
    @Test
    void shouldRoundTripCitextAndNetworkValues() throws Exception {
        execute(NETWORK_SCHEMA);

        Path classesDirectory = generateAndCompile(
            NETWORK_SCHEMA,
            """
                -- name: InsertNetworkValue :exec
                INSERT INTO network_values
                    (id, handle, address, network, mac, mac8,
                     handles, addresses, networks, macs, mac8s)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11);

                -- name: GetNetworkValue :one
                SELECT id, handle, address, network, mac, mac8,
                       handles, addresses, networks, macs, mac8s
                FROM network_values
                WHERE id = $1;

                -- name: FindByHandle :optional
                SELECT id
                FROM network_values
                WHERE handle = $1;

                -- name: FindByHandlePattern :many
                SELECT id
                FROM network_values
                WHERE handle LIKE $1;

                -- name: FindByAnyHandle :many
                SELECT id
                FROM network_values
                WHERE handle = ANY($1);

                -- name: FindAboveAddress :many
                SELECT id
                FROM network_values
                WHERE address > $1;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertNetworkValue",
                Long.class,
                String.class,
                String.class,
                String.class,
                String.class,
                String.class,
                List.class,
                List.class,
                List.class,
                List.class,
                List.class
            );

            assertEquals(
                1,
                insertMethod.invoke(
                    repository,
                    1L,
                    "Alice",
                    "192.168.0.10/24",
                    "10.0.0.0/8",
                    "08:00:2b:01:02:03",
                    "08:00:2b:01:02:03:04:05",
                    Arrays.asList("Alpha", null),
                    List.of("10.0.0.1"),
                    List.of("172.16.0.0/12"),
                    List.of("08:00:2b:01:02:04"),
                    List.of("08:00:2b:01:02:03:04:06")
                )
            );

            assertEquals(
                1,
                insertMethod.invoke(
                    repository,
                    2L,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null
                )
            );

            Method getMethod = repository.getClass().getMethod("getNetworkValue", Long.class);

            Object result = getMethod.invoke(repository, 1L);

            assertEquals(
                List.of(
                    "id",
                    "handle",
                    "address",
                    "network",
                    "mac",
                    "mac8",
                    "handles",
                    "addresses",
                    "networks",
                    "macs",
                    "mac8s"
                ),
                recordComponentNames(result)
            );

            assertEquals(
                List.of(
                    Long.class,
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    String.class,
                    List.class,
                    List.class,
                    List.class,
                    List.class,
                    List.class
                ),
                recordComponentTypes(result)
            );

            assertEquals("Alice", component(result, "handle"));
            assertEquals("192.168.0.10/24", component(result, "address"));
            assertEquals("10.0.0.0/8", component(result, "network"));
            assertEquals("08:00:2b:01:02:03", component(result, "mac"));
            assertEquals("08:00:2b:01:02:03:04:05", component(result, "mac8"));
            assertEquals(Arrays.asList("Alpha", null), component(result, "handles"));
            assertEquals(List.of("10.0.0.1"), component(result, "addresses"));
            assertEquals(List.of("172.16.0.0/12"), component(result, "networks"));
            assertEquals(List.of("08:00:2b:01:02:04"), component(result, "macs"));
            assertEquals(List.of("08:00:2b:01:02:03:04:06"), component(result, "mac8s"));

            Object nullResult = getMethod.invoke(repository, 2L);

            assertEquals(2L, component(nullResult, "id"));
            assertNull(component(nullResult, "handle"));
            assertNull(component(nullResult, "address"));
            assertNull(component(nullResult, "network"));
            assertNull(component(nullResult, "mac"));
            assertNull(component(nullResult, "mac8"));
            assertNull(component(nullResult, "handles"));
            assertNull(component(nullResult, "addresses"));
            assertNull(component(nullResult, "networks"));
            assertNull(component(nullResult, "macs"));
            assertNull(component(nullResult, "mac8s"));

            Method findByHandle = repository.getClass().getMethod("findByHandle", String.class);

            assertEquals(
                1L,
                assertInstanceOf(
                    Optional.class,
                    findByHandle.invoke(repository, "ALICE")
                ).orElseThrow(),
                "a single primary-key column returns its value"
            );

            Method findByPattern = repository.getClass().getMethod(
                "findByHandlePattern",
                String.class
            );

            assertEquals(
                List.of(1L),
                findByPattern.invoke(repository, "ali%")
            );

            Method findByAnyHandle = repository.getClass().getMethod(
                "findByAnyHandle",
                List.class
            );

            assertEquals(
                List.of(1L),
                findByAnyHandle.invoke(repository, List.of("ALICE", "nobody"))
            );

            Method findAboveAddress = repository.getClass().getMethod(
                "findAboveAddress",
                String.class
            );

            assertEquals(
                List.of(1L),
                findAboveAddress.invoke(repository, "192.168.0.1/24")
            );

            assertEquals(
                List.of(),
                findAboveAddress.invoke(repository, "192.168.0.20/24")
            );
        }
    }

    /**
     * Proves that one parameter used as text and as a type PostgreSQL does not
     * convert text to, such as {@code jsonb} or {@code inet}, works in either
     * order, in a write and in a read, for a single value and for a list.
     */
    @Test
    void shouldBindOneValueAsTextAndAsAnotherType() throws Exception {
        String schema = """
            CREATE TABLE remarks (
                id        BIGINT PRIMARY KEY,
                note      TEXT NOT NULL,
                body      JSONB NOT NULL,
                address   INET,
                addresses INET[],
                texts     TEXT[]
            );
            """;

        execute(schema);

        Path classesDirectory = generateAndCompile(
            schema,
            """
                -- name: InsertNoteFirst :exec
                INSERT INTO remarks (id, note, body) VALUES (:id, :value, :value);

                -- name: InsertBodyFirst :exec
                INSERT INTO remarks (id, body, note) VALUES (:id, :value, :value);

                -- name: SetAddressesFirst :exec
                UPDATE remarks SET addresses = :values, texts = :values WHERE id = :id;

                -- name: SetTextsFirst :exec
                UPDATE remarks SET texts = :values, addresses = :values WHERE id = :id;

                -- name: GetTexts :one
                SELECT texts FROM remarks WHERE id = :id;

                -- name: FindNoteFirst :many
                SELECT id FROM remarks WHERE note = :value OR body = :value ORDER BY id;

                -- name: FindBodyFirst :many
                SELECT id FROM remarks WHERE body = :value OR note = :value ORDER BY id;

                -- name: ListNoteFirst :many
                SELECT id FROM remarks WHERE note = ANY(:values) OR address = ANY(:values) ORDER BY id;

                -- name: ListAddressFirst :many
                SELECT id FROM remarks WHERE address = ANY(:values) OR note = ANY(:values) ORDER BY id;

                -- name: ListCastAddressFirst :many
                SELECT id FROM remarks
                WHERE address = ANY(:values::inet[]) OR note = ANY(:values) ORDER BY id;

                -- name: ListCastLists :many
                SELECT id FROM remarks
                WHERE address = ANY(:values::inet[]) OR note = ANY(:values::text[]) ORDER BY id;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);
            Class<?> type = repository.getClass();
            String document = "{\"a\":1}";

            assertEquals(
                1,
                type.getMethod("insertNoteFirst", Long.class, String.class).invoke(repository, 1L, document)
            );
            assertEquals(
                1,
                type.getMethod("insertBodyFirst", Long.class, String.class).invoke(repository, 2L, document)
            );

            execute(
                "INSERT INTO remarks (id, note, body, address) VALUES (3, '10.0.0.1', '{\"a\": 1}', NULL), (4, 'x', '2', '10.0.0.1')"
            );

            for (String method : List.of("findNoteFirst", "findBodyFirst")) {
                assertEquals(
                    List.of(1L, 2L, 3L),
                    type.getMethod(method, String.class).invoke(repository, document),
                    method
                );
            }

            for (String method : List.of("listNoteFirst", "listAddressFirst", "listCastAddressFirst")) {
                assertEquals(
                    List.of(3L, 4L),
                    type.getMethod(method, List.class).invoke(repository, List.of("10.0.0.1")),
                    method
                );
            }

            assertEquals(
                List.of(4L),
                type.getMethod("listCastLists", List.class).invoke(repository, List.of("10.0.0.1")),
                "the first cast types the value, as in PostgreSQL, whose text of an inet is 10.0.0.1/32"
            );

            Map<String, String> storedTexts = Map.of(
                "setAddressesFirst",
                "10.0.0.1/32",
                "setTextsFirst",
                "10.0.0.1"
            );

            for (Map.Entry<String, String> stored : storedTexts.entrySet()) {
                assertEquals(
                    1,
                    type.getMethod(stored.getKey(), List.class, Long.class)
                        .invoke(repository, List.of("10.0.0.1"), 1L)
                );
                assertEquals(
                    List.of(stored.getValue()),
                    component(type.getMethod("getTexts", Long.class).invoke(repository, 1L), "texts"),
                    stored.getKey()
                );
            }
        }
    }

    /**
     * Proves that an {@code INTERVAL} round trips through generated code as the
     * exact {@code org.sqlcj.runtime.type.SqlInterval} value PostgreSQL
     * stores: a value holding months, days, and a time part, a negative value,
     * an array holding a null element, and a null scalar are all written and
     * read back unchanged, and a read filters on
     * {@code now() - :age::interval}.
     *
     * <p>One row is written on a caller-owned connection whose session
     * {@code IntervalStyle} is {@code sql_standard} and read back on the
     * default {@code postgres} style, because the generated binding writes an
     * explicit sign on every field, which every style reads alike.
     */
    @Test
    void shouldRoundTripIntervalValues() throws Exception {
        execute(INTERVAL_SCHEMA);

        Path classesDirectory = generateAndCompile(
            INTERVAL_SCHEMA,
            """
                -- name: InsertDurationValue :exec
                INSERT INTO duration_values (id, age, ages, created_at)
                VALUES ($1, $2, $3, $4);

                -- name: GetDurationValue :one
                SELECT id, age, ages, created_at
                FROM duration_values
                WHERE id = $1;

                -- name: FindRecentDurations :many
                SELECT id
                FROM duration_values
                WHERE created_at > now() - :age::interval
                ORDER BY id;
                """
        );

        SqlInterval mixed = new SqlInterval(14, -3, 3_723_000_004L);
        SqlInterval negative = new SqlInterval(-1, 2, -10_800_000_000L);

        OffsetDateTime recent = OffsetDateTime.now();
        OffsetDateTime old = recent.minusDays(10);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertDurationValue",
                Long.class,
                SqlInterval.class,
                List.class,
                OffsetDateTime.class
            );

            assertEquals(
                1,
                insertMethod.invoke(
                    repository,
                    1L,
                    mixed,
                    Arrays.asList(new SqlInterval(0, 0, 1_500_000L), null),
                    recent
                )
            );

            assertEquals(
                1,
                insertMethod.invoke(repository, 2L, null, null, old)
            );

            assertEquals(
                1,
                insertMethod.invoke(
                    repository,
                    3L,
                    negative,
                    List.of(new SqlInterval(-14, 0, 0)),
                    old
                )
            );

            try (Connection connection = dataSource.getConnection()) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET IntervalStyle = 'sql_standard'");
                }

                Object sqlStandardRepository = newRepository(
                    classLoader,
                    new JdbcQueryExecutor(connection)
                );

                assertEquals(
                    1,
                    insertMethod.invoke(sqlStandardRepository, 4L, mixed, null, recent)
                );
            }

            Method getMethod = repository.getClass().getMethod(
                "getDurationValue",
                Long.class
            );

            Object result = getMethod.invoke(repository, 1L);

            assertEquals(
                List.of("id", "age", "ages", "createdAt"),
                recordComponentNames(result)
            );

            assertEquals(
                List.of(Long.class, SqlInterval.class, List.class, OffsetDateTime.class),
                recordComponentTypes(result)
            );

            assertEquals(mixed, component(result, "age"));

            assertEquals(
                Arrays.asList(new SqlInterval(0, 0, 1_500_000L), null),
                component(result, "ages")
            );

            Object nullResult = getMethod.invoke(repository, 2L);

            assertNull(component(nullResult, "age"));
            assertNull(component(nullResult, "ages"));

            Object negativeResult = getMethod.invoke(repository, 3L);

            assertEquals(negative, component(negativeResult, "age"));

            assertEquals(
                List.of(new SqlInterval(-14, 0, 0)),
                component(negativeResult, "ages")
            );

            assertEquals(mixed, component(getMethod.invoke(repository, 4L), "age"));

            Method findRecent = repository.getClass().getMethod(
                "findRecentDurations",
                SqlInterval.class
            );

            assertEquals(
                List.of(1L, 4L),
                findRecent.invoke(repository, new SqlInterval(0, 1, 0))
            );

            assertEquals(
                List.of(1L, 2L, 3L, 4L),
                findRecent.invoke(repository, new SqlInterval(1, 0, 0))
            );
        }
    }

    /**
     * Proves that a column of a domain round trips through generated code as
     * the domain's base type does, over every base a domain may have: the
     * {@code email_address} domain over {@code citext} is declared in the form
     * {@code pg_dump} writes for an operator check, which sqlcj's parser
     * cannot read, and its column is compared case-insensitively by {@code =}
     * and by {@code = ANY}; a domain over an integer with a check, a domain
     * over an enum type, and a domain over {@code text[]} holding a null
     * element are written and read back as their base types.
     *
     * <p>PostgreSQL 16 defines no comparison for a domain over an enum type,
     * so the enum domain is only written and read, and the note of a column of
     * a {@code NOT NULL} domain reads as {@code null} through a left join,
     * because an unmatched row reads every component of its source as
     * {@code null}.
     */
    @Test
    void shouldRoundTripDomainValues() throws Exception {
        execute(DOMAIN_SCHEMA);

        Path classesDirectory = generateAndCompile(
            DOMAIN_SCHEMA,
            """
                -- name: InsertContact :exec
                INSERT INTO contacts (id, email, priority, setting, tags)
                VALUES ($1, $2, $3, $4, $5);

                -- name: InsertContactNote :exec
                INSERT INTO contact_notes (id, contact_id, note)
                VALUES ($1, $2, $3);

                -- name: GetContact :one
                SELECT id, email, priority, setting, tags
                FROM contacts
                WHERE id = $1;

                -- name: FindContactByEmail :optional
                SELECT id
                FROM contacts
                WHERE email = $1;

                -- name: FindContactsByAnyEmail :many
                SELECT id
                FROM contacts
                WHERE email = ANY($1);

                -- name: ListContactNotes :many
                SELECT c.id, n.note
                FROM contacts c
                LEFT JOIN contact_notes n ON n.contact_id = c.id
                ORDER BY c.id;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> stageSetting = Class.forName("generated.enums.StageSetting", true, classLoader);

            Object outdoor = stageSetting.getEnumConstants()[1];

            Object repository = newRepository(classLoader);

            Method insertMethod = repository.getClass().getMethod(
                "insertContact",
                Long.class,
                String.class,
                Integer.class,
                stageSetting,
                List.class
            );

            assertEquals(
                1,
                insertMethod.invoke(
                    repository,
                    1L,
                    "Alice@Example.com",
                    7,
                    outdoor,
                    Arrays.asList("alpha", null)
                )
            );

            assertEquals(
                1,
                insertMethod.invoke(repository, 2L, "bob@example.com", null, null, null)
            );

            Method insertNote = repository.getClass().getMethod(
                "insertContactNote",
                Long.class,
                Long.class,
                String.class
            );

            assertEquals(1, insertNote.invoke(repository, 10L, 1L, "first note"));

            Method getMethod = repository.getClass().getMethod("getContact", Long.class);

            Object result = getMethod.invoke(repository, 1L);

            assertEquals(
                List.of("id", "email", "priority", "setting", "tags"),
                recordComponentNames(result)
            );

            assertEquals(
                List.of(Long.class, String.class, Integer.class, stageSetting, List.class),
                recordComponentTypes(result)
            );

            assertEquals("Alice@Example.com", component(result, "email"));
            assertEquals(7, component(result, "priority"));
            assertEquals(outdoor, component(result, "setting"));
            assertEquals(Arrays.asList("alpha", null), component(result, "tags"));

            Object nullResult = getMethod.invoke(repository, 2L);

            assertEquals("bob@example.com", component(nullResult, "email"));
            assertNull(component(nullResult, "priority"));
            assertNull(component(nullResult, "setting"));
            assertNull(component(nullResult, "tags"));

            Method findByEmail = repository.getClass().getMethod("findContactByEmail", String.class);

            assertEquals(
                1L,
                assertInstanceOf(
                    Optional.class,
                    findByEmail.invoke(repository, "ALICE@EXAMPLE.COM")
                )
                    .orElseThrow(),
                "a single primary-key column returns its value"
            );

            Method findByAnyEmail = repository.getClass().getMethod(
                "findContactsByAnyEmail",
                List.class
            );

            assertEquals(
                List.of(1L),
                findByAnyEmail.invoke(repository, List.of("ALICE@EXAMPLE.COM", "nobody@x.com"))
            );

            Method listNotes = repository.getClass().getMethod("listContactNotes");

            List<?> rows = (List<?>) listNotes.invoke(repository);

            assertEquals(2, rows.size());

            assertEquals(1L, component(rows.get(0), "id"));
            assertEquals("first note", component(rows.get(0), "note"));

            assertEquals(2L, component(rows.get(1), "id"));
            assertNull(component(rows.get(1), "note"));
        }
    }

    /**
     * Proves that the schema constructs and query shapes of sqlc's
     * {@code booktest} fixture generate typed Java and run against PostgreSQL:
     * the enum type becomes a Java enum keeping its PostgreSQL labels, the full
     * row of the referencing table carries the enum, the
     * {@code TIMESTAMP WITH TIME ZONE}, and the {@code varchar[]} column as
     * typed components, the seven-column insert binds them in placeholder
     * order, and the update whose assignments use {@code $1}, {@code $2}, and
     * {@code $4} around the {@code $3} key exposes its parameters in
     * placeholder order while binding them in textual order.
     *
     * <p>A read of unqualified columns over {@code albums LEFT JOIN studios}
     * resolves each of them to its own table and takes one {@code List}
     * parameter for the {@code varchar[]} cast placeholder its {@code &&}
     * predicate compares with the array column, so an overlapping tag list
     * returns the album beside its studio name and a non-overlapping one
     * returns nothing.
     */
    @Test
    void shouldExecuteGeneratedCatalogQueriesOverBooktestSchemaConstructs() throws Exception {
        execute(CATALOG_SCHEMA);
        execute("INSERT INTO studios (studio_id, name) VALUES (1, 'Blue Note')");

        Path classesDirectory = generateAndCompile(CATALOG_SCHEMA, CATALOG_QUERIES);

        OffsetDateTime released = OffsetDateTime.of(
            1963,
            4,
            1,
            20,
            30,
            0,
            0,
            ZoneOffset.ofHours(-5)
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> albumKind = Class.forName("generated.enums.AlbumKind", true, classLoader);

            assertTrue(albumKind.isEnum());

            Object[] constants = albumKind.getEnumConstants();

            assertEquals(
                List.of("STUDIO", "LIVE"),
                Arrays.stream(constants).map(Object::toString).toList()
            );

            Method value = albumKind.getMethod("value");

            List<Object> labels = new ArrayList<>();

            for (Object constant : constants) {
                labels.add(value.invoke(constant));
            }

            assertEquals(enumLabels("album_kind"), labels);

            Object live = constants[1];

            Object repository = newRepository(classLoader);

            Method createMethod = repository.getClass().getMethod(
                "createAlbum",
                Integer.class,
                String.class,
                albumKind,
                String.class,
                Integer.class,
                OffsetDateTime.class,
                List.class
            );

            Object created = createMethod.invoke(
                repository,
                1,
                "BN-1001",
                live,
                "Night Sessions",
                1963,
                released,
                List.of("jazz", "live")
            );

            assertNotNull(created);

            assertEquals(
                List.of(
                    "albumId",
                    "studioId",
                    "catalogNo",
                    "kind",
                    "title",
                    "year",
                    "released",
                    "tags"
                ),
                recordComponentNames(created)
            );

            assertEquals(
                List.of(
                    Integer.class,
                    Integer.class,
                    String.class,
                    albumKind,
                    String.class,
                    Integer.class,
                    OffsetDateTime.class,
                    List.class
                ),
                recordComponentTypes(created)
            );

            Integer albumId = (Integer) component(created, "albumId");

            assertNotNull(albumId);
            assertEquals(1, component(created, "studioId"));
            assertEquals(live, component(created, "kind"));
            assertEquals(List.of("jazz", "live"), component(created, "tags"));

            assertTrue(released.isEqual((OffsetDateTime) component(created, "released")));

            Method getMethod = repository.getClass().getMethod("getAlbum", Integer.class);

            Object read = getMethod.invoke(repository, albumId);

            assertNotNull(read);
            assertEquals("BN-1001", component(read, "catalogNo"));
            assertEquals("Night Sessions", component(read, "title"));
            assertEquals(1963, component(read, "year"));
            assertEquals(live, component(read, "kind"));
            assertEquals(List.of("jazz", "live"), component(read, "tags"));

            assertTrue(released.isEqual((OffsetDateTime) component(read, "released")));

            Method updateMethod = repository.getClass().getMethod(
                "updateAlbum",
                String.class,
                List.class,
                Integer.class
            );

            assertEquals(
                1,
                updateMethod.invoke(
                    repository,
                    "Night Sessions, Complete",
                    List.of("jazz"),
                    albumId
                )
            );

            Object updated = getMethod.invoke(repository, albumId);

            assertEquals("Night Sessions, Complete", component(updated, "title"));
            assertEquals(List.of("jazz"), component(updated, "tags"));
            assertEquals("BN-1001", component(updated, "catalogNo"));

            Method updateCatalogNoMethod = repository.getClass().getMethod(
                "updateAlbumCatalogNo",
                String.class,
                List.class,
                Integer.class,
                String.class
            );

            assertEquals(
                List.of(String.class, List.class, Integer.class, String.class),
                List.of(updateCatalogNoMethod.getParameterTypes())
            );

            assertEquals(
                1,
                updateCatalogNoMethod.invoke(
                    repository,
                    "Night Sessions, Vol. 2",
                    List.of("jazz", "reissue"),
                    albumId,
                    "BN-1002"
                )
            );

            Object reissued = getMethod.invoke(repository, albumId);

            assertEquals("Night Sessions, Vol. 2", component(reissued, "title"));
            assertEquals(List.of("jazz", "reissue"), component(reissued, "tags"));
            assertEquals("BN-1002", component(reissued, "catalogNo"));
            assertEquals(live, component(reissued, "kind"));

            Method listByTagsMethod = repository.getClass().getMethod(
                "listAlbumsByTags",
                List.class
            );

            assertEquals(
                List.of(List.class),
                List.of(listByTagsMethod.getParameterTypes())
            );

            List<?> overlapping = (List<?>) listByTagsMethod.invoke(
                repository,
                List.of("reissue", "classical")
            );

            assertEquals(1, overlapping.size());

            Object tagged = overlapping.get(0);

            assertEquals(
                List.of("albumId", "title", "name", "catalogNo", "tags"),
                recordComponentNames(tagged)
            );

            assertEquals(
                List.of(
                    Integer.class,
                    String.class,
                    String.class,
                    String.class,
                    List.class
                ),
                recordComponentTypes(tagged)
            );

            assertEquals(albumId, component(tagged, "albumId"));
            assertEquals("Night Sessions, Vol. 2", component(tagged, "title"));
            assertEquals("Blue Note", component(tagged, "name"));
            assertEquals("BN-1002", component(tagged, "catalogNo"));
            assertEquals(List.of("jazz", "reissue"), component(tagged, "tags"));

            assertEquals(
                List.of(),
                listByTagsMethod.invoke(repository, List.of("classical"))
            );
        }
    }

    /**
     * Proves that a snapshot carrying table-level foreign key and check
     * constraints, column defaults, and named constraints is valid PostgreSQL
     * DDL, compiles through the pipeline, and reads back the values the
     * database defaults produced.
     */
    @Test
    void shouldExecuteGeneratedQueryForSnapshotWithIgnoredTableConstraints() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: GetCustomerOrder :one
                SELECT id, customer_id, quantity, status
                FROM customer_orders
                WHERE id = $1;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice')");
        execute("INSERT INTO customer_orders (id, customer_id) VALUES (10, 1)");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method method = repository.getClass().getMethod("getCustomerOrder", Long.class);

            Object result = method.invoke(repository, 10L);

            assertNotNull(result);

            assertEquals(
                List.of("id", "customerId", "quantity", "status"),
                recordComponentNames(result)
            );

            assertEquals(10L, component(result, "id"));
            assertEquals(1L, component(result, "customerId"));
            assertEquals(1, component(result, "quantity"));
            assertEquals("new", component(result, "status"));
        }
    }

    /**
     * Covers a left join end to end: the read is generated, compiled, and
     * executed against PostgreSQL, so a matched row carries the joined values
     * while an unmatched row reads every component of the left-joined source as
     * {@code null}, including its {@code NOT NULL} columns.
     */
    @Test
    void shouldExecuteGeneratedLeftJoinAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: ListCustomerOrders :many
                SELECT c.id, c.name, o.id AS order_id, o.quantity
                FROM customers c
                LEFT JOIN customer_orders o ON o.customer_id = c.id
                ORDER BY c.id;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice'), (2, 'Bob')");
        execute("INSERT INTO customer_orders (id, customer_id, quantity) VALUES (10, 1, 3)");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method method = repository.getClass().getMethod("listCustomerOrders");

            Object result = method.invoke(repository);

            assertInstanceOf(List.class, result);

            List<?> rows = (List<?>) result;

            assertEquals(2, rows.size());

            assertEquals(
                List.of("id", "name", "orderId", "quantity"),
                recordComponentNames(rows.get(0))
            );

            assertEquals(1L, component(rows.get(0), "id"));
            assertEquals("Alice", component(rows.get(0), "name"));
            assertEquals(10L, component(rows.get(0), "orderId"));
            assertEquals(3, component(rows.get(0), "quantity"));

            assertEquals(2L, component(rows.get(1), "id"));
            assertEquals("Bob", component(rows.get(1), "name"));
            assertNull(component(rows.get(1), "orderId"));
            assertNull(component(rows.get(1), "quantity"));
        }
    }

    /**
     * Covers a filtered left join end to end: its {@code ON} condition carries
     * a placeholder of its own beside a {@code WHERE} placeholder of another
     * Java type, and PostgreSQL reads the joined components as {@code null}
     * both for a customer whose only order the condition filters out and for a
     * customer with no order at all.
     */
    @Test
    void shouldExecuteGeneratedFilteredLeftJoinAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: ListCustomerOrdersByStatus :many
                SELECT c.id, c.name, o.id AS order_id, o.quantity
                FROM customers c
                LEFT JOIN customer_orders o ON o.customer_id = c.id AND o.status = :status
                WHERE c.id >= :minId
                ORDER BY c.id;
                """
        );

        execute(
            "INSERT INTO customers (id, name) VALUES (1, 'Alice'), (2, 'Bob'), (3, 'Carol')"
        );

        execute(
            """
                INSERT INTO customer_orders (id, customer_id, quantity, status)
                VALUES (10, 1, 3, 'shipped'), (20, 2, 1, 'cancelled')
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method method = repository.getClass().getMethod(
                "listCustomerOrdersByStatus",
                String.class,
                Long.class
            );

            Object result = method.invoke(repository, "shipped", 1L);

            assertInstanceOf(List.class, result);

            List<?> rows = (List<?>) result;

            assertEquals(3, rows.size());

            assertEquals(
                List.of("id", "name", "orderId", "quantity"),
                recordComponentNames(rows.get(0))
            );

            assertEquals(1L, component(rows.get(0), "id"));
            assertEquals("Alice", component(rows.get(0), "name"));
            assertEquals(10L, component(rows.get(0), "orderId"));
            assertEquals(3, component(rows.get(0), "quantity"));

            assertEquals(2L, component(rows.get(1), "id"));
            assertEquals("Bob", component(rows.get(1), "name"));
            assertNull(component(rows.get(1), "orderId"));
            assertNull(component(rows.get(1), "quantity"));

            assertEquals(3L, component(rows.get(2), "id"));
            assertEquals("Carol", component(rows.get(2), "name"));
            assertNull(component(rows.get(2), "orderId"));
            assertNull(component(rows.get(2), "quantity"));
        }
    }

    /**
     * Covers the outer, cross, and comma joins end to end against PostgreSQL: a
     * right join reads a {@code null} role for a team without memberships, a
     * full join reads an absent row on each side through its embedded row
     * components, a cross join returns every team and role pair, and a
     * comma-separated list followed by a join runs with that join's condition
     * scoped to its own group.
     */
    @Test
    void shouldExecuteGeneratedOuterCrossAndCommaJoinsAgainstPostgres() throws Exception {
        execute(MEMBERSHIP_SCHEMA);

        Path classesDirectory = generateAndCompile(MEMBERSHIP_SCHEMA, """
            -- name: ListTeamRoles :many
            SELECT t.name, m.role
            FROM memberships m
            RIGHT JOIN teams t ON m.team_id = t.id
            ORDER BY t.id;

            -- name: ListTeamsAndMemberships :many
            SELECT t.*, m.*
            FROM teams t
            FULL JOIN memberships m ON m.team_id = t.id
            ORDER BY t.id, m.role;

            -- name: ListTeamRolePairs :many
            SELECT t.name, m.role
            FROM teams t
            CROSS JOIN memberships m
            ORDER BY t.id, m.role;

            -- name: ListOwnedTeamRoles :many
            SELECT t.name, m.role
            FROM teams t, memberships m
            JOIN teams owner ON owner.id = m.team_id
            WHERE m.team_id = t.id
              AND m.role = :role
            ORDER BY t.id;
            """);

        execute("INSERT INTO teams (id, name) VALUES (1, 'Platform'), (2, 'Billing')");

        execute("INSERT INTO memberships (team_id, role) VALUES (1, 'owner'), (3, 'ghost')");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> teamRoles = (List<?>) repository.getClass()
                .getMethod("listTeamRoles")
                .invoke(repository);

            assertEquals(2, teamRoles.size());

            assertEquals(List.of("name", "role"), recordComponentNames(teamRoles.get(0)));

            assertEquals(List.of("Platform", "Billing"), components(teamRoles, "name"));

            assertEquals(
                Arrays.asList("owner", null),
                components(teamRoles, "role"),
                "the right join reads no role for a team without memberships"
            );

            List<?> teamsAndMemberships = (List<?>) repository.getClass()
                .getMethod("listTeamsAndMemberships")
                .invoke(repository);

            assertEquals(3, teamsAndMemberships.size());

            assertEquals(List.of("t", "m"), recordComponentNames(teamsAndMemberships.get(0)));

            Object matchedTeam = component(teamsAndMemberships.get(0), "t");

            assertEquals("TeamsRow", matchedTeam.getClass().getSimpleName());
            assertEquals("Platform", component(matchedTeam, "name"));

            assertEquals(
                "owner",
                component(component(teamsAndMemberships.get(0), "m"), "role")
            );

            assertEquals(
                "Billing",
                component(component(teamsAndMemberships.get(1), "t"), "name")
            );

            assertNull(
                component(teamsAndMemberships.get(1), "m"),
                "the full join reads no membership row for a team without memberships"
            );

            assertNull(
                component(teamsAndMemberships.get(2), "t"),
                "the full join reads no team row for a membership without a team"
            );

            assertEquals(
                "ghost",
                component(component(teamsAndMemberships.get(2), "m"), "role")
            );

            List<?> pairs = (List<?>) repository.getClass()
                .getMethod("listTeamRolePairs")
                .invoke(repository);

            assertEquals(
                List.of("Platform", "Platform", "Billing", "Billing"),
                components(pairs, "name"),
                "the cross join pairs each team with each membership"
            );

            assertEquals(
                List.of("ghost", "owner", "ghost", "owner"),
                components(pairs, "role")
            );

            Method listOwnedTeamRoles = repository.getClass().getMethod(
                "listOwnedTeamRoles",
                String.class
            );

            List<?> owned = (List<?>) listOwnedTeamRoles.invoke(repository, "owner");

            assertEquals(List.of("Platform"), components(owned, "name"));

            assertEquals(List.of("owner"), components(owned, "role"));

            assertEquals(
                List.of(),
                listOwnedTeamRoles.invoke(repository, "ghost"),
                "the membership without a team joins no owner"
            );
        }
    }

    /**
     * Covers the {@code USING} join's merged columns end to end against
     * PostgreSQL: a bare {@code *} reads the merged column first and then the
     * columns each source still exposes, in PostgreSQL's own order and with
     * the merged column's wider type, and a {@code FULL JOIN ... USING} reads
     * the merged column of an unmatched row on each side as the value the
     * present side holds, through a listed column list and through a bare
     * {@code *} alike.
     */
    @Test
    void shouldExecuteGeneratedMergedJoinColumnsAgainstPostgres() throws Exception {
        execute(MERGED_JOIN_SCHEMA);

        Path classesDirectory = generateAndCompile(MERGED_JOIN_SCHEMA, """
            -- name: ListTeamMemberships :many
            SELECT *
            FROM teams t
            JOIN memberships m USING (team_id)
            ORDER BY team_id;

            -- name: ListEveryTeamMembership :many
            SELECT team_id, t.name, m.role
            FROM teams t
            FULL JOIN memberships m USING (team_id)
            ORDER BY team_id;

            -- name: ListEveryTeamMembershipRow :many
            SELECT *
            FROM teams t
            FULL JOIN memberships m USING (team_id)
            ORDER BY team_id;
            """);

        execute("INSERT INTO teams (team_id, name) VALUES (1, 'Platform'), (2, 'Billing')");

        execute("INSERT INTO memberships (team_id, role) VALUES (1, 'owner'), (3, 'ghost')");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> memberships = (List<?>) repository.getClass()
                .getMethod("listTeamMemberships")
                .invoke(repository);

            assertEquals(1, memberships.size());

            assertEquals(
                List.of("teamId", "name", "role"),
                recordComponentNames(memberships.get(0)),
                "the wildcard reads the merged column before the columns of each source"
            );

            assertEquals(1L, component(memberships.get(0), "teamId"));
            assertEquals("Platform", component(memberships.get(0), "name"));
            assertEquals("owner", component(memberships.get(0), "role"));

            List<?> everyMembership = (List<?>) repository.getClass()
                .getMethod("listEveryTeamMembership")
                .invoke(repository);

            assertEquals(List.of(1L, 2L, 3L), components(everyMembership, "teamId"));

            assertEquals(
                Arrays.asList("Platform", "Billing", null),
                components(everyMembership, "name"),
                "the full join reads no team name for a membership without a team"
            );

            assertEquals(
                Arrays.asList("owner", null, "ghost"),
                components(everyMembership, "role"),
                "the full join reads no role for a team without memberships"
            );

            List<?> everyMembershipRow = (List<?>) repository.getClass()
                .getMethod("listEveryTeamMembershipRow")
                .invoke(repository);

            assertEquals(
                List.of("teamId", "name", "role"),
                recordComponentNames(everyMembershipRow.get(0)),
                "the wildcard reads the merged column of the full join once"
            );

            assertEquals(List.of(1L, 2L, 3L), components(everyMembershipRow, "teamId"));

            assertEquals(
                Arrays.asList("Platform", "Billing", null),
                components(everyMembershipRow, "name")
            );

            assertEquals(
                Arrays.asList("owner", null, "ghost"),
                components(everyMembershipRow, "role")
            );
        }
    }

    /**
     * Covers the {@code LATERAL} joins end to end against PostgreSQL: the body
     * of an inner and of a left one reads the team its own group states, types
     * its own placeholder, and returns at most one row per team, so a team no
     * row of the body matches is absent from the inner join and reads
     * {@code null} columns in the left one.
     */
    @Test
    void shouldExecuteGeneratedLateralJoinsAgainstPostgres() throws Exception {
        execute(MEMBERSHIP_SCHEMA);

        Path classesDirectory = generateAndCompile(MEMBERSHIP_SCHEMA, """
            -- name: ListTeamTopRoles :many
            SELECT t.name, pick.role
            FROM teams t
            JOIN LATERAL (SELECT m.role
                          FROM memberships m
                          WHERE m.team_id = t.id
                            AND m.role <> :excluded
                          ORDER BY m.role
                          LIMIT 1) pick ON TRUE
            ORDER BY t.id;

            -- name: ListTeamOptionalRoles :many
            SELECT t.name, pick.role
            FROM teams t
            LEFT JOIN LATERAL (SELECT m.role
                               FROM memberships m
                               WHERE m.team_id = t.id
                                 AND m.role <> :excluded
                               ORDER BY m.role
                               LIMIT 1) pick ON TRUE
            ORDER BY t.id;
            """);

        execute("INSERT INTO teams (id, name) VALUES (1, 'Platform'), (2, 'Billing')");

        execute(
            "INSERT INTO memberships (team_id, role)"
                + " VALUES (1, 'owner'), (1, 'viewer'), (3, 'ghost')"
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> topRoles = (List<?>) repository.getClass()
                .getMethod("listTeamTopRoles", String.class)
                .invoke(repository, "viewer");

            assertEquals(
                List.of("Platform"),
                components(topRoles, "name"),
                "the inner LATERAL join returns no row for a team its body does not match"
            );

            assertEquals(
                List.of("owner"),
                components(topRoles, "role"),
                "the LATERAL body reads the memberships of the team it is correlated to"
            );

            List<?> optionalRoles = (List<?>) repository.getClass()
                .getMethod("listTeamOptionalRoles", String.class)
                .invoke(repository, "viewer");

            assertEquals(List.of("Platform", "Billing"), components(optionalRoles, "name"));

            assertEquals(
                Arrays.asList("owner", null),
                components(optionalRoles, "role"),
                "the left LATERAL join reads no role for a team its body does not match"
            );
        }
    }

    /**
     * Covers derived sources end to end: a report over a left-joined common
     * table expression and a read over a subquery source are generated,
     * compiled, and executed against PostgreSQL, so the columns their bodies
     * state are read through the generated result records, and an unmatched
     * row reads the common table expression's column as {@code null}.
     */
    @Test
    void shouldExecuteGeneratedDerivedSourcesAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: ListCustomerOrderTotals :many
                WITH totals AS (SELECT customer_id, SUM(quantity)::int AS ordered
                                FROM customer_orders
                                WHERE quantity >= :minQuantity
                                GROUP BY customer_id)
                SELECT c.name, totals.ordered
                FROM customers c
                LEFT JOIN totals ON totals.customer_id = c.id
                ORDER BY c.name;

                -- name: ListRecentCustomerOrders :many
                SELECT recent.id, recent.quantity
                FROM (SELECT id, quantity
                      FROM customer_orders
                      WHERE customer_id = :customerId
                      ORDER BY id DESC
                      LIMIT :pageSize) recent
                ORDER BY recent.id;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice'), (2, 'Bob')");

        execute(
            """
                INSERT INTO customer_orders (id, customer_id, quantity)
                VALUES (10, 1, 3), (20, 1, 4), (30, 1, 1)
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method totals = repository.getClass().getMethod(
                "listCustomerOrderTotals",
                Integer.class
            );

            List<?> reports = (List<?>) totals.invoke(repository, 2);

            assertEquals(2, reports.size());

            assertEquals(
                List.of("name", "ordered"),
                recordComponentNames(reports.get(0))
            );

            assertEquals("Alice", component(reports.get(0), "name"));
            assertEquals(7, component(reports.get(0), "ordered"));

            assertEquals("Bob", component(reports.get(1), "name"));
            assertNull(component(reports.get(1), "ordered"));

            Method recent = repository.getClass().getMethod(
                "listRecentCustomerOrders",
                Long.class,
                Integer.class
            );

            List<?> orders = (List<?>) recent.invoke(repository, 1L, 2);

            assertEquals(2, orders.size());

            assertEquals(
                List.of("id", "quantity"),
                recordComponentNames(orders.get(0))
            );

            assertEquals(20L, component(orders.get(0), "id"));
            assertEquals(4, component(orders.get(0), "quantity"));

            assertEquals(30L, component(orders.get(1), "id"));
            assertEquals(1, component(orders.get(1), "quantity"));
        }
    }

    /**
     * Covers a column list on a {@code WITH} name end to end: a list that
     * renames the grouped column and names an unaliased {@code count(*)} is
     * read through the renamed name where the clause is joined to a table, and
     * a list shorter than its body renames the leading column alone while the
     * column past it keeps the name its body states, both generated, compiled,
     * and executed against PostgreSQL.
     */
    @Test
    void shouldExecuteGeneratedWithColumnListsAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: ListCustomerOrderCounts :many
                WITH counts (buyer_id, placed) AS (SELECT customer_id, count(*)
                                                   FROM customer_orders
                                                   GROUP BY customer_id)
                SELECT c.name, counts.placed
                FROM customers c
                JOIN counts ON counts.buyer_id = c.id
                ORDER BY c.name;

                -- name: ListCustomerOrderQuantities :many
                WITH recent (order_id) AS (SELECT id, quantity
                                           FROM customer_orders
                                           WHERE customer_id = :customerId)
                SELECT recent.order_id, recent.quantity
                FROM recent
                ORDER BY recent.order_id;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice'), (2, 'Bob')");

        execute(
            """
                INSERT INTO customer_orders (id, customer_id, quantity)
                VALUES (10, 1, 3), (20, 1, 4), (30, 2, 1)
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method counts = repository.getClass().getMethod("listCustomerOrderCounts");

            List<?> reports = (List<?>) counts.invoke(repository);

            assertEquals(2, reports.size());

            assertEquals(
                List.of("name", "placed"),
                recordComponentNames(reports.get(0))
            );

            assertEquals("Alice", component(reports.get(0), "name"));
            assertEquals(2L, component(reports.get(0), "placed"));

            assertEquals("Bob", component(reports.get(1), "name"));
            assertEquals(1L, component(reports.get(1), "placed"));

            Method quantities = repository.getClass().getMethod(
                "listCustomerOrderQuantities",
                Long.class
            );

            List<?> orders = (List<?>) quantities.invoke(repository, 1L);

            assertEquals(2, orders.size());

            assertEquals(
                List.of("orderId", "quantity"),
                recordComponentNames(orders.get(0))
            );

            assertEquals(10L, component(orders.get(0), "orderId"));
            assertEquals(3, component(orders.get(0), "quantity"));

            assertEquals(20L, component(orders.get(1), "orderId"));
            assertEquals(4, component(orders.get(1), "quantity"));
        }
    }

    /**
     * Covers the set operators end to end: a {@code UNION} of two text columns
     * returns each distinct value once, a {@code UNION ALL} returns one row per
     * selected value, an {@code INTERSECT} returns the values both branches
     * select, an {@code EXCEPT} the values its left branch alone selects, and a
     * trailing {@code LIMIT} pages the whole result rather than one branch,
     * which is how PostgreSQL applies the clause the parser reports on the last
     * branch.
     */
    @Test
    void shouldExecuteGeneratedSetOperationsAgainstPostgres() throws Exception {
        execute(READING_SCHEMA);

        Path classesDirectory = generateAndCompile(
            READING_SCHEMA,
            """
                -- name: ListLabels :many
                SELECT label AS value
                FROM readings
                WHERE id <= $1
                UNION
                SELECT note
                FROM readings
                ORDER BY value;

                -- name: ListEveryLabel :many
                SELECT label AS value
                FROM readings
                UNION ALL
                SELECT note
                FROM readings
                ORDER BY value;

                -- name: ListSharedLabels :many
                SELECT label AS value
                FROM readings
                INTERSECT
                SELECT note
                FROM readings;

                -- name: ListUnsharedLabels :many
                SELECT label AS value
                FROM readings
                EXCEPT
                SELECT note
                FROM readings;

                -- name: ListFirstLabel :many
                SELECT label AS value
                FROM readings
                UNION ALL
                SELECT note
                FROM readings
                LIMIT $1;
                """
        );

        execute(
            """
                INSERT INTO readings (id, label, note)
                VALUES (1, 'alpha', 'beta'), (2, 'beta', 'beta')
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> labels = (List<?>) repository.getClass()
                .getMethod("listLabels", Long.class)
                .invoke(repository, 1L);

            assertEquals(List.of("value"), recordComponentNames(labels.get(0)));

            assertEquals(List.of("alpha", "beta"), values(labels));

            assertEquals(
                List.of("alpha", "beta", "beta", "beta"),
                values(
                    (List<?>) repository.getClass()
                        .getMethod("listEveryLabel")
                        .invoke(repository)
                ),
                "UNION ALL returns one row per selected value"
            );

            assertEquals(
                List.of("beta"),
                values(
                    (List<?>) repository.getClass()
                        .getMethod("listSharedLabels")
                        .invoke(repository)
                ),
                "INTERSECT returns the values both branches select"
            );

            assertEquals(
                List.of("alpha"),
                values(
                    (List<?>) repository.getClass()
                        .getMethod("listUnsharedLabels")
                        .invoke(repository)
                ),
                "EXCEPT returns the values its left branch alone selects"
            );

            assertEquals(
                1,
                ((List<?>) repository.getClass()
                    .getMethod("listFirstLabel", Integer.class)
                    .invoke(repository, 1)).size(),
                "a trailing LIMIT pages the whole result"
            );
        }
    }

    /**
     * Covers a set operation in each nested location end to end: a
     * {@code UNION} as a {@code WITH} body returns each distinct value once
     * under the leftmost branch's name, a {@code UNION ALL} as a subquery
     * source is filtered through a placeholder typed from the column its
     * branches resolve to, and a {@code UNION} inside an {@code IN} predicate
     * selects the rows either branch returns.
     */
    @Test
    void shouldExecuteGeneratedNestedSetOperationsAgainstPostgres() throws Exception {
        execute(READING_SCHEMA);

        Path classesDirectory = generateAndCompile(
            READING_SCHEMA,
            """
                -- name: ListCombinedLabels :many
                WITH combined AS (SELECT label AS value
                                  FROM readings
                                  UNION
                                  SELECT note
                                  FROM readings)
                SELECT value
                FROM combined
                ORDER BY value;

                -- name: ListLargeValues :many
                SELECT s.value
                FROM (SELECT counted AS value
                      FROM readings
                      UNION ALL
                      SELECT total
                      FROM readings) s
                WHERE s.value >= $1
                ORDER BY s.value;

                -- name: ListMatchingIds :many
                SELECT id
                FROM readings
                WHERE id IN (SELECT id FROM readings WHERE label = $1
                             UNION
                             SELECT id FROM readings WHERE note = $2)
                ORDER BY id;
                """
        );

        execute(
            """
                INSERT INTO readings (id, counted, total, label, note)
                VALUES (1, 10, 100, 'alpha', 'beta'), (2, 20, 200, 'beta', 'gamma')
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> labels = (List<?>) repository.getClass()
                .getMethod("listCombinedLabels")
                .invoke(repository);

            assertEquals(List.of("value"), recordComponentNames(labels.get(0)));

            assertEquals(
                List.of("alpha", "beta", "gamma"),
                values(labels),
                "a UNION WITH body returns each distinct value once"
            );

            assertEquals(
                List.of(20L, 100L, 200L),
                values(
                    (List<?>) repository.getClass()
                        .getMethod("listLargeValues", Long.class)
                        .invoke(repository, 20L)
                ),
                "a UNION ALL subquery source is filtered through its resolved column"
            );

            List<?> matching = (List<?>) repository.getClass()
                .getMethod("listMatchingIds", String.class, String.class)
                .invoke(repository, "beta", "beta");

            assertEquals(2, matching.size());

            assertEquals(1L, matching.get(0));
            assertEquals(
                2L,
                matching.get(1),
                "a UNION in an IN predicate selects the rows either branch returns"
            );
        }
    }

    /**
     * Covers the set operation type rules against PostgreSQL itself: each
     * widening rule and both branch orders of the character types are
     * generated, compiled, and executed, and the Java type of the generated
     * component is the Java type of the column type PostgreSQL 16 reports for
     * the same query through {@link java.sql.ResultSetMetaData}.
     */
    @Test
    void shouldResolveSetOperationColumnTypesAsPostgresDoes() throws Exception {
        execute(READING_SCHEMA);

        StringBuilder queries = new StringBuilder();

        for (SetOperationTypeRule rule : SET_OPERATION_TYPE_RULES) {
            queries.append("-- name: List%s :many%n%s;%n%n".formatted(rule.name(), rule.sql()));
        }

        Path classesDirectory = generateAndCompile(READING_SCHEMA, queries.toString());

        execute(
            """
                INSERT INTO readings (id, tiny, counted, total, amount, ratio, average,
                                      label, note, taken_on, taken_at, recorded_at)
                VALUES (1, 1, 2, 3, 4.50, 5.5, 6.5,
                        'label', 'note', '2026-01-01', '2026-01-01 10:00:00',
                        '2026-01-01 10:00:00+00')
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            for (SetOperationTypeRule rule : SET_OPERATION_TYPE_RULES) {
                List<?> rows = (List<?>) repository.getClass()
                    .getMethod("list" + rule.name())
                    .invoke(repository);

                assertEquals(2, rows.size(), rule.name());

                assertEquals(List.of("value"), recordComponentNames(rows.get(0)), rule.name());

                assertEquals(
                    List.of(rule.javaType()),
                    recordComponentTypes(rows.get(0)),
                    rule.name()
                );

                assertEquals(
                    rule.postgresType(),
                    columnTypeName(rule.sql()),
                    rule.name()
                );
            }
        }
    }

    /** The values of the one component of a set operation's result rows. */
    private List<Object> values(List<?> rows) throws Exception {
        List<Object> values = new ArrayList<>();

        for (Object row : rows) {
            values.add(component(row, "value"));
        }

        return values;
    }

    /** The type name PostgreSQL reports for the one column of a query. */
    private String columnTypeName(String sql) throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery(sql)
        ) {
            return resultSet.getMetaData().getColumnTypeName(1);
        }
    }

    /**
     * Covers recursive {@code WITH} clauses end to end: a clause that walks a
     * self-referencing table from the root row its parameter names down its
     * children, and one whose first term selects its seed row without reading a
     * table and whose column list names that unaliased cast, both generated,
     * compiled, and executed against PostgreSQL.
     *
     * <p>PostgreSQL itself requires the first term to state each column's type,
     * which is why a recursive term of a wider type is rejected rather than
     * widened, so the same query is run directly against the server.
     */
    @Test
    void shouldExecuteGeneratedRecursiveCtesAgainstPostgres() throws Exception {
        execute(CATEGORY_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CATEGORY_SCHEMA,
            """
                -- name: ListCategoryTree :many
                WITH RECURSIVE tree AS (SELECT id, parent_id, name
                                        FROM categories
                                        WHERE id = :rootId
                                        UNION ALL
                                        SELECT c.id, c.parent_id, c.name
                                        FROM categories c
                                                 JOIN tree t ON c.parent_id = t.id)
                SELECT id, name
                FROM tree
                ORDER BY id;

                -- name: ListDepths :many
                WITH RECURSIVE depths (depth) AS (SELECT CAST(1 AS integer)
                                                  UNION ALL
                                                  SELECT CAST(depth + 1 AS integer)
                                                  FROM depths
                                                  WHERE depth < 3)
                SELECT depth
                FROM depths;
                """
        );

        execute(
            """
                INSERT INTO categories (id, parent_id, name)
                VALUES (1, NULL, 'root'), (2, 1, 'child'), (3, 2, 'leaf'), (4, NULL, 'other')
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> tree = (List<?>) repository.getClass()
                .getMethod("listCategoryTree", Long.class)
                .invoke(repository, 1L);

            assertEquals(List.of("id", "name"), recordComponentNames(tree.get(0)));

            assertEquals(
                List.of("root", "child", "leaf"),
                components(tree, "name"),
                "the recursive term walks the children of the root row alone"
            );

            assertEquals(List.of(1L, 2L, 3L), components(tree, "id"));

            assertEquals(
                List.of(1, 2, 3),
                components(
                    (List<?>) repository.getClass().getMethod("listDepths").invoke(repository),
                    "depth"
                ),
                "a first term without FROM seeds the series"
            );
        }

        SQLException widened = assertThrows(
            SQLException.class,
            () -> execute(
                """
                    WITH RECURSIVE counted AS (SELECT CAST(1 AS integer) AS n
                                               UNION ALL
                                               SELECT CAST(n + 1 AS bigint)
                                               FROM counted
                                               WHERE n < 3)
                    SELECT n
                    FROM counted
                    """
            )
        );

        assertTrue(
            widened.getMessage().contains("in non-recursive term but type bigint overall"),
            widened.getMessage()
        );
    }

    /**
     * Covers against PostgreSQL the form sqlcj's {@code void}-call rejection
     * names: the {@code ::text} read, which takes the advisory lock and reads
     * PostgreSQL's text of {@code void}, the empty string.
     */
    @Test
    void shouldExecuteTheGeneratedFormTheVoidCallRejectionNamesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(
            """
                -- name: LockKey :one
                SELECT pg_advisory_xact_lock(:key::bigint)::text AS locked;
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object locked = repository.getClass()
                .getMethod("lockKey", Long.class)
                .invoke(repository, 42L);

            assertEquals(
                "",
                component(locked, "locked"),
                "PostgreSQL reads the void result of the taken lock as the empty text"
            );
        }
    }

    /**
     * Covers against PostgreSQL the column a wildcard's table gains after
     * generation: the probe reads the row of the joined table through the
     * wildcard and the email of the other source after it, and still reads
     * that email once {@code orders} holds one more column than the analyzed
     * schema states.
     */
    @Test
    void shouldReadTheWildcardColumnsAfterTheDatabaseGainsAColumn() throws Exception {
        execute(PROBE_SCHEMA);

        Path classesDirectory = generateAndCompile(PROBE_SCHEMA, """
            -- name: ListOrderCustomerEmails :many
            SELECT o.*, c.email
            FROM orders o
            JOIN customers c ON c.id = o.customer_id
            ORDER BY o.id;
            """);

        execute("INSERT INTO customers (id, email) VALUES (1, 'alice@example.test')");

        execute("INSERT INTO orders (id, customer_id, total) VALUES (10, 1, 20.50)");

        execute("ALTER TABLE orders ADD COLUMN note text NOT NULL DEFAULT 'internal note'");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> rows = (List<?>) repository.getClass()
                .getMethod("listOrderCustomerEmails")
                .invoke(repository);

            assertEquals(1, rows.size());

            assertEquals(
                "alice@example.test",
                component(rows.get(0), "email"),
                "the email is read after the columns the wildcard was analyzed as"
            );

            Object order = component(rows.get(0), "o");

            assertEquals(10L, component(order, "id"));
            assertEquals(1L, component(order, "customerId"));
            assertEquals(new BigDecimal("20.50"), component(order, "total"));
        }
    }

    /**
     * Covers against PostgreSQL a table whose database copy holds one column
     * the analyzed schema does not state, written between two it does: both
     * {@code SELECT *} and {@code RETURNING *} read the analyzed columns
     * rather than the values the unmodeled column shifted.
     */
    @Test
    void shouldReadTheWildcardColumnsOfATableWithAnUnmodeledColumn() throws Exception {
        Path classesDirectory = generateAndCompile(DRIFTED_ITEM_SCHEMA, """
            -- name: CreateDriftedItem :one
            INSERT INTO drifted_items (id, label)
            VALUES ($1, $2)
            RETURNING *;

            -- name: ListDriftedItems :many
            SELECT *
            FROM drifted_items
            ORDER BY id;
            """);

        execute("""
            CREATE TABLE drifted_items
            (
                id    BIGINT PRIMARY KEY,
                note  TEXT NOT NULL DEFAULT 'unmodeled',
                label VARCHAR(255)
            )
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object created = repository.getClass()
                .getMethod("createDriftedItem", Long.class, String.class)
                .invoke(repository, 1L, "first");

            assertEquals(List.of("id", "label"), recordComponentNames(created));

            assertEquals(1L, component(created, "id"));

            assertEquals(
                "first",
                component(created, "label"),
                "RETURNING * reads the analyzed column rather than the one beside it"
            );

            List<?> items = (List<?>) repository.getClass()
                .getMethod("listDriftedItems")
                .invoke(repository);

            assertEquals(List.of(1L), components(items, "id"));

            assertEquals(
                List.of("first"),
                components(items, "label"),
                "SELECT * reads the analyzed column rather than the one beside it"
            );
        }
    }

    /**
     * Covers against PostgreSQL the names PostgreSQL stores for a wildcard's
     * source and columns: an undelimited name reads folded, a delimited one
     * reads as it was declared, and a column whose name holds a space reads
     * through its own delimiters.
     */
    @Test
    void shouldReadTheWildcardColumnsOfFoldedAndDelimitedNames() throws Exception {
        execute(FOLDED_NAME_SCHEMA);

        Path classesDirectory = generateAndCompile(FOLDED_NAME_SCHEMA, """
            -- name: ListMixedItems :many
            SELECT *
            FROM MixedItems
            ORDER BY Item_Id;

            -- name: ListDelimitedItems :many
            SELECT *
            FROM "DelimitedItems"
            ORDER BY "Item Id";
            """);

        execute("INSERT INTO MixedItems (Item_Id, \"Label\") VALUES (1, 'folded')");

        execute("INSERT INTO \"DelimitedItems\" (\"Item Id\", Note) VALUES (2, 'delimited')");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> mixedItems = (List<?>) repository.getClass()
                .getMethod("listMixedItems")
                .invoke(repository);

            assertEquals(List.of("itemId", "label"), recordComponentNames(mixedItems.get(0)));

            assertEquals(List.of(1L), components(mixedItems, "itemId"));
            assertEquals(List.of("folded"), components(mixedItems, "label"));

            List<?> delimitedItems = (List<?>) repository.getClass()
                .getMethod("listDelimitedItems")
                .invoke(repository);

            assertEquals(List.of("itemId", "note"), recordComponentNames(delimitedItems.get(0)));

            assertEquals(List.of(2L), components(delimitedItems, "itemId"));
            assertEquals(List.of("delimited"), components(delimitedItems, "note"));
        }
    }

    /** The values of one component of the rows a generated query returned. */
    private List<Object> components(List<?> rows, String componentName) throws Exception {
        List<Object> values = new ArrayList<>();

        for (Object row : rows) {
            values.add(component(row, componentName));
        }

        return values;
    }

    /**
     * Covers multi-row and {@code SELECT}-sourced inserts end to end: two
     * {@code VALUES} rows that share one placeholder write two rows, an
     * {@code unnest} bulk insert writes one row per array element and skips the
     * conflicting one while returning the rows it wrote, and an insert whose
     * rows come from a table writes one row per matching source row.
     */
    @Test
    void shouldExecuteGeneratedMultiRowAndSelectSourcedInsertsAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: CreateTwoOrders :exec
                INSERT INTO customer_orders (id, customer_id, quantity)
                VALUES (:firstId, :customerId, :firstQuantity),
                       (:secondId, :customerId, :secondQuantity);

                -- name: CreateOrdersForIds :many
                INSERT INTO customer_orders (id, customer_id, quantity)
                SELECT unnest(:ids::bigint[]), :customerId, :quantity
                ON CONFLICT (id) DO NOTHING
                RETURNING *;

                -- name: CreateOrdersForCustomer :exec
                INSERT INTO customer_orders (id, customer_id, quantity)
                SELECT c.id + 200, c.id, :quantity
                FROM customers c
                WHERE c.name = :name;

                -- name: ListOrders :many
                SELECT id, customer_id, quantity
                FROM customer_orders
                ORDER BY id;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice'), (2, 'Bob')");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method createTwoOrders = repository.getClass().getMethod(
                "createTwoOrders",
                Long.class,
                Long.class,
                Integer.class,
                Long.class,
                Integer.class
            );

            assertEquals(2, createTwoOrders.invoke(repository, 10L, 1L, 3, 20L, 4));

            Method createForIds = repository.getClass().getMethod(
                "createOrdersForIds",
                List.class,
                Long.class,
                Integer.class
            );

            List<?> created = (List<?>) createForIds.invoke(
                repository,
                List.of(20L, 30L),
                2L,
                5
            );

            assertEquals(1, created.size());

            assertEquals(
                List.of("id", "customerId", "quantity", "status", "createdAt"),
                recordComponentNames(created.get(0))
            );

            assertEquals(30L, component(created.get(0), "id"));
            assertEquals(2L, component(created.get(0), "customerId"));
            assertEquals(5, component(created.get(0), "quantity"));

            Method createForCustomer = repository.getClass().getMethod(
                "createOrdersForCustomer",
                Integer.class,
                String.class
            );

            assertEquals(1, createForCustomer.invoke(repository, 6, "Alice"));

            Method listOrders = repository.getClass().getMethod("listOrders");

            List<?> orders = (List<?>) listOrders.invoke(repository);

            assertEquals(4, orders.size());

            assertEquals(10L, component(orders.get(0), "id"));
            assertEquals(20L, component(orders.get(1), "id"));
            assertEquals(30L, component(orders.get(2), "id"));
            assertEquals(201L, component(orders.get(3), "id"));

            assertEquals(1L, component(orders.get(3), "customerId"));
            assertEquals(6, component(orders.get(3), "quantity"));
        }
    }

    /**
     * Covers joined writes end to end: an update whose rows a joined source
     * selects returns the target's complete row through the shared row record a
     * full-row read of the same table returns, and a {@code USING} delete
     * returns one column of each of its two sources. PostgreSQL does not
     * guarantee the returned row order, so the updated rows are compared as a
     * set.
     */
    @Test
    void shouldExecuteGeneratedJoinedWritesAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: SetCustomerOrderQuantities :many
                UPDATE customer_orders o
                SET quantity = :quantity
                FROM customers c
                WHERE c.id = o.customer_id
                  AND c.name = :name
                RETURNING o.*;

                -- name: DeleteCustomerOrders :many
                DELETE FROM customer_orders o
                USING customers c
                WHERE c.id = o.customer_id
                  AND c.name = :name
                RETURNING o.id, c.name;

                -- name: ListCustomerOrderRows :many
                SELECT *
                FROM customer_orders
                ORDER BY id;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice'), (2, 'Bob')");

        execute(
            """
                INSERT INTO customer_orders (id, customer_id, quantity)
                VALUES (10, 1, 3), (20, 1, 4), (30, 2, 1)
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> updated = assertInstanceOf(
                List.class,
                repository
                    .getClass()
                    .getMethod("setCustomerOrderQuantities", Integer.class, String.class)
                    .invoke(repository, 9, "Alice")
            );

            assertEquals(2, updated.size());

            assertEquals(
                List.of("id", "customerId", "quantity", "status", "createdAt"),
                recordComponentNames(updated.get(0))
            );

            List<List<Object>> updatedRows = new ArrayList<>();

            for (Object updatedRow : updated) {
                updatedRows.add(
                    List.of(
                        component(updatedRow, "id"),
                        component(updatedRow, "customerId"),
                        component(updatedRow, "quantity")
                    )
                );
            }

            assertEquals(
                Set.of(
                    List.of(10L, 1L, 9),
                    List.of(20L, 1L, 9)
                ),
                Set.copyOf(updatedRows)
            );

            List<?> deletedRows = assertInstanceOf(
                List.class,
                repository
                    .getClass()
                    .getMethod("deleteCustomerOrders", String.class)
                    .invoke(repository, "Bob")
            );

            assertEquals(1, deletedRows.size());

            assertEquals(
                List.of("id", "name"),
                recordComponentNames(deletedRows.get(0))
            );

            assertEquals(30L, component(deletedRows.get(0), "id"));
            assertEquals("Bob", component(deletedRows.get(0), "name"));

            List<?> rows = assertInstanceOf(
                List.class,
                repository.getClass().getMethod("listCustomerOrderRows").invoke(repository)
            );

            assertEquals(2, rows.size());

            assertEquals(updated.get(0).getClass(), rows.get(0).getClass());

            assertEquals(10L, component(rows.get(0), "id"));
            assertEquals(9, component(rows.get(0), "quantity"));

            assertEquals(20L, component(rows.get(1), "id"));
            assertEquals(9, component(rows.get(1), "quantity"));
        }
    }

    /**
     * Covers schema drift end to end: the snapshot sqlcj generated from states
     * a column {@code NOT NULL}, while the database allows {@code NULL} there
     * and the row holds one. Every read of such a column fails where it is
     * read, rather than putting {@code null} into a component the generated API
     * declares non-null, for a scalar, an enum, an {@code INTERVAL}, and an
     * array alike. The executor reports each failure as a plain
     * {@link QueryExecutionException} naming the query and the repository, with
     * the read's own {@code SQLException} as its cause and no SQLSTATE, because
     * no database reported it.
     */
    @Test
    void shouldFailWhereADriftedNotNullColumnReadsNull() throws Exception {
        execute(DRIFT_DATABASE_SCHEMA);

        Path classesDirectory = generateAndCompile(
            DRIFT_SCHEMA,
            """
                -- name: GetDriftedCount :one
                SELECT counted
                FROM drifted
                WHERE id = $1;

                -- name: GetDriftedSetting :one
                SELECT setting
                FROM drifted
                WHERE id = $1;

                -- name: GetDriftedAge :one
                SELECT age
                FROM drifted
                WHERE id = $1;

                -- name: GetDriftedTags :one
                SELECT tags
                FROM drifted
                WHERE id = $1;
                """
        );

        execute("INSERT INTO drifted (id) VALUES (1)");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            assertDriftFailure(repository, "getDriftedCount", "GetDriftedCount", "counted");
            assertDriftFailure(repository, "getDriftedSetting", "GetDriftedSetting", "setting");
            assertDriftFailure(repository, "getDriftedAge", "GetDriftedAge", "age");
            assertDriftFailure(repository, "getDriftedTags", "GetDriftedTags", "tags");
        }
    }

    /**
     * Asserts that one generated read of a drifted {@code NOT NULL} column
     * fails naming the query, the repository, and the column it read.
     */
    private void assertDriftFailure(
        Object repository,
        String method,
        String query,
        String column
    ) throws Exception {
        InvocationTargetException thrown = assertThrows(
            InvocationTargetException.class,
            () -> repository.getClass()
                .getMethod(method, Long.class)
                .invoke(repository, 1L)
        );

        QueryExecutionException failure = assertInstanceOf(
            QueryExecutionException.class,
            thrown.getCause()
        );

        assertEquals(QueryExecutionException.class, failure.getClass());

        assertEquals(
            "Failed to execute query '%s' in UsersRepository".formatted(query),
            failure.getMessage()
        );

        assertNull(failure.sqlState());

        SQLException cause = assertInstanceOf(SQLException.class, failure.getCause());

        assertEquals(
            "Column 1 (%s) is NULL, but the schema sqlcj generated from declares it NOT NULL"
                .formatted(column),
            cause.getMessage()
        );

        assertNull(cause.getSQLState());
    }

    /**
     * Covers the label a migration adds after generation: the database
     * declares an enum label the generation snapshot does not, and a row holds
     * it. The generated enum cannot represent that label, so the read fails
     * with an {@link UnmappableValueException} naming the query, the
     * repository, the enum type, and the label, rather than guessing a
     * constant. {@code ALTER TYPE ... ADD VALUE} and the write that uses the
     * label run as separate statements, because PostgreSQL allows the label
     * only once the statement that added it has committed.
     */
    @Test
    void shouldFailWhereAnEnumLabelAddedAfterGenerationIsRead() throws Exception {
        execute(LABEL_DRIFT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            LABEL_DRIFT_SCHEMA,
            """
                -- name: GetDriftedSetting :one
                SELECT setting
                FROM drifted
                WHERE id = $1;
                """
        );

        execute("ALTER TYPE drift_setting ADD VALUE 'sad'");
        execute("INSERT INTO drifted (id, setting) VALUES (1, 'sad')");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            InvocationTargetException thrown = assertThrows(
                InvocationTargetException.class,
                () -> repository.getClass()
                    .getMethod("getDriftedSetting", Long.class)
                    .invoke(repository, 1L)
            );

            UnmappableValueException failure = assertInstanceOf(
                UnmappableValueException.class,
                thrown.getCause()
            );

            assertEquals(UnmappableValueException.class, failure.getClass());

            assertEquals(
                "Failed to execute query 'GetDriftedSetting' in UsersRepository",
                failure.getMessage()
            );

            assertEquals("drift_setting", failure.type());
            assertEquals("sad", failure.value());
            assertNull(failure.sqlState());

            UnmappableValueException cause = assertInstanceOf(
                UnmappableValueException.class,
                failure.getCause()
            );

            assertEquals(
                "Unknown value for enum type drift_setting: sad",
                cause.getMessage()
            );

            assertEquals("drift_setting", cause.type());
            assertEquals("sad", cause.value());
        }
    }

    /**
     * Covers a returning insert: a database-generated serial value returned on
     * its own is read as its Java type, and the target-table order of
     * {@code RETURNING *} is read through the generated typed result record.
     */
    @Test
    void shouldExecuteGeneratedInsertReturningAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUserReturningSerialId :one
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            RETURNING serial_id;

            -- name: InsertUserReturningRow :one
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            RETURNING *;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method serialIdMethod = repository.getClass().getMethod(
                "insertUserReturningSerialId",
                Long.class,
                Integer.class,
                String.class
            );

            assertEquals(Integer.class, serialIdMethod.getReturnType());

            assertEquals(1, serialIdMethod.invoke(repository, 1L, 42, "Alice"));

            Method rowMethod = repository.getClass().getMethod(
                "insertUserReturningRow",
                Long.class,
                Integer.class,
                String.class
            );

            Object row = rowMethod.invoke(repository, 2L, 43, "Bob");

            assertNotNull(row);

            assertEquals(
                List.of(
                    "id",
                    "code",
                    "score",
                    "name",
                    "bio",
                    "active",
                    "birthDate",
                    "createdAt",
                    "balance",
                    "serialId",
                    "revision",
                    "externalId",
                    "updatedAt"
                ),
                recordComponentNames(row)
            );

            assertEquals(2L, component(row, "id"));
            assertEquals(43, component(row, "code"));
            assertEquals("Bob", component(row, "name"));
            assertEquals(2, component(row, "serialId"));
            assertEquals(2L, component(row, "revision"));
            assertNull(component(row, "score"));
            assertNull(component(row, "bio"));
            assertNull(component(row, "externalId"));
        }
    }

    /**
     * A comment above a later header belongs to the query before it. After the
     * semicolon of that query the driver would run it as a statement of its own,
     * so every kind of generated method is run with one there, and a read
     * without a semicolon too, whose comment ends its one statement.
     */
    @Test
    void shouldExecuteGeneratedQueriesFollowedByACommentAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUser :one
            INSERT INTO users (id, code, name)
            VALUES (:id, :code, :name)
            RETURNING id;

            -- Adds many users; one row each.

            -- name: InsertUsers :batchexec
            INSERT INTO users (id, code, name)
            VALUES (:id, :code, :name);

            -- Renames one user.

            -- name: RenameUser :exec
            UPDATE users SET name = :name WHERE id = :id; -- on the same line

            -- name: GetUserName :one
            SELECT name FROM users WHERE id = :id;

            /* Reads every name. */

            -- name: ListUserNames :many
            SELECT name FROM users ORDER BY id

            -- The last comment; no header follows it.
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            assertEquals(
                1L,
                repository.getClass()
                    .getMethod("insertUser", Long.class, Integer.class, String.class)
                    .invoke(repository, 1L, 1, "Alice")
            );

            Class<?> insertParams = paramsType(repository, "InsertUsersParams");

            assertArrayEquals(
                new int[] { 1, 1 },
                batch(
                    repository,
                    "insertUsers",
                    List.of(params(insertParams, 2L, 2, "Bob"), params(insertParams, 3L, 3, "Carol"))
                )
            );

            assertEquals(
                1,
                repository.getClass()
                    .getMethod("renameUser", String.class, Long.class)
                    .invoke(repository, "Alicia", 1L)
            );

            Object read = repository.getClass()
                .getMethod("getUserName", Long.class)
                .invoke(repository, 1L);

            assertEquals("Alicia", component(read, "name"));

            List<Object> names = new ArrayList<>();

            for (Object row : (List<?>) repository.getClass().getMethod("listUserNames").invoke(repository)) {
                names.add(component(row, "name"));
            }

            assertEquals(List.of("Alicia", "Bob", "Carol"), names);
        }
    }

    /**
     * Covers a returning update: the repeated and out-of-order placeholders are
     * bound in textual order, the returned columns keep their declared order,
     * and a no-row update fails the {@code :one} cardinality check after the
     * statement itself executed.
     */
    @Test
    void shouldExecuteGeneratedUpdateReturningAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: RenameUser :one
            UPDATE users
            SET name = $2,
                bio = $2
            WHERE id = $1
              AND code = $3
            RETURNING bio, id, name, score;
            """);

        execute("""
            INSERT INTO users (id, code, name, bio)
            VALUES (1, 42, 'Alice', 'first user')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method method = repository.getClass().getMethod(
                "renameUser",
                Long.class,
                String.class,
                Integer.class
            );

            Object result = method.invoke(repository, 1L, "Renamed", 42);

            assertNotNull(result);

            assertEquals(
                List.of("bio", "id", "name", "score"),
                recordComponentNames(result)
            );

            assertEquals("Renamed", component(result, "bio"));
            assertEquals(1L, component(result, "id"));
            assertEquals("Renamed", component(result, "name"));
            assertNull(component(result, "score"));

            assertEquals(
                "Query 'RenameUser' in UsersRepository returned no row; expected exactly one",
                cardinalityFailure(method, repository, 404L, "Missing", 42).getMessage()
            );
        }
    }

    /**
     * Covers the shared row record: a {@code RETURNING *} write, a
     * {@code SELECT *} read, and a qualified {@code :many} full-row read of one
     * table all execute into instances of the repository's single row type.
     */
    @Test
    void shouldExecuteGeneratedFullRowQueriesIntoOneSharedRowTypeAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUserRow :one
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            RETURNING *;

            -- name: GetUserRow :one
            SELECT *
            FROM users
            WHERE id = $1;

            -- name: ListUserRows :many
            SELECT u.*
            FROM users u
            ORDER BY u.id;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object inserted = repository
                .getClass()
                .getMethod("insertUserRow", Long.class, Integer.class, String.class)
                .invoke(repository, 1L, 42, "Alice");

            Object read = repository
                .getClass()
                .getMethod("getUserRow", Long.class)
                .invoke(repository, 1L);

            List<?> listed = assertInstanceOf(
                List.class,
                repository.getClass().getMethod("listUserRows").invoke(repository)
            );

            assertNotNull(inserted);
            assertNotNull(read);
            assertEquals(1, listed.size());

            Class<?> rowType = inserted.getClass();

            assertTrue(rowType.getSimpleName().endsWith("Row"), rowType.getSimpleName());
            assertEquals(rowType, read.getClass());
            assertEquals(rowType, listed.get(0).getClass());

            assertEquals("Alice", component(read, "name"));
            assertEquals(42, component(listed.get(0), "code"));
        }
    }

    /**
     * Covers embedded rows end to end: a joined read whose projection is a
     * wildcard of each source returns one component per source, each an
     * instance of the package's shared row record for that table and read from
     * the positions its wildcard selected, so the embedded customer equals the
     * row a whole-row read of the same customer returns.
     */
    @Test
    void shouldExecuteGeneratedJoinedWildcardReadIntoSharedRowTypesAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: GetCustomerOrder :one
                SELECT c.*, o.*
                FROM customers c
                JOIN customer_orders o ON o.customer_id = c.id
                WHERE o.id = $1;

                -- name: GetCustomer :one
                SELECT *
                FROM customers
                WHERE id = $1;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice')");
        execute("INSERT INTO customer_orders (id, customer_id, quantity) VALUES (10, 1, 3)");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object result = repository
                .getClass()
                .getMethod("getCustomerOrder", Long.class)
                .invoke(repository, 10L);

            assertEquals(List.of("c", "o"), recordComponentNames(result));

            Object customer = component(result, "c");
            Object order = component(result, "o");

            Object wholeCustomer = repository
                .getClass()
                .getMethod("getCustomer", Long.class)
                .invoke(repository, 1L);

            assertEquals("CustomersRow", customer.getClass().getSimpleName());
            assertEquals("CustomerOrdersRow", order.getClass().getSimpleName());
            assertEquals(wholeCustomer.getClass(), customer.getClass());
            assertEquals(wholeCustomer, customer);

            assertEquals(List.of("id", "name"), recordComponentNames(customer));

            assertEquals(
                List.of("id", "customerId", "quantity", "status", "createdAt"),
                recordComponentNames(order)
            );

            assertEquals(1L, component(customer, "id"));
            assertEquals("Alice", component(customer, "name"));
            assertEquals(10L, component(order, "id"));
            assertEquals(1L, component(order, "customerId"));
            assertEquals(3, component(order, "quantity"));
            assertEquals("new", component(order, "status"));
            assertNotNull(component(order, "createdAt"));
        }
    }

    /**
     * Covers the embedded row of a left-joined source end to end: the component
     * is {@code null} for a customer the join matches no order for, and a
     * matched order whose every nullable column is {@code NULL} is still a row
     * of its own, because the two {@code NOT NULL} columns of that range read
     * values. A lone left-joined wildcard reads the same way as the one
     * component of a result of its own.
     */
    @Test
    void shouldExecuteGeneratedLeftJoinedWildcardAsAnAbsentRowAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(
            CONSTRAINT_SCHEMA,
            """
                -- name: ListCustomerOrderRows :many
                SELECT c.*, o.*
                FROM customers c
                LEFT JOIN customer_orders o ON o.customer_id = c.id
                ORDER BY c.id;

                -- name: ListOrderRows :many
                SELECT o.*
                FROM customers c
                LEFT JOIN customer_orders o ON o.customer_id = c.id
                ORDER BY c.id;
                """
        );

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice'), (2, 'Bob')");

        execute(
            """
                INSERT INTO customer_orders (id, customer_id, quantity, status, created_at)
                VALUES (10, 1, 3, NULL, NULL)
                """
        );

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            List<?> rows = assertInstanceOf(
                List.class,
                repository.getClass().getMethod("listCustomerOrderRows").invoke(repository)
            );

            assertEquals(2, rows.size());

            assertEquals(List.of("c", "o"), recordComponentNames(rows.get(0)));

            Object matched = component(rows.get(0), "o");

            assertEquals(1L, component(component(rows.get(0), "c"), "id"));
            assertEquals("CustomerOrdersRow", matched.getClass().getSimpleName());
            assertEquals(10L, component(matched, "id"));
            assertEquals(1L, component(matched, "customerId"));
            assertEquals(3, component(matched, "quantity"));
            assertNull(component(matched, "status"));
            assertNull(component(matched, "createdAt"));

            assertEquals(2L, component(component(rows.get(1), "c"), "id"));
            assertNull(component(rows.get(1), "o"));

            List<?> orderRows = assertInstanceOf(
                List.class,
                repository.getClass().getMethod("listOrderRows").invoke(repository)
            );

            assertEquals(2, orderRows.size());

            assertEquals(List.of("o"), recordComponentNames(orderRows.get(0)));

            assertEquals(matched, component(orderRows.get(0), "o"));
            assertNull(component(orderRows.get(1), "o"));
        }
    }

    /**
     * Covers a returning delete: every deleted row is returned to the
     * {@code :many} result, and a delete that matches no row returns an empty
     * list. PostgreSQL does not guarantee the returned row order, so the rows
     * are compared as a set.
     */
    @Test
    void shouldExecuteGeneratedDeleteReturningAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: DeleteUsersByActive :many
            DELETE FROM users
            WHERE active = $1
            RETURNING id, name;
            """);

        execute("""
            INSERT INTO users (id, code, name, active)
            VALUES
                (1, 1, 'Alice', TRUE),
                (2, 2, 'Bob', FALSE),
                (3, 3, 'Carol', TRUE)
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method method = repository.getClass().getMethod(
                "deleteUsersByActive",
                Boolean.class
            );

            List<?> deleted = assertInstanceOf(
                List.class,
                method.invoke(repository, Boolean.TRUE)
            );

            assertEquals(2, deleted.size());

            assertEquals(
                List.of("id", "name"),
                recordComponentNames(deleted.get(0))
            );

            List<List<Object>> rows = new ArrayList<>();

            for (Object deletedRow : deleted) {
                rows.add(
                    List.of(
                        component(deletedRow, "id"),
                        component(deletedRow, "name")
                    )
                );
            }

            assertEquals(
                Set.of(
                    List.of(1L, "Alice"),
                    List.of(3L, "Carol")
                ),
                Set.copyOf(rows)
            );

            assertEquals(
                List.of(),
                method.invoke(repository, Boolean.TRUE)
            );
        }
    }

    /**
     * Covers aliased {@code RETURNING} items end to end for the three write
     * statements: PostgreSQL executes the alias, and the generated result
     * record names its components from the alias instead of the schema
     * column, while the values stay the written ones.
     */
    @Test
    void shouldExecuteGeneratedAliasedReturningWritesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile("""
            -- name: InsertUser :one
            INSERT INTO users (id, code, name)
            VALUES ($1, $2, $3)
            RETURNING id AS user_id, name;

            -- name: RenameUser :one
            UPDATE users
            SET name = $2
            WHERE id = $1
            RETURNING id new_id, name AS full_name;

            -- name: DeleteUser :one
            DELETE FROM users u
            WHERE u.id = $1
            RETURNING u.id AS uid, u.code AS user_code;
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object inserted = repository
                .getClass()
                .getMethod("insertUser", Long.class, Integer.class, String.class)
                .invoke(repository, 1L, 42, "Alice");

            assertEquals(
                List.of("userId", "name"),
                recordComponentNames(inserted)
            );

            assertEquals(1L, component(inserted, "userId"));
            assertEquals("Alice", component(inserted, "name"));

            Object renamed = repository
                .getClass()
                .getMethod("renameUser", Long.class, String.class)
                .invoke(repository, 1L, "Renamed");

            assertEquals(
                List.of("newId", "fullName"),
                recordComponentNames(renamed)
            );

            assertEquals(1L, component(renamed, "newId"));
            assertEquals("Renamed", component(renamed, "fullName"));

            Object deleted = repository
                .getClass()
                .getMethod("deleteUser", Long.class)
                .invoke(repository, 1L);

            assertEquals(
                List.of("uid", "userCode"),
                recordComponentNames(deleted)
            );

            assertEquals(1L, component(deleted, "uid"));
            assertEquals(42, component(deleted, "userCode"));
        }
    }

    /**
     * Covers the three result annotations over zero, one, and two matching rows
     * of a non-unique column, through both executor construction paths: a
     * {@code :one} query requires exactly one row, {@code :optional} accepts
     * none or one, and {@code :many} accepts any number. A failed cardinality
     * check leaves the caller-owned connection open.
     */
    @Test
    void shouldEnforceResultCardinalitiesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(CARDINALITY_QUERIES);

        execute("""
            INSERT INTO users (id, code, name)
            VALUES
                (1, 42, 'Alice'),
                (2, 7, 'Bob'),
                (3, 7, 'Carol')
            """);

        try (
            URLClassLoader classLoader = classLoader(classesDirectory);
            Connection connection = dataSource.getConnection()
        ) {
            assertCardinalityContract(newRepository(classLoader));

            assertCardinalityContract(
                newRepository(classLoader, new JdbcQueryExecutor(connection))
            );

            assertFalse(connection.isClosed());
        }
    }

    /**
     * Asserts the documented contract of the three cardinality annotations on
     * one generated repository instance.
     */
    private void assertCardinalityContract(Object repository) throws Exception {
        Method one = repository.getClass().getMethod("getUserByCode", Integer.class);
        Method optional = repository.getClass().getMethod("findUserByCode", Integer.class);
        Method many = repository.getClass().getMethod("listUsersByCode", Integer.class);

        Object single = one.invoke(repository, 42);

        assertEquals(1L, component(single, "id"));
        assertEquals("Alice", component(single, "name"));

        assertEquals(
            "Query 'GetUserByCode' in UsersRepository returned no row; expected exactly one",
            cardinalityFailure(one, repository, 1).getMessage()
        );

        assertEquals(
            "Query 'GetUserByCode' in UsersRepository returned more than one row; expected exactly one",
            cardinalityFailure(one, repository, 7).getMessage()
        );

        Optional<?> found = assertInstanceOf(
            Optional.class,
            optional.invoke(repository, 42)
        );

        assertEquals(1L, component(found.orElseThrow(), "id"));

        assertTrue(
            assertInstanceOf(Optional.class, optional.invoke(repository, 1)).isEmpty()
        );

        assertEquals(
            "Query 'FindUserByCode' in UsersRepository returned more than one row; expected at most one",
            cardinalityFailure(optional, repository, 7).getMessage()
        );

        assertTrue(
            assertInstanceOf(List.class, many.invoke(repository, 1)).isEmpty()
        );

        List<?> listed = assertInstanceOf(List.class, many.invoke(repository, 7));

        assertEquals(2, listed.size());
        assertEquals(2L, component(listed.get(0), "id"));
        assertEquals("Bob", component(listed.get(0), "name"));
        assertEquals(3L, component(listed.get(1), "id"));
        assertEquals("Carol", component(listed.get(1), "name"));
    }

    /**
     * Invokes a generated method that must fail its cardinality check and
     * returns the runtime exception it raised.
     */
    private QueryCardinalityException cardinalityFailure(
        Method method,
        Object repository,
        Object... arguments
    ) {
        InvocationTargetException failure = assertThrows(
            InvocationTargetException.class,
            () -> method.invoke(repository, arguments)
        );

        return assertInstanceOf(QueryCardinalityException.class, failure.getCause());
    }

    /**
     * Runs three generated operations on one caller-owned connection with
     * auto-commit disabled: an affected-row write, a returning write, and a
     * read that sees both uncommitted rows. The application's commit makes both
     * rows durable, and the connection is neither closed nor reconfigured by the
     * runtime.
     */
    @Test
    void shouldCommitGeneratedOperationsOnCallerOwnedConnection() throws Exception {
        Path classesDirectory = generateAndCompile(TRANSACTION_QUERIES);

        try (
            URLClassLoader classLoader = classLoader(classesDirectory);
            Connection connection = dataSource.getConnection()
        ) {
            connection.setAutoCommit(false);

            QueryExecutor transactional = new JdbcQueryExecutor(connection);

            assertEquals(
                1,
                insertUser(classLoader, transactional, 1L, 42, "Alice")
            );

            Object returned = insertUserReturningRow(
                classLoader,
                transactional,
                2L,
                43,
                "Bob"
            );

            assertNotNull(returned);
            assertEquals(2L, component(returned, "id"));
            assertEquals("Bob", component(returned, "name"));

            assertEquals(
                List.of("Alice", "Bob"),
                listUserNames(classLoader, transactional)
            );

            assertFalse(connection.isClosed());
            assertFalse(connection.getAutoCommit());

            connection.commit();

            assertFalse(connection.isClosed());
            assertFalse(connection.getAutoCommit());

            assertEquals(
                List.of("Alice", "Bob"),
                listUserNames(classLoader)
            );
        }
    }

    /**
     * Runs the same generated operations on one caller-owned connection and
     * rolls the transaction back: both writes are discarded, and the connection
     * remains open and usable for a further generated read.
     */
    @Test
    void shouldRollBackGeneratedOperationsOnCallerOwnedConnection() throws Exception {
        Path classesDirectory = generateAndCompile(TRANSACTION_QUERIES);

        try (
            URLClassLoader classLoader = classLoader(classesDirectory);
            Connection connection = dataSource.getConnection()
        ) {
            connection.setAutoCommit(false);

            QueryExecutor transactional = new JdbcQueryExecutor(connection);

            assertEquals(
                1,
                insertUser(classLoader, transactional, 3L, 44, "Carol")
            );

            assertNotNull(
                insertUserReturningRow(classLoader, transactional, 4L, 45, "Dora")
            );

            assertEquals(
                List.of("Carol", "Dora"),
                listUserNames(classLoader, transactional)
            );

            connection.rollback();

            assertFalse(connection.isClosed());
            assertFalse(connection.getAutoCommit());

            assertEquals(
                List.of(),
                listUserNames(classLoader, transactional)
            );
        }
    }

    /**
     * Runs one transaction through the runtime helper: two generated writes and
     * a hand-written insert on the connection it handed the callback, and a
     * generated read that sees all three uncommitted rows. The callback's
     * normal return commits them, its value becomes the result, and the
     * connection it ran on is closed afterwards.
     */
    @Test
    void shouldCommitGeneratedAndHandWrittenWritesThroughTheTransactionHelper() throws Exception {
        Path classesDirectory = generateAndCompile(TRANSACTION_QUERIES + CARDINALITY_QUERIES);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            JdbcTransactions transactions = new JdbcTransactions(dataSource);

            AtomicReference<Connection> used = new AtomicReference<>();

            List<Object> committed = transactions.inTransaction(transaction -> {
                used.set(transaction.connection());

                writeUsersOnOneConnection(classLoader, transaction.connection(), 1L);

                return listUserNames(classLoader, transaction.executor());
            });

            assertEquals(List.of("Alice", "Bob", "Carol"), committed);
            assertEquals(List.of("Alice", "Bob", "Carol"), listUserNames(classLoader));

            assertTrue(used.get().isClosed());
        }
    }

    /**
     * Rolls the same generated and hand-written writes back when the callback
     * fails with a runtime exception, with an error, and with the cardinality
     * failure of a generated {@code :one} query on the transaction's own
     * connection. Each failure is rethrown as the same instance, none of the
     * writes survives, and the connection is closed afterwards.
     */
    @Test
    void shouldRollBackGeneratedAndHandWrittenWritesWhenTheTransactionFails() throws Exception {
        Path classesDirectory = generateAndCompile(TRANSACTION_QUERIES + CARDINALITY_QUERIES);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            JdbcTransactions transactions = new JdbcTransactions(dataSource);

            AtomicReference<Connection> used = new AtomicReference<>();

            IllegalStateException thrown = new IllegalStateException("callback failed");

            assertSame(
                thrown,
                assertThrows(
                    IllegalStateException.class,
                    () -> transactions.useTransaction(transaction -> {
                        used.set(transaction.connection());

                        writeUsersOnOneConnection(classLoader, transaction.connection(), 1L);

                        throw thrown;
                    })
                )
            );

            assertEquals(List.of(), listUserNames(classLoader));
            assertTrue(used.get().isClosed());

            CallbackError error = new CallbackError();

            assertSame(
                error,
                assertThrows(
                    CallbackError.class,
                    () -> transactions.useTransaction(transaction -> {
                        writeUsersOnOneConnection(classLoader, transaction.connection(), 1L);

                        throw error;
                    })
                )
            );

            assertEquals(List.of(), listUserNames(classLoader));

            QueryCardinalityException failure = assertThrows(
                QueryCardinalityException.class,
                () -> transactions.useTransaction(transaction -> {
                    writeUsersOnOneConnection(classLoader, transaction.connection(), 1L);

                    Object repository = newRepository(classLoader, transaction.executor());

                    // The generated :one query runs on the transaction's own
                    // connection and fails its cardinality check there; only
                    // the reflective wrapper is removed before the exception
                    // leaves the callback, as it would in application code.
                    throw cardinalityFailure(
                        repository.getClass().getMethod("getUserByCode", Integer.class),
                        repository,
                        999
                    );
                })
            );

            assertEquals(
                "Query 'GetUserByCode' in UsersRepository returned no row; expected exactly one",
                failure.getMessage()
            );

            assertEquals(List.of(), listUserNames(classLoader));
        }
    }

    /**
     * Runs one batch insert, one batch update, and one batch delete of 5,000
     * rows each. Every batch reports the count PostgreSQL reported for each of
     * its rows, in the order of the batch: 1 for each inserted and each deleted
     * row, and 1 for each updated row except the one whose key matches no row,
     * which reports 0 in its own position.
     */
    @Test
    void shouldExecuteGeneratedBatchWritesOfThousandsOfRowsAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(BATCH_QUERIES);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Class<?> insertParams = paramsType(repository, "InsertUsersParams");
            Class<?> renameParams = paramsType(repository, "RenameUsersParams");
            Class<?> deleteParams = paramsType(repository, "DeleteUsersParams");

            List<Object> inserts = new ArrayList<>();

            for (long id = 1; id <= 5000; id++) {
                inserts.add(params(insertParams, id, (int) id, "User " + id));
            }

            assertEquals(
                List.of("id", "code", "name"),
                recordComponentNames(inserts.get(0))
            );

            assertEquals(
                List.of(Long.class, Integer.class, String.class),
                recordComponentTypes(inserts.get(0))
            );

            int[] expected = new int[5000];

            Arrays.fill(expected, 1);

            assertArrayEquals(expected, batch(repository, "insertUsers", inserts));
            assertEquals(5000L, userCount());

            List<Object> renames = new ArrayList<>();

            for (long id = 1; id <= 5000; id++) {
                renames.add(
                    params(renameParams, id == 2500 ? 90000L : id, "Renamed " + id)
                );
            }

            int[] expectedRenames = new int[5000];

            Arrays.fill(expectedRenames, 1);
            expectedRenames[2499] = 0;

            assertArrayEquals(expectedRenames, batch(repository, "renameUsers", renames));

            List<Object> deletes = new ArrayList<>();

            for (long id = 1; id <= 5000; id++) {
                deletes.add(params(deleteParams, id));
            }

            assertArrayEquals(expected, batch(repository, "deleteUsers", deletes));
            assertEquals(0L, userCount());
        }
    }

    /**
     * A driver that rewrites batched inserts reports
     * {@code Statement.SUCCESS_NO_INFO} for every row of the rewritten group
     * and the real count of the row left outside it, and the generated method
     * returns those counts unchanged.
     */
    @Test
    void shouldReturnTheDriverCountsOfRewrittenBatchedInsertsAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(BATCH_QUERIES);

        PGSimpleDataSource rewritingDataSource = new PGSimpleDataSource();

        rewritingDataSource.setUrl(postgres.getJdbcUrl());
        rewritingDataSource.setUser(postgres.getUsername());
        rewritingDataSource.setPassword(postgres.getPassword());
        rewritingDataSource.setReWriteBatchedInserts(true);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(
                classLoader,
                new JdbcQueryExecutor(rewritingDataSource)
            );

            Class<?> insertParams = paramsType(repository, "InsertUsersParams");

            int[] counts = batch(
                repository,
                "insertUsers",
                List.of(
                    params(insertParams, 1L, 1, "Alice"),
                    params(insertParams, 2L, 2, "Bob"),
                    params(insertParams, 3L, 3, "Carol")
                )
            );

            assertEquals(Statement.SUCCESS_NO_INFO, counts[0]);
            assertArrayEquals(new int[] { -2, -2, 1 }, counts);
            assertEquals(3L, userCount());
        }
    }

    /**
     * Every statement a generated method sends begins with the comment line
     * naming its repository class and method, which PostgreSQL records for the
     * session: a read, an affected-row write, a returning write, and a batch
     * insert the driver rewrites into one multi-row statement. Each operation
     * returns what it returns without the comment, so the comment changes no
     * binding, no result, and no driver count.
     */
    @Test
    void shouldRecordTheMethodCommentOfEveryGeneratedStatementAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(COMMENTED_QUERIES);

        PGSimpleDataSource rewritingDataSource = new PGSimpleDataSource();

        rewritingDataSource.setUrl(postgres.getJdbcUrl());
        rewritingDataSource.setUser(postgres.getUsername());
        rewritingDataSource.setPassword(postgres.getPassword());
        rewritingDataSource.setReWriteBatchedInserts(true);

        try (
            URLClassLoader classLoader = classLoader(classesDirectory);
            Connection connection = rewritingDataSource.getConnection()
        ) {
            int backendPid = connection.unwrap(PGConnection.class).getBackendPID();

            Object repository = newRepository(classLoader, new JdbcQueryExecutor(connection));

            Object inserted = repository
                .getClass()
                .getMethod("insertUserReturningName", Long.class, Integer.class, String.class)
                .invoke(repository, 1L, 1, "Alice");

            assertNotNull(inserted);
            assertEquals("Alice", component(inserted, "name"));

            String returning = recordedStatement(backendPid);

            assertTrue(
                returning.startsWith("/* sqlcj UsersRepository.insertUserReturningName */"),
                returning
            );

            Object renamed = repository
                .getClass()
                .getMethod("renameUser", Long.class, String.class)
                .invoke(repository, 1L, "Alice Smith");

            assertEquals(1, renamed);

            String updated = recordedStatement(backendPid);

            assertTrue(
                updated.startsWith("/* sqlcj UsersRepository.renameUser */"),
                updated
            );

            Object found = repository
                .getClass()
                .getMethod("findUserName", Long.class)
                .invoke(repository, 1L);

            assertNotNull(found);
            assertEquals("Alice Smith", component(found, "name"));

            String read = recordedStatement(backendPid);

            assertTrue(
                read.startsWith("/* sqlcj UsersRepository.findUserName */"),
                read
            );

            Class<?> insertParams = paramsType(repository, "InsertUsersParams");

            int[] counts = batch(
                repository,
                "insertUsers",
                List.of(
                    params(insertParams, 2L, 2, "Bob"),
                    params(insertParams, 3L, 3, "Carol")
                )
            );

            assertArrayEquals(new int[] { -2, -2 }, counts);

            String batched = recordedStatement(backendPid);

            assertTrue(
                batched.startsWith("/* sqlcj UsersRepository.insertUsers */"),
                batched
            );

            assertTrue(batched.contains("),("), batched);

            assertEquals(3L, userCount());
        }
    }

    /**
     * A row of a batch that violates the primary key fails the whole batch:
     * the generated method reports the usual runtime failure, caused by the
     * driver's {@code BatchUpdateException} carrying PostgreSQL's unique
     * violation state, and the batch run over the data source leaves no row.
     */
    @Test
    void shouldLeaveNoRowWhenAGeneratedBatchRowFailsAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(BATCH_QUERIES);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Class<?> insertParams = paramsType(repository, "InsertUsersParams");

            List<Object> inserts = new ArrayList<>();

            for (long id = 1; id <= 3000; id++) {
                inserts.add(
                    params(insertParams, id == 2000 ? 1L : id, (int) id, "User " + id)
                );
            }

            InvocationTargetException thrown = assertThrows(
                InvocationTargetException.class,
                () -> batch(repository, "insertUsers", inserts)
            );

            QueryExecutionException failure = assertInstanceOf(
                QueryExecutionException.class,
                thrown.getCause()
            );

            assertEquals(
                "Failed to execute query 'InsertUsers' in UsersRepository",
                failure.getMessage()
            );

            BatchUpdateException cause = assertInstanceOf(
                BatchUpdateException.class,
                failure.getCause()
            );

            assertEquals("23505", cause.getSQLState());
            assertEquals(0L, userCount());
        }
    }

    /**
     * A batch holding a {@code null} row fails while the generated method
     * builds its argument lists, so the executor is never reached and no row
     * is written.
     */
    @Test
    void shouldExecuteNothingWhenAGeneratedBatchHoldsANullRowAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(BATCH_QUERIES);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Class<?> insertParams = paramsType(repository, "InsertUsersParams");

            List<Object> inserts = new ArrayList<>();

            inserts.add(params(insertParams, 1L, 1, "Alice"));
            inserts.add(null);

            InvocationTargetException thrown = assertThrows(
                InvocationTargetException.class,
                () -> batch(repository, "insertUsers", inserts)
            );

            assertInstanceOf(NullPointerException.class, thrown.getCause());
            assertEquals(0L, userCount());
        }
    }

    /**
     * Each constraint PostgreSQL names raises its own runtime type through a
     * generated {@code :exec} method and through a generated
     * {@code :batchexec} method of the same statement: a duplicate key, a
     * missing referenced row, a row that leaves a {@code NOT NULL} column
     * without a value, and a row a {@code CHECK} rejects.
     */
    @Test
    void shouldRaiseTheMappedConstraintViolationsOfGeneratedWritesAgainstPostgres() throws Exception {
        execute(CONSTRAINT_SCHEMA);

        Path classesDirectory = generateAndCompile(CONSTRAINT_SCHEMA, CONSTRAINT_WRITE_QUERIES);

        execute("INSERT INTO customers (id, name) VALUES (1, 'Alice')");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Method insertCustomer = repository
                .getClass()
                .getMethod("insertCustomer", Long.class, String.class);

            Method insertOrder = repository
                .getClass()
                .getMethod("insertOrder", Long.class, Long.class, Integer.class);

            Method insertUnnamedCustomer = repository
                .getClass()
                .getMethod("insertUnnamedCustomer", Long.class);

            assertMappedFailure(
                UniqueViolationException.class,
                "23505",
                "InsertCustomer",
                PSQLException.class,
                () -> insertCustomer.invoke(repository, 1L, "Duplicate")
            );

            assertMappedFailure(
                ForeignKeyViolationException.class,
                "23503",
                "InsertOrder",
                PSQLException.class,
                () -> insertOrder.invoke(repository, 10L, 404L, 1)
            );

            assertMappedFailure(
                NotNullViolationException.class,
                "23502",
                "InsertUnnamedCustomer",
                PSQLException.class,
                () -> insertUnnamedCustomer.invoke(repository, 12L)
            );

            assertMappedFailure(
                CheckViolationException.class,
                "23514",
                "InsertOrder",
                PSQLException.class,
                () -> insertOrder.invoke(repository, 11L, 1L, 0)
            );

            Class<?> insertCustomers = paramsType(repository, "InsertCustomersParams");
            Class<?> insertOrders = paramsType(repository, "InsertOrdersParams");
            Class<?> insertUnnamedCustomers = paramsType(
                repository,
                "InsertUnnamedCustomersParams"
            );

            assertMappedFailure(
                UniqueViolationException.class,
                "23505",
                "InsertCustomers",
                BatchUpdateException.class,
                () -> batch(
                    repository,
                    "insertCustomers",
                    List.of(params(insertCustomers, 1L, "Duplicate"))
                )
            );

            assertMappedFailure(
                ForeignKeyViolationException.class,
                "23503",
                "InsertOrders",
                BatchUpdateException.class,
                () -> batch(
                    repository,
                    "insertOrders",
                    List.of(params(insertOrders, 10L, 404L, 1))
                )
            );

            assertMappedFailure(
                NotNullViolationException.class,
                "23502",
                "InsertUnnamedCustomers",
                BatchUpdateException.class,
                () -> batch(
                    repository,
                    "insertUnnamedCustomers",
                    List.of(params(insertUnnamedCustomers, 13L))
                )
            );

            assertMappedFailure(
                CheckViolationException.class,
                "23514",
                "InsertOrders",
                BatchUpdateException.class,
                () -> batch(
                    repository,
                    "insertOrders",
                    List.of(params(insertOrders, 11L, 1L, 0))
                )
            );

            assertEquals(List.of("Alice"), customerNames());
        }
    }

    /**
     * A generated write of a {@code REPEATABLE READ} transaction whose row
     * another connection changed and committed after that transaction's
     * snapshot raises a {@link TransactionConflictException} at once, as a
     * single operation and as a batch.
     */
    @Test
    void shouldRaiseTheMappedSerializationFailureOfGeneratedWritesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(CONFLICT_QUERIES);

        execute("INSERT INTO users (id, code, name) VALUES (1, 1, 'Alice'), (2, 2, 'Bob')");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            try (Connection conflicting = snapshotConnection()) {
                Object repository = newRepository(
                    classLoader,
                    new JdbcQueryExecutor(conflicting)
                );

                // The read takes the transaction's snapshot, which the write
                // another connection commits next leaves behind.
                assertEquals(List.of("Alice", "Bob"), userNames(repository));

                execute("UPDATE users SET name = 'Changed' WHERE id = 1");

                Method renameUser = repository
                    .getClass()
                    .getMethod("renameUser", Long.class, String.class);

                assertMappedFailure(
                    TransactionConflictException.class,
                    "40001",
                    "RenameUser",
                    PSQLException.class,
                    () -> renameUser.invoke(repository, 1L, "Mine")
                );

                conflicting.rollback();
            }

            try (Connection conflicting = snapshotConnection()) {
                Object repository = newRepository(
                    classLoader,
                    new JdbcQueryExecutor(conflicting)
                );

                assertEquals(List.of("Changed", "Bob"), userNames(repository));

                execute("UPDATE users SET name = 'Changed again' WHERE id = 2");

                Class<?> renameUsers = paramsType(repository, "RenameUsersParams");

                assertMappedFailure(
                    TransactionConflictException.class,
                    "40001",
                    "RenameUsers",
                    BatchUpdateException.class,
                    () -> batch(
                        repository,
                        "renameUsers",
                        List.of(params(renameUsers, 2L, "Mine"))
                    )
                );

                conflicting.rollback();
            }
        }
    }

    /**
     * A generated write that waits for a row another transaction locked until
     * the session's {@code statement_timeout} cancels it raises a
     * {@link QueryTimeoutException}, as a single operation and as a batch.
     */
    @Test
    void shouldRaiseTheMappedStatementTimeoutOfGeneratedWritesAgainstPostgres() throws Exception {
        Path classesDirectory = generateAndCompile(CONFLICT_QUERIES);

        execute("INSERT INTO users (id, code, name) VALUES (1, 1, 'Alice'), (2, 2, 'Bob')");

        try (
            URLClassLoader classLoader = classLoader(classesDirectory);
            Connection locking = dataSource.getConnection();
            Connection waiting = dataSource.getConnection()
        ) {
            locking.setAutoCommit(false);

            // The lock the write below waits for, held by an open transaction.
            try (
                PreparedStatement lock = locking.prepareStatement(
                    "SELECT id FROM users WHERE id IN (1, 2) FOR UPDATE"
                )
            ) {
                lock.executeQuery().close();
            }

            try (Statement timeout = waiting.createStatement()) {
                timeout.execute("SET statement_timeout = '200ms'");
            }

            Object repository = newRepository(classLoader, new JdbcQueryExecutor(waiting));

            Method renameUser = repository
                .getClass()
                .getMethod("renameUser", Long.class, String.class);

            assertMappedFailure(
                QueryTimeoutException.class,
                "57014",
                "RenameUser",
                PSQLException.class,
                () -> renameUser.invoke(repository, 1L, "Mine")
            );

            Class<?> renameUsers = paramsType(repository, "RenameUsersParams");

            assertMappedFailure(
                QueryTimeoutException.class,
                "57014",
                "RenameUsers",
                BatchUpdateException.class,
                () -> batch(repository, "renameUsers", List.of(params(renameUsers, 2L, "Mine")))
            );

            locking.rollback();
        }
    }

    /**
     * Two {@code SERIALIZABLE} transactions whose generated writes each
     * invalidate the other's generated read make PostgreSQL report the
     * conflict at the second {@code COMMIT}, which the transaction helper
     * raises as a {@link TransactionConflictException} rather than a
     * {@code TransactionException}, so one catch covers a conflict wherever
     * PostgreSQL reported it.
     */
    @Test
    void shouldRaiseTheMappedSerializationFailureOfACommittedTransactionAgainstPostgres()
        throws Exception {
        Path classesDirectory = generateAndCompile(TRANSACTION_QUERIES + CARDINALITY_QUERIES);

        PGSimpleDataSource serializable = new PGSimpleDataSource();

        serializable.setUrl(postgres.getJdbcUrl());
        serializable.setUser(postgres.getUsername());
        serializable.setPassword(postgres.getPassword());
        serializable.setOptions("-c default_transaction_isolation=serializable");

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            JdbcTransactions transactions = new JdbcTransactions(serializable);

            TransactionConflictException failure = assertThrows(
                TransactionConflictException.class,
                () -> transactions.useTransaction(second -> {
                    QueryExecutor secondExecutor = second.executor();

                    assertEquals(List.of(), usersByCode(classLoader, secondExecutor, 2));

                    try (Connection first = serializable.getConnection()) {
                        first.setAutoCommit(false);

                        QueryExecutor firstExecutor = new JdbcQueryExecutor(first);

                        assertEquals(List.of(), usersByCode(classLoader, firstExecutor, 1));

                        insertUser(classLoader, firstExecutor, 20L, 2, "Rival");
                        insertUser(classLoader, secondExecutor, 10L, 1, "Mine");

                        first.commit();
                    }
                })
            );

            assertEquals("Failed to commit the transaction", failure.getMessage());
            assertEquals("40001", failure.sqlState());

            SQLException cause = assertInstanceOf(SQLException.class, failure.getCause());

            assertEquals("40001", cause.getSQLState());

            // Only the transaction that committed first survives.
            assertEquals(List.of("Rival"), listUserNames(classLoader));
        }
    }

    /**
     * Asserts that one generated write raised exactly the given runtime type,
     * with the message naming its query, the given SQLSTATE, and the driver's
     * own exception as its cause.
     */
    private void assertMappedFailure(
        Class<? extends QueryExecutionException> type,
        String sqlState,
        String query,
        Class<? extends SQLException> causeType,
        Executable write
    ) {
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class, write);

        QueryExecutionException failure = assertInstanceOf(
            QueryExecutionException.class,
            thrown.getCause()
        );

        assertEquals(type, failure.getClass());

        assertEquals(
            "Failed to execute query '%s' in UsersRepository".formatted(query),
            failure.getMessage()
        );

        assertEquals(sqlState, failure.sqlState());

        SQLException cause = assertInstanceOf(causeType, failure.getCause());

        assertEquals(sqlState, cause.getSQLState());
    }

    /**
     * A connection whose {@code REPEATABLE READ} transaction keeps the
     * snapshot of its first statement, so a row another connection changes
     * afterwards conflicts with its own write.
     */
    private Connection snapshotConnection() throws Exception {
        Connection connection = dataSource.getConnection();

        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setAutoCommit(false);

        return connection;
    }

    /** The names the generated read returns on the given repository. */
    private List<Object> userNames(Object repository) throws Exception {
        return names(repository.getClass().getMethod("listUserNames").invoke(repository));
    }

    /** The ids a generated read of one {@code code} returns. */
    private List<Object> usersByCode(
        URLClassLoader classLoader,
        QueryExecutor executor,
        int code
    ) throws Exception {
        Object repository = newRepository(classLoader, executor);

        return ids(
            repository
                .getClass()
                .getMethod("listUsersByCode", Integer.class)
                .invoke(repository, code)
        );
    }

    /** The names the {@code customers} table holds, read on its own connection. */
    private List<Object> customerNames() throws Exception {
        List<Object> rows = new ArrayList<>();

        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery("SELECT name FROM customers ORDER BY id")
        ) {
            while (resultSet.next()) {
                rows.add(resultSet.getString("name"));
            }
        }

        return rows;
    }

    /** The nested parameter record of one generated batch method. */
    private Class<?> paramsType(Object repository, String typeName) throws Exception {
        return Class.forName(
            repository.getClass().getName() + "$" + typeName,
            true,
            repository.getClass().getClassLoader()
        );
    }

    /**
     * One row of a generated batch, built through the canonical constructor of
     * its parameter record.
     */
    private Object params(Class<?> paramsType, Object... values) throws Exception {
        Class<?>[] componentTypes = Arrays.stream(paramsType.getRecordComponents())
            .<Class<?>>map(RecordComponent::getType)
            .toArray(Class<?>[]::new);

        return paramsType.getConstructor(componentTypes).newInstance(values);
    }

    /** Runs one generated batch method over the rows of one list. */
    private int[] batch(Object repository, String methodName, List<Object> rows) throws Exception {
        return (int[]) repository
            .getClass()
            .getMethod(methodName, List.class)
            .invoke(repository, rows);
    }

    /**
     * The statement PostgreSQL records in {@code pg_stat_activity} for one
     * backend, read over a connection of its own so that the recorded
     * statement is the one the session under test last sent.
     */
    private String recordedStatement(int backendPid) throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            PreparedStatement statement = connection.prepareStatement(
                "SELECT query FROM pg_stat_activity WHERE pid = ?"
            )
        ) {
            statement.setInt(1, backendPid);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next());

                return resultSet.getString(1);
            }
        }
    }

    /** The number of rows the {@code users} table holds. */
    private long userCount() throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery("SELECT count(*) FROM users")
        ) {
            assertTrue(resultSet.next());

            return resultSet.getLong(1);
        }
    }

    /**
     * Runs a generated affected-row write, a generated returning write, and a
     * hand-written insert on one connection, so one transaction holds all
     * three.
     */
    private void writeUsersOnOneConnection(
        URLClassLoader classLoader,
        Connection connection,
        long firstId
    ) throws Exception {
        QueryExecutor executor = new JdbcQueryExecutor(connection);

        assertEquals(1, insertUser(classLoader, executor, firstId, 42, "Alice"));

        Object returned = insertUserReturningRow(
            classLoader,
            executor,
            firstId + 1,
            43,
            "Bob"
        );

        assertNotNull(returned);
        assertEquals("Bob", component(returned, "name"));

        try (
            PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO users (id, code, name) VALUES (?, ?, ?)"
            )
        ) {
            statement.setLong(1, firstId + 2);
            statement.setInt(2, 44);
            statement.setString(3, "Carol");

            assertEquals(1, statement.executeUpdate());
        }
    }

    /**
     * Runs a migration directory end to end: PostgreSQL applies the same files
     * the compiler loads as its schema source, in file-name order, and the
     * generated code writes and reads the migrated tables through the renamed
     * table and its added column.
     *
     * <p>The insert whose {@code VALUES} list writes {@code NOW()} between its
     * placeholders binds the remaining columns in placeholder order, with the
     * generated enum and the two array columns among them, and returns the
     * generated key, so PostgreSQL stores the bound values and its own
     * timestamp.
     */
    @Test
    void shouldExecuteGeneratedCodeOverAMigratedSchemaAgainstPostgres() throws Exception {
        Path migrations = Files.createDirectories(tempDir.resolve("migrations"));

        Files.writeString(migrations.resolve("001_region.sql"), REGION_MIGRATION);
        Files.writeString(migrations.resolve("002_stage.sql"), STAGE_MIGRATION);
        Files.writeString(
            migrations.resolve("003_reshape_stage.sql"),
            RESHAPE_STAGE_MIGRATION
        );

        List<Path> migrationFiles;

        try (Stream<Path> files = Files.list(migrations)) {
            migrationFiles = files.sorted().toList();
        }

        for (Path migrationFile : migrationFiles) {
            execute(Files.readString(migrationFile));
        }

        Path classesDirectory = generateAndCompile(migrations, MIGRATED_QUERIES);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Object repository = newRepository(classLoader);

            Object region = repository
                .getClass()
                .getMethod("createRegion", String.class, String.class)
                .invoke(repository, "north", "North Side");

            assertNotNull(region);

            assertEquals(List.of("code", "title"), recordComponentNames(region));
            assertEquals("north", component(region, "code"));
            assertEquals("North Side", component(region, "title"));

            execute("""
                INSERT INTO stage (handle, setting, title, region)
                VALUES ('main-hall', 'indoor', 'Main Hall', 'north')
                """);

            Object stage = repository
                .getClass()
                .getMethod("getStage", String.class, String.class)
                .invoke(repository, "main-hall", "north");

            assertNotNull(stage);

            assertEquals(
                List.of("id", "handle", "title", "region", "openedAt"),
                recordComponentNames(stage)
            );

            assertEquals(
                List.of(
                    Integer.class,
                    String.class,
                    String.class,
                    String.class,
                    LocalDateTime.class
                ),
                recordComponentTypes(stage)
            );

            assertEquals(1, component(stage, "id"));
            assertEquals("main-hall", component(stage, "handle"));
            assertEquals("Main Hall", component(stage, "title"));
            assertEquals("north", component(stage, "region"));
            assertNotNull(component(stage, "openedAt"));

            Class<?> stageSetting = Class.forName(
                "generated.enums.StageSetting",
                true,
                classLoader
            );

            Object[] settings = stageSetting.getEnumConstants();

            Method createStageMethod = repository.getClass().getMethod(
                "createStage",
                String.class,
                String.class,
                String.class,
                stageSetting,
                List.class,
                List.class
            );

            assertEquals(
                List.of(
                    String.class,
                    String.class,
                    String.class,
                    stageSetting,
                    List.class,
                    List.class
                ),
                List.of(createStageMethod.getParameterTypes())
            );

            Object createdStageId = createStageMethod.invoke(
                repository,
                "west-wing",
                "West Wing",
                "north",
                settings[0],
                List.of(settings[1], settings[0]),
                List.of("seated", "historic")
            );

            assertEquals(Integer.class, createStageMethod.getReturnType());

            assertNotNull(createdStageId);

            try (
                Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet stored = statement.executeQuery(
                    "SELECT setting, past_settings, keywords, opened_at FROM stage WHERE id = "
                        + createdStageId
                )
            ) {
                assertTrue(stored.next());

                assertEquals("indoor", stored.getString("setting"));

                assertArrayEquals(
                    new String[] { "outdoor", "indoor" },
                    (Object[]) stored.getArray("past_settings").getArray()
                );

                assertArrayEquals(
                    new String[] { "seated", "historic" },
                    (Object[]) stored.getArray("keywords").getArray()
                );

                assertNotNull(stored.getTimestamp("opened_at"));
            }
        }
    }

    /**
     * Runs a history whose later statements reach the view recorded before
     * them against PostgreSQL 16: the {@code NULL} PostgreSQL returns for the
     * column whose {@code NOT NULL} was dropped is read through the earlier
     * view, that view's enum column reads as the constant of the generated
     * enum of the renamed type, and the {@code :optional} read of the view
     * created afterwards returns its one non-null value.
     */
    @Test
    void shouldReadAViewTheLaterStatementsReachAgainstPostgres() throws Exception {
        execute(JOURNAL_HISTORY);

        Path classesDirectory = generateAndCompile(JOURNAL_HISTORY, JOURNAL_QUERIES);

        execute("""
            INSERT INTO journal_entries (id, note, mood)
            VALUES (1, NULL, 'tense')
            """);

        try (URLClassLoader classLoader = classLoader(classesDirectory)) {
            Class<?> feeling = enumClass(classLoader, "JournalFeeling");

            Object repository = newRepository(classLoader);

            List<?> rows = assertInstanceOf(
                List.class,
                repository
                    .getClass()
                    .getMethod("listJournalEarly")
                    .invoke(repository)
            );

            assertEquals(1, rows.size());

            Object row = rows.get(0);

            assertEquals(List.of("id", "note", "mood"), recordComponentNames(row));
            assertEquals(1L, component(row, "id"));
            assertNull(component(row, "note"));
            assertEquals(constant(feeling, "TENSE"), component(row, "mood"));

            Optional<?> found = assertInstanceOf(
                Optional.class,
                repository
                    .getClass()
                    .getMethod("findJournalLaterId", Long.class)
                    .invoke(repository, 1L)
            );

            assertEquals(1L, found.orElseThrow());
        }
    }

    private Object insertUser(
        URLClassLoader classLoader,
        QueryExecutor executor,
        Long id,
        Integer code,
        String name
    ) throws Exception {
        Object repository = newRepository(classLoader, executor);

        return repository
            .getClass()
            .getMethod("insertUser", Long.class, Integer.class, String.class)
            .invoke(repository, id, code, name);
    }

    private Object insertUserReturningRow(
        URLClassLoader classLoader,
        QueryExecutor executor,
        Long id,
        Integer code,
        String name
    ) throws Exception {
        Object repository = newRepository(classLoader, executor);

        return repository
            .getClass()
            .getMethod("insertUserReturningRow", Long.class, Integer.class, String.class)
            .invoke(repository, id, code, name);
    }

    private List<Object> listUserNames(URLClassLoader classLoader) throws Exception {
        return listUserNames(classLoader, new JdbcQueryExecutor(dataSource));
    }

    private List<Object> listUserNames(
        URLClassLoader classLoader,
        QueryExecutor executor
    ) throws Exception {
        Object repository = newRepository(classLoader, executor);

        List<?> rows = (List<?>) repository
            .getClass()
            .getMethod("listUserNames")
            .invoke(repository);

        List<Object> names = new ArrayList<>();

        for (Object row : rows) {
            names.add(component(row, "name"));
        }

        return names;
    }

    /** Reads the {@code id} component of every row of a generated list result. */
    private List<Object> ids(Object rows) throws Exception {
        List<Object> ids = new ArrayList<>();

        for (Object row : (List<?>) rows) {
            ids.add(component(row, "id"));
        }

        return ids;
    }

    /** Reads the {@code name} component of every row of a generated list result. */
    private List<Object> names(Object rows) throws Exception {
        List<Object> names = new ArrayList<>();

        for (Object row : (List<?>) rows) {
            names.add(component(row, "name"));
        }

        return names;
    }

    private Path generateAndCompile(String queries) throws Exception {
        return generateAndCompile(SCHEMA, queries);
    }

    /**
     * Compiles the given schema snapshot and queries, then compiles every
     * generated Java file into an isolated temporary classes directory.
     */
    private Path generateAndCompile(String schema, String queries) throws Exception {
        Path schemaFile = tempDir.resolve("schema.sql");

        Files.writeString(schemaFile, schema);

        return generateAndCompile(schemaFile, queries);
    }

    /**
     * Compiles the queries against the configured schema path, which is either
     * one schema file or a directory of migration files, then compiles every
     * generated Java file into an isolated temporary classes directory.
     */
    private Path generateAndCompile(Path schemaPath, String queries) throws Exception {
        Path queriesFile = tempDir.resolve("queries.sql");
        Path generatedDirectory = tempDir.resolve("generated");
        Path classesDirectory = tempDir.resolve("classes");

        Files.writeString(queriesFile, queries);

        Config config = new Config(
            List.of(
                new SqlConfig(
                    GROUP,
                    schemaPath.toString(),
                    queriesFile.toString()
                )
            ),
            new JavaConfig(
                generatedDirectory.toString(),
                "generated"
            )
        );

        new SqlcjCompiler().compile(config, tempDir.resolve("sqlcj.yaml"));

        Files.createDirectories(classesDirectory);

        JavaCompiler compilerApi = ToolProvider.getSystemJavaCompiler();

        assertNotNull(compilerApi);

        List<String> arguments = new ArrayList<>(
            List.of(
                "-classpath",
                System.getProperty("java.class.path"),
                "-d",
                classesDirectory.toString()
            )
        );

        try (Stream<Path> generatedFiles = Files.walk(generatedDirectory.resolve("generated"))) {
            generatedFiles
                .filter(Files::isRegularFile)
                .map(Path::toString)
                .filter(path -> path.endsWith(".java"))
                .sorted()
                .forEach(arguments::add);
        }

        int compilationResult = compilerApi.run(
            null,
            null,
            null,
            arguments.toArray(new String[0])
        );

        assertEquals(0, compilationResult);

        return classesDirectory;
    }

    private URLClassLoader classLoader(Path classesDirectory) throws Exception {
        return new URLClassLoader(
            new URL[] { classesDirectory.toUri().toURL() },
            getClass().getClassLoader()
        );
    }

    private Object newRepository(URLClassLoader classLoader) throws Exception {
        return newRepository(classLoader, new JdbcQueryExecutor(dataSource));
    }

    private Object newRepository(
        URLClassLoader classLoader,
        QueryExecutor executor
    ) throws Exception {
        Class<?> generatedClass = Class.forName(
            "generated.repositories." + GROUP + "Repository",
            true,
            classLoader
        );

        Constructor<?> constructor = generatedClass.getConstructor(QueryExecutor.class);

        return constructor.newInstance(executor);
    }

    /** The labels of one enum type in PostgreSQL's own sort order. */
    private List<Object> enumLabels(String typeName) throws Exception {
        List<Object> labels = new ArrayList<>();

        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement();
            ResultSet resultSet = statement.executeQuery(
                "SELECT enumlabel FROM pg_enum WHERE enumtypid = '%s'::regtype ORDER BY enumsortorder"
                    .formatted(typeName)
            )
        ) {
            while (resultSet.next()) {
                labels.add(resultSet.getString(1));
            }
        }

        return labels;
    }

    private void execute(String sql) throws Exception {
        try (
            Connection connection = dataSource.getConnection();
            Statement statement = connection.createStatement()
        ) {
            statement.execute(sql);
        }
    }

    private List<String> recordComponentNames(Object record) {
        return Arrays.stream(record.getClass().getRecordComponents())
            .map(RecordComponent::getName)
            .toList();
    }

    private List<Class<?>> recordComponentTypes(Object record) {
        return Arrays.stream(record.getClass().getRecordComponents())
            .<Class<?>>map(RecordComponent::getType)
            .toList();
    }

    private Object component(Object record, String componentName) throws Exception {
        return record
            .getClass()
            .getMethod(componentName)
            .invoke(record);
    }

    /**
     * An error a transaction callback of these tests throws, distinct from an
     * assertion failure.
     */
    private static final class CallbackError extends Error {
    }
}
