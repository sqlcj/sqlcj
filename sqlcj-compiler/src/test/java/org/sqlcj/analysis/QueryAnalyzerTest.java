package org.sqlcj.analysis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.sqlcj.parser.Query;
import org.sqlcj.parser.QueryType;
import org.sqlcj.pgparser.nodes.ResTarget;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.schema.Column;
import org.sqlcj.schema.ColumnType;
import org.sqlcj.schema.DomainType;
import org.sqlcj.schema.EnumType;
import org.sqlcj.schema.OverriddenColumn;
import org.sqlcj.schema.OverriddenDomain;
import org.sqlcj.schema.OverriddenType;
import org.sqlcj.schema.OverrideTarget;
import org.sqlcj.schema.Schema;
import org.sqlcj.schema.Table;
import org.sqlcj.schema.View;
import org.sqlcj.schema.parser.DdlSchemaParser;
import org.sqlcj.sql.NodeWalk;
import org.sqlcj.sql.ParsedSql;
import org.sqlcj.sql.SqlParseException;
import org.sqlcj.sql.SqlParser;
import org.sqlcj.type.TypeOverride;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryAnalyzerTest {

    private static final Schema schema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("active", ColumnType.BOOLEAN, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code stages} table carries a column of each declared
     * enum type, beside a text column.
     */
    private static final Schema enumSchema = new Schema(
        List.of(
            new Table(
                "stages",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("setting", ColumnType.ENUM, false, null, "stage_setting"),
                    new Column("state", ColumnType.ENUM, true, null, "shelf_state"),
                    new Column("handle", ColumnType.TEXT, true)
                ),
                List.of()
            )
        ),
        List.of(
            new EnumType("stage_setting", List.of("indoor", "outdoor")),
            new EnumType("shelf_state", List.of("stocked"))
        )
    );

    /**
     * A schema whose {@code stages} table carries a one-dimensional array of a
     * mapped scalar type and of a declared enum type, beside the scalar columns
     * of the same types.
     */
    private static final Schema arraySchema = new Schema(
        List.of(
            new Table(
                "stages",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("tags", ColumnType.VARCHAR, true, null, null, true),
                    new Column("scores", ColumnType.INTEGER, false, null, null, true),
                    new Column(
                        "past_settings",
                        ColumnType.ENUM,
                        true,
                        null,
                        "stage_setting",
                        true
                    ),
                    new Column("setting", ColumnType.ENUM, false, null, "stage_setting"),
                    new Column("handle", ColumnType.TEXT, true)
                ),
                List.of()
            )
        ),
        List.of(new EnumType("stage_setting", List.of("indoor", "outdoor")))
    );

    /**
     * A schema whose {@code users} table carries two columns of one type, a
     * blank-padded character column, an enum column, and a column of every kind
     * an array parameter cannot carry, for the list predicate.
     */
    private static final Schema anyListSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("parent_id", ColumnType.BIGINT, true),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("code", ColumnType.VARCHAR, true, null, null, false, true),
                    new Column("role", ColumnType.ENUM, true, null, "user_role"),
                    new Column("tags", ColumnType.VARCHAR, true, null, null, true),
                    new Column("avatar", ColumnType.BYTEA, true),
                    new Column("payload", ColumnType.JSON, true),
                    new Column("document", ColumnType.JSONB, true)
                ),
                List.of()
            )
        ),
        List.of(new EnumType("user_role", List.of("admin", "member")))
    );

    /** A schema with both text column types, for the text predicate forms. */
    private static final Schema predicateSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("bio", ColumnType.TEXT, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code probes} table carries the integer, text, and
     * {@code JSONB} columns the distinct, regular-expression-match, and JSON
     * text predicates type a placeholder from.
     */
    private static final Schema operatorSchema = new Schema(
        List.of(
            new Table(
                "probes",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("n", ColumnType.INTEGER, true),
                    new Column("name", ColumnType.TEXT, true),
                    new Column("meta", ColumnType.JSONB, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code users} table carries one column of every kind a
     * projected aggregate reads: each scalar type {@code SUM} and {@code AVG}
     * are defined for, the orderable text, temporal, enum, array, and
     * blank-padded columns {@code MIN} and {@code MAX} take, each scalar type
     * they are not defined for, and the {@code tags} column the parser
     * recorded without a mapped type.
     */
    private static final Schema aggregateSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("score", ColumnType.SMALLINT, true),
                    new Column("visits", ColumnType.INTEGER, false),
                    new Column("balance", ColumnType.DECIMAL, true),
                    new Column("ratio", ColumnType.REAL, true),
                    new Column("weight", ColumnType.DOUBLE_PRECISION, true),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("bio", ColumnType.TEXT, true),
                    new Column("created_at", ColumnType.TIMESTAMP, true),
                    new Column("code", ColumnType.VARCHAR, true, null, null, false, true),
                    new Column("role", ColumnType.ENUM, true, null, "user_role"),
                    new Column("labels", ColumnType.VARCHAR, true, null, null, true),
                    new Column("active", ColumnType.BOOLEAN, true),
                    new Column("external_id", ColumnType.UUID, true),
                    new Column("avatar", ColumnType.BYTEA, true),
                    new Column("payload", ColumnType.JSON, true),
                    new Column("document", ColumnType.JSONB, true),
                    new Column("tags", null, true, "JSONB[]")
                ),
                List.of()
            )
        ),
        List.of(new EnumType("user_role", List.of("admin", "member")))
    );

    /**
     * A schema whose {@code events} table carries one column of every kind a
     * catalogue function reads: the text, temporal, and numeric columns its
     * arguments take, each as a non-null and as a nullable column where both
     * are read, the enum and array columns a common type keeps, and the
     * {@code tags} column the parser recorded without a mapped type.
     *
     * <p>It also carries the {@code bytea} column {@code length} and {@code md5}
     * measure, the {@code time} column {@code extract} reads a field of, the
     * {@code cidr} column {@code nullif} compares none of, and the {@code NOT
     * NULL} array column {@code cardinality} counts the elements of.
     */
    private static final Schema catalogueSchema = new Schema(
        List.of(
            new Table(
                "events",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("label", ColumnType.TEXT, false),
                    new Column("note", ColumnType.TEXT, true),
                    new Column("nickname", ColumnType.VARCHAR, true),
                    new Column("code", ColumnType.VARCHAR, true, null, null, false, true),
                    new Column("handle", ColumnType.CITEXT, true),
                    new Column("score", ColumnType.SMALLINT, true),
                    new Column("visits", ColumnType.INTEGER, false),
                    new Column("total", ColumnType.BIGINT, true),
                    new Column("amount", ColumnType.DECIMAL, true),
                    new Column("ratio", ColumnType.REAL, true),
                    new Column("weight", ColumnType.DOUBLE_PRECISION, true),
                    new Column("at_day", ColumnType.DATE, true),
                    new Column("at_local", ColumnType.TIMESTAMP, true),
                    new Column("at_zoned", ColumnType.TIMESTAMP_WITH_TIME_ZONE, false),
                    new Column("at_time", ColumnType.TIME, true),
                    new Column("span", ColumnType.INTERVAL, true),
                    new Column("active", ColumnType.BOOLEAN, true),
                    new Column("avatar", ColumnType.BYTEA, true),
                    new Column("network", ColumnType.CIDR, true),
                    new Column("payload", ColumnType.JSON, true),
                    new Column("document", ColumnType.JSONB, true),
                    new Column("state", ColumnType.ENUM, true, null, "event_state"),
                    new Column("labels", ColumnType.VARCHAR, true, null, null, true),
                    new Column("topics", ColumnType.TEXT, false, null, null, true),
                    new Column("tags", null, true, "JSONB[]")
                ),
                List.of()
            )
        ),
        List.of(new EnumType("event_state", List.of("open", "closed")))
    );

    /**
     * A schema whose {@code items} table carries one {@code NOT NULL} and one
     * nullable column of every type a projected boolean expression is written
     * over: the numeric, text, boolean, JSONB, and array columns of its
     * operands, beside the remaining columns of PostgreSQL's text category, the
     * temporal and enum columns a {@code CASE} resolves one type over, and the
     * {@code bytea} column no such rule types.
     *
     * <p>It also carries the {@code json} column a {@code jsonb} element access
     * reads none of, the integer, enum, and blank-padded array columns an
     * {@code unnest} and an array-compared placeholder take their element type
     * from, and the {@code docs} column the parser recorded without a mapped
     * type.
     */
    private static final Schema expressionSchema = new Schema(
        List.of(
            new Table(
                "items",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("label", ColumnType.TEXT, false),
                    new Column("note", ColumnType.TEXT, true),
                    new Column("name", ColumnType.VARCHAR, false),
                    new Column("code", ColumnType.VARCHAR, true),
                    new Column("pad", ColumnType.VARCHAR, false, null, null, false, true),
                    new Column("handle", ColumnType.CITEXT, false),
                    new Column("nickname", ColumnType.CITEXT, true),
                    new Column("score", ColumnType.INTEGER, false),
                    new Column("rating", ColumnType.INTEGER, true),
                    new Column("active", ColumnType.BOOLEAN, false),
                    new Column("flagged", ColumnType.BOOLEAN, true),
                    new Column("at_day", ColumnType.DATE, true),
                    new Column("at_zoned", ColumnType.TIMESTAMP_WITH_TIME_ZONE, true),
                    new Column("status", ColumnType.ENUM, true, null, "item_status"),
                    new Column("avatar", ColumnType.BYTEA, true),
                    new Column("document", ColumnType.JSONB, false),
                    new Column("extra", ColumnType.JSONB, true),
                    new Column("payload", ColumnType.JSON, true),
                    new Column("tags", ColumnType.TEXT, false, null, null, true),
                    new Column("topics", ColumnType.TEXT, false, null, null, true),
                    new Column("labels", ColumnType.TEXT, true, null, null, true),
                    new Column("ranks", ColumnType.INTEGER, true, null, null, true),
                    new Column("states", ColumnType.ENUM, true, null, "item_status", true),
                    new Column("pads", ColumnType.VARCHAR, true, null, null, true, true),
                    new Column("docs", null, true, "JSONB[]")
                ),
                List.of()
            )
        ),
        List.of(new EnumType("item_status", List.of("happy", "sad")))
    );

    /**
     * A schema whose {@code tags} column the parser recorded without a mapped
     * type, beside the supported columns of the same table.
     */
    private static final Schema unsupportedTypeSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("tags", null, true, "JSONB[]")
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code users} table carries the columns a non-binding
     * write value targets beside the bound ones.
     */
    private static final Schema writeSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("nickname", ColumnType.VARCHAR, true),
                    new Column("bio", ColumnType.TEXT, true),
                    new Column("active", ColumnType.BOOLEAN, true),
                    new Column("version", ColumnType.INTEGER, false),
                    new Column("updated_at", ColumnType.TIMESTAMP, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code memberships} table is written from several
     * {@code VALUES} rows and from the rows of the {@code invitations} and
     * {@code users} tables. {@code invitations} carries exactly the two columns
     * a wildcard item expands to, and {@code labels} is the array column a
     * subscripted target writes one element of.
     */
    private static final Schema insertSourceSchema = new Schema(
        List.of(
            new Table(
                "memberships",
                List.of(
                    new Column("project_id", ColumnType.BIGINT, false),
                    new Column("user_id", ColumnType.BIGINT, false),
                    new Column("role", ColumnType.VARCHAR, true),
                    new Column("labels", ColumnType.VARCHAR, true, null, null, true)
                ),
                List.of()
            ),
            new Table(
                "invitations",
                List.of(
                    new Column("project_id", ColumnType.BIGINT, false),
                    new Column("user_id", ColumnType.BIGINT, false)
                ),
                List.of()
            ),
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("active", ColumnType.BOOLEAN, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code users} table carries the text and {@code JSONB}
     * columns the untyped-placeholder diagnostics read around a placeholder.
     */
    private static final Schema untypedSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("email", ColumnType.TEXT, true),
                    new Column("metadata", ColumnType.JSONB, true)
                ),
                List.of()
            )
        )
    );

    /**
     * The schema of a query group that models {@code billing} rather than
     * {@code public}, whose {@code invoices} table carries a column of the enum
     * type that schema declares.
     */
    private static final Schema billingSchema = new Schema(
        List.of(
            new Table(
                "invoices",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("state", ColumnType.ENUM, false, null, "invoice_state")
                ),
                List.of()
            )
        ),
        List.of(new EnumType("invoice_state", List.of("draft", "sent"))),
        List.of(),
        List.of(),
        "billing"
    );

    private static final Schema joinSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true)
                ),
                List.of()
            ),
            new Table(
                "profiles",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("user_id", ColumnType.BIGINT, false),
                    new Column("nickname", ColumnType.VARCHAR, true)
                ),
                List.of()
            ),
            new Table(
                "orders",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("user_id", ColumnType.BIGINT, false),
                    new Column("total", ColumnType.DECIMAL, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code orders} rows name the {@code customers} row they
     * belong to, which is the shape a column added to {@code orders} would
     * otherwise shift the email of.
     */
    private static final Schema probeSchema = new Schema(
        List.of(
            new Table(
                "orders",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("customer_id", ColumnType.BIGINT, false),
                    new Column("total", ColumnType.DECIMAL, true)
                ),
                List.of()
            ),
            new Table(
                "customers",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("email", ColumnType.VARCHAR, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose names PostgreSQL stores differently from the names sqlcj
     * knows them by: {@code Items} and {@code Mixed} were declared undelimited,
     * so PostgreSQL folded them to {@code items} and {@code mixed}, while {@code Delimited}, {@code two words},
     * and {@code select} were declared delimited, so PostgreSQL stores each of
     * them as it is written.
     */
    private static final Schema foldingSchema = new Schema(
        List.of(
            new Table(
                "Items",
                List.of(
                    new Column(
                        "Mixed",
                        ColumnType.BIGINT,
                        false,
                        null,
                        null,
                        false,
                        false,
                        "mixed"
                    ),
                    new Column(
                        "Delimited",
                        ColumnType.VARCHAR,
                        true,
                        null,
                        null,
                        false,
                        false,
                        "Delimited"
                    ),
                    new Column(
                        "two words",
                        ColumnType.VARCHAR,
                        true,
                        null,
                        null,
                        false,
                        false,
                        "two words"
                    ),
                    new Column(
                        "select",
                        ColumnType.BOOLEAN,
                        true,
                        null,
                        null,
                        false,
                        false,
                        "select"
                    )
                ),
                List.of(),
                null,
                "items"
            )
        )
    );

    /**
     * The schema the recorded views of {@link #viewSchema} were created
     * against: one {@code users} table, before the column a later statement
     * added to it.
     */
    private static final Schema viewBaseSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true)
                ),
                List.of()
            )
        )
    );

    /**
     * The schema a view over a view was created against, which records the
     * view that one reads.
     */
    private static final Schema viewOverViewSchema = new Schema(
        viewBaseSchema.tables(),
        List.of(),
        List.of(),
        List.of(view("listed", "SELECT id, name FROM users", List.of("ident", "label")))
    );

    /**
     * A schema whose {@code users} table carries a column added after its
     * views were created, and that records a view of each shape the analyzer
     * resolves: a plain view, a materialized view, a view of the name of the
     * modeled table, a {@code SELECT *} view, a view with a column list, a
     * view over a view, and the views whose queries sqlcj cannot analyze.
     */
    private static final Schema viewSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("email", ColumnType.TEXT, true)
                ),
                List.of()
            )
        ),
        List.of(),
        List.of(),
        List.of(
            view("active_users", "SELECT id, name FROM users"),
            new View(
                "user_totals",
                true,
                "SELECT count(id) AS total FROM users",
                List.of(),
                viewBaseSchema,
                false
            ),
            view("users", "SELECT id FROM users"),
            view("star_users", "SELECT * FROM users"),
            view("listed", "SELECT id, name FROM users", List.of("ident", "label")),
            new View(
                "over_view",
                false,
                "SELECT ident, label FROM listed",
                List.of(),
                viewOverViewSchema,
                false
            ),
            view("unreadable_view", "SELEC id FROM users"),
            view("table_command_view", "TABLE users"),
            view("nested_table_command_view", "SELECT * FROM (TABLE users) s"),
            view("missing_column_view", "SELECT nickname FROM users"),
            view("placeholder_view", "SELECT id FROM users WHERE id = $1"),
            view("long_list_view", "SELECT id, name FROM users", List.of("a", "b", "c")),
            new View(
                "recursive_view",
                false,
                "SELECT id FROM users",
                List.of("id"),
                viewBaseSchema,
                true
            )
        )
    );

    /**
     * The schema a view of an enum column was recorded against, whose enum
     * type two later statements renamed.
     */
    private static final Schema moodViewSchema = new Schema(
        List.of(
            new Table(
                "moods",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("state", ColumnType.ENUM, false, null, "mood")
                ),
                List.of()
            )
        ),
        List.of(new EnumType("mood", List.of("calm", "tense")))
    );

    /**
     * A schema recording the views that later statements of its own history
     * reached: one marked by a later {@code DROP NOT NULL} and one whose enum
     * type two later renames left under a third name.
     */
    private static final Schema reachedViewSchema = new Schema(
        viewBaseSchema.tables(),
        List.of(new EnumType("emotion", List.of("calm", "tense"))),
        List.of(),
        List.of(
            new View(
                "nullable_users",
                false,
                "SELECT id, name FROM users",
                List.of(),
                viewBaseSchema,
                false,
                true,
                List.of(),
                "nullable_users"
            ),
            new View(
                "mood_states",
                false,
                "SELECT id, state FROM moods",
                List.of(),
                moodViewSchema,
                false,
                false,
                List.of(
                    new View.EnumRename("mood", "feeling"),
                    new View.EnumRename("feeling", "emotion")
                ),
                "mood_states"
            )
        )
    );

    /** One recorded view of {@link #viewBaseSchema} without a column list. */
    private static View view(String name, String query) {
        return view(name, query, List.of());
    }

    /** One recorded view of {@link #viewBaseSchema}. */
    private static View view(String name, String query, List<String> columnNames) {
        return new View(name, false, query, columnNames, viewBaseSchema, false);
    }

    /**
     * A schema whose tables share join column names of several types and
     * nullability: {@code tasks} and {@code counters} share
     * {@code project_id}, which is wider on the {@code tasks} side,
     * {@code owner_id}, which only {@code counters} declares nullable, and
     * {@code sprint_id}, which both declare nullable; {@code sprints} shares
     * {@code project_id} with both; {@code labels} declares it as text, which
     * resolves with neither; {@code projects} shares {@code id} with
     * {@code tasks} and {@code organization_id} with {@code memberships}; and
     * {@code memberships} shares no name with {@code labels} at all.
     * {@code task_snapshots} takes the columns a wildcard of a merging group
     * selects.
     */
    private static final Schema mergeSchema = new Schema(
        List.of(
            new Table(
                "tasks",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("project_id", ColumnType.BIGINT, true),
                    new Column("owner_id", ColumnType.BIGINT, false),
                    new Column("sprint_id", ColumnType.BIGINT, true),
                    new Column("title", ColumnType.VARCHAR, false)
                ),
                List.of()
            ),
            new Table(
                "counters",
                List.of(
                    new Column("project_id", ColumnType.INTEGER, false),
                    new Column("owner_id", ColumnType.BIGINT, true),
                    new Column("sprint_id", ColumnType.BIGINT, true),
                    new Column("total", ColumnType.INTEGER, true)
                ),
                List.of()
            ),
            new Table(
                "sprints",
                List.of(
                    new Column("project_id", ColumnType.BIGINT, false),
                    new Column("sprint_name", ColumnType.VARCHAR, true)
                ),
                List.of()
            ),
            new Table(
                "labels",
                List.of(
                    new Column("project_id", ColumnType.TEXT, false),
                    new Column("label", ColumnType.TEXT, true)
                ),
                List.of()
            ),
            new Table(
                "projects",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("organization_id", ColumnType.BIGINT, false),
                    new Column("name", ColumnType.VARCHAR, true)
                ),
                List.of()
            ),
            new Table(
                "memberships",
                List.of(
                    new Column("organization_id", ColumnType.BIGINT, false),
                    new Column("user_id", ColumnType.BIGINT, false),
                    new Column("role", ColumnType.VARCHAR, true)
                ),
                List.of()
            ),
            new Table(
                "task_snapshots",
                List.of(
                    new Column("project_id", ColumnType.BIGINT, true),
                    new Column("owner_id", ColumnType.BIGINT, true),
                    new Column("sprint_id", ColumnType.BIGINT, true),
                    new Column("id", ColumnType.BIGINT, true),
                    new Column("title", ColumnType.VARCHAR, true),
                    new Column("total", ColumnType.INTEGER, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code users} table carries one column of every type a set
     * operation resolves — a nullable and a non-null column of one type, each
     * scalar type, a blank-padded character column, two declared enum types,
     * and an array of a scalar and of an enum type — beside the
     * {@code profiles} table, whose complete row a branch returns.
     */
    private static final Schema setOperationSchema = new Schema(
        List.of(
            new Table(
                "users",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("parent_id", ColumnType.BIGINT, true),
                    new Column("score", ColumnType.SMALLINT, true),
                    new Column("visits", ColumnType.INTEGER, true),
                    new Column("balance", ColumnType.DECIMAL, true),
                    new Column("ratio", ColumnType.REAL, true),
                    new Column("weight", ColumnType.DOUBLE_PRECISION, true),
                    new Column("name", ColumnType.VARCHAR, true),
                    new Column("bio", ColumnType.TEXT, true),
                    new Column("code", ColumnType.VARCHAR, true, null, null, false, true),
                    new Column("birth_date", ColumnType.DATE, true),
                    new Column("opened_at", ColumnType.TIME, true),
                    new Column("created_at", ColumnType.TIMESTAMP, true),
                    new Column("updated_at", ColumnType.TIMESTAMP_WITH_TIME_ZONE, true),
                    new Column("active", ColumnType.BOOLEAN, true),
                    new Column("external_id", ColumnType.UUID, true),
                    new Column("avatar", ColumnType.BYTEA, true),
                    new Column("payload", ColumnType.JSON, true),
                    new Column("document", ColumnType.JSONB, true),
                    new Column("role", ColumnType.ENUM, true, null, "user_role"),
                    new Column("state", ColumnType.ENUM, true, null, "user_state"),
                    new Column("past_roles", ColumnType.ENUM, true, null, "user_role", true),
                    new Column("labels", ColumnType.VARCHAR, true, null, null, true),
                    new Column("scores", ColumnType.INTEGER, true, null, null, true)
                ),
                List.of()
            ),
            new Table(
                "profiles",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("user_id", ColumnType.BIGINT, false),
                    new Column("nickname", ColumnType.VARCHAR, true)
                ),
                List.of()
            )
        ),
        List.of(
            new EnumType("user_role", List.of("admin", "member")),
            new EnumType("user_state", List.of("active", "retired"))
        )
    );

    /**
     * A schema whose {@code hosts} table carries a scalar column of
     * {@code citext} and of each network address type, an array of the two of
     * them the typing tests read, and a text column, beside an {@code aliases}
     * table whose {@code handle} is another {@code citext} and whose
     * {@code address} is text, for a merged join column of each kind.
     */
    private static final Schema networkSchema = new Schema(
        List.of(
            new Table(
                "hosts",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("handle", ColumnType.CITEXT, true),
                    new Column("address", ColumnType.INET, true),
                    new Column("network", ColumnType.CIDR, true),
                    new Column("mac", ColumnType.MACADDR, true),
                    new Column("mac8", ColumnType.MACADDR8, true),
                    new Column("handles", ColumnType.CITEXT, true, null, null, true),
                    new Column("addresses", ColumnType.INET, true, null, null, true),
                    new Column("bio", ColumnType.TEXT, true)
                ),
                List.of()
            ),
            new Table(
                "aliases",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("handle", ColumnType.CITEXT, true),
                    new Column("address", ColumnType.TEXT, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code durations} table carries a scalar and a
     * one-dimensional array {@code INTERVAL} column, beside the timestamp
     * column an interval is subtracted from, for the interval typing tests.
     */
    private static final Schema intervalSchema = new Schema(
        List.of(
            new Table(
                "durations",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("age", ColumnType.INTERVAL, true),
                    new Column("ages", ColumnType.INTERVAL, true, null, null, true),
                    new Column("created_at", ColumnType.TIMESTAMP, true)
                ),
                List.of()
            )
        )
    );

    /**
     * A schema whose {@code contacts} table carries a column of a domain over
     * {@code citext} and one of a domain over the unmapped {@code money},
     * which the parser recorded with its declared type, beside the domains a
     * cast may name: one over {@code citext}, one over {@code integer}, and
     * one over {@code money}.
     */
    private static final Schema domainSchema = new Schema(
        List.of(
            new Table(
                "contacts",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("email", ColumnType.CITEXT, false),
                    new Column("amount", null, true, "PRICE")
                ),
                List.of()
            )
        ),
        List.of(),
        List.of(
            new DomainType("email_address", ColumnType.CITEXT, null, false, false),
            new DomainType("positive", ColumnType.INTEGER, null, false, false),
            new DomainType("price", null, null, false, false)
        )
    );

    /**
     * A schema whose {@code events} table carries a column named with a word
     * the SQL parser reads as a date unit and two it reserves, each of which
     * PostgreSQL accepts unquoted. The {@code prior} column is JSONB, so a
     * key-existence test can be written over it.
     */
    private static final Schema keywordNameSchema = new Schema(
        List.of(
            new Table(
                "events",
                List.of(
                    new Column("id", ColumnType.BIGINT, false),
                    new Column("day", ColumnType.DATE, false),
                    new Column("settings", ColumnType.TEXT, true),
                    new Column("prior", ColumnType.JSONB, true)
                ),
                List.of()
            )
        )
    );

    /**
     * One SQL parser reads every source of this test and is closed when the
     * test class is done, as one compilation run shares one parser.
     */
    private static final SqlParser PARSER = new SqlParser();

    private final QueryAnalyzer analyzer = new QueryAnalyzer(PARSER);

    @AfterAll
    static void closeParser() {
        PARSER.close();
    }

    /**
     * A query form PostgreSQL's own grammar does not read fails with
     * PostgreSQL's own message before the analysis reads it at all. Each of
     * these forms was rejected by the analysis while the compiler read its own
     * parse tree: a
     * join qualifier of another dialect, a join written without its condition,
     * {@code MINUS} at any depth, a multi-table {@code UPDATE} and a joined
     * {@code DELETE}, an aliased {@code RETURNING *}, an insert row source
     * outside the subset, {@code COUNT(DISTINCT *)} and {@code COUNT(ALL *)},
     * {@code IGNORE NULLS}, a list predicate outside the shape this subset
     * reads, MySQL's two-value {@code LIMIT}, a cast in the count of
     * {@code FETCH FIRST}, which PostgreSQL takes parenthesized, a
     * {@code FLOAT} precision PostgreSQL rejects, and an {@code EXISTS} of a
     * {@code ?}, which reads no further with that {@code ?} written as a
     * parameter either, because {@code EXISTS} takes a parenthesized subquery.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT u.id FROM users u NATURAL CROSS JOIN profiles p"
                + "|syntax error at or near \"CROSS\"",
            "SELECT u.id FROM users u CROSS JOIN profiles p USING (user_id)"
                + "|syntax error at or near \"USING\"",
            "SELECT u.id FROM users u NATURAL JOIN profiles p ON p.user_id = u.id"
                + "|syntax error at or near \"ON\"",
            "SELECT u.id FROM users u NATURAL LEFT JOIN profiles p ON p.user_id = u.id"
                + "|syntax error at or near \"ON\"",
            "SELECT u.id FROM users u NATURAL JOIN profiles p USING (user_id)"
                + "|syntax error at or near \"USING\"",
            "SELECT u.id FROM users u CROSS JOIN profiles p ON p.user_id = u.id"
                + "|syntax error at or near \"ON\"",
            "SELECT u.id FROM users u OUTER JOIN profiles p ON p.user_id = u.id"
                + "|syntax error at or near \"OUTER\"",
            "SELECT u.id FROM users u LEFT SEMI JOIN profiles p ON p.user_id = u.id"
                + "|syntax error at or near \"SEMI\"",
            "SELECT u.id FROM users u APPLY profiles p"
                + "|syntax error at or near \"APPLY\"",
            "SELECT u.id FROM users u CROSS APPLY profiles p"
                + "|syntax error at or near \"APPLY\"",
            "SELECT u.id FROM users u GLOBAL JOIN profiles p ON p.user_id = u.id"
                + "|syntax error at or near \"GLOBAL\"",
            "SELECT u.id FROM users u STRAIGHT_JOIN profiles p ON p.user_id = u.id"
                + "|syntax error at or near \"STRAIGHT_JOIN\"",
            "SELECT u.id FROM users u JOIN profiles p|syntax error at end of input",
            "SELECT u.id FROM users u LEFT JOIN profiles p|syntax error at end of input",
            "SELECT u.id FROM users u RIGHT JOIN profiles p|syntax error at end of input",
            "SELECT u.id FROM users u FULL JOIN profiles p|syntax error at end of input",
            "SELECT id FROM users MINUS SELECT id FROM profiles"
                + "|syntax error at or near \"SELECT\"",
            "WITH RECURSIVE tree AS (SELECT id FROM users MINUS SELECT parent_id FROM users"
                + " UNION ALL SELECT t.id FROM tree t) SELECT id FROM tree"
                + "|syntax error at or near \"SELECT\"",
            "SELECT s.id FROM (SELECT id FROM users MINUS SELECT parent_id FROM users) s"
                + "|syntax error at or near \"SELECT\"",
            "SELECT id FROM users"
                + " WHERE EXISTS (SELECT 1 FROM profiles MINUS SELECT 1 FROM profiles)"
                + "|syntax error at or near \"SELECT\"",
            "UPDATE users, profiles SET name = $2 WHERE users.id = $1 RETURNING id"
                + "|syntax error at or near \",\"",
            "UPDATE users u JOIN profiles p ON p.user_id = u.id SET name = $2 RETURNING u.id"
                + "|syntax error at or near \"JOIN\"",
            "DELETE users FROM users JOIN profiles ON profiles.user_id = users.id"
                + " WHERE users.id = $1 RETURNING id"
                + "|syntax error at or near \"users\"",
            "INSERT INTO users (id) VALUES ($1) RETURNING * AS x"
                + "|syntax error at or near \"AS\"",
            "INSERT INTO users (id) VALUES ($1) RETURNING * x"
                + "|syntax error at or near \"x\"",
            "INSERT INTO memberships (project_id) VALUES ROW(1)"
                + "|syntax error at or near \"ROW\"",
            "INSERT INTO memberships (project_id) VALUES (1), 2"
                + "|syntax error at or near \"2\"",
            "INSERT INTO memberships (project_id) DEFAULT VALUES"
                + "|syntax error at or near \"DEFAULT\"",
            "SELECT COUNT(DISTINCT *) AS n FROM users|syntax error at or near \"*\"",
            "SELECT COUNT(ALL *) AS n FROM users|syntax error at or near \"*\"",
            "SELECT COUNT(DISTINCT *) FILTER (WHERE id > 1) AS n FROM users"
                + "|syntax error at or near \"*\"",
            "SELECT lag(label) IGNORE NULLS OVER (ORDER BY id) AS n FROM events"
                + "|syntax error at or near \"NULLS\"",
            "SELECT id FROM users WHERE ANY($1) = id|syntax error at or near \"ANY\"",
            "SELECT id FROM users WHERE id = ANY(DISTINCT $1)"
                + "|syntax error at or near \"DISTINCT\"",
            "SELECT id FROM users WHERE id = ANY($1 ORDER BY id)"
                + "|syntax error at or near \"ORDER\"",
            "SELECT id FROM users ORDER BY id LIMIT 5, $1"
                + "|LIMIT #,# syntax is not supported",
            "SELECT id FROM users ORDER BY id LIMIT $1, $2"
                + "|LIMIT #,# syntax is not supported",
            "SELECT id FROM users ORDER BY id FETCH FIRST :pageSize::int ROWS ONLY"
                + "|syntax error at or near \"::\"",
            "SELECT id FROM users ORDER BY id FETCH FIRST $1::int ROWS ONLY"
                + "|syntax error at or near \"::\"",
            "SELECT id FROM users WHERE id = :value::float(54)"
                + "|precision for type float must be less than 54 bits",
            "SELECT exists ? FROM users|syntax error at or near \"FROM\""
        }
    )
    void shouldRejectAQueryFormPostgresqlDoesNotRead(String sql, String reason) {
        SqlParseException exception = assertThrows(
            SqlParseException.class,
            () -> PARSER.parse(sql)
        );

        assertEquals(reason, exception.getMessage());
    }

    @Test
    void shouldAnalyzeSelectWithoutParameters() {
        Query query = new Query(
            "ListUsers",
            QueryType.MANY,
            """
                SELECT *
                FROM users;
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());
        QueryModel model = analyzer.analyze(query, parsedSql, schema);

        assertEquals("ListUsers", model.name());
        assertEquals(QueryType.MANY, model.type());
        assertEquals("users", model.table());
        assertTrue(model.parameters().isEmpty());
    }

    /**
     * The model carries what documents the generated method: the query's
     * comment lines, its SQL as the source writes it, and its header line.
     */
    @Test
    void shouldCarryTheCommentWrittenSqlAndLineOfTheQuery() {
        String writtenSql = "SELECT *\n  FROM users;";

        Query query = new Query(
            "ListUsers",
            QueryType.MANY,
            "SELECT *\nFROM users;",
            12,
            List.of("Lists every user.", ""),
            writtenSql
        );

        QueryModel model = analyzer.analyze(query, PARSER.parse(query.sql()), schema);

        assertEquals(List.of("Lists every user.", ""), model.comment());
        assertEquals(writtenSql, model.writtenSql());
        assertEquals(12, model.line());
    }

    /**
     * The analyzed model carries the placeholder of each logical parameter as
     * the query writes it, in logical parameter order, so that the generated
     * documentation names an indexed placeholder, a named one, and a parameter
     * group field as the query source spells them.
     */
    @Test
    void shouldCarryThePlaceholderOfEachParameterAsTheQueryWritesIt() {
        Query indexed = new Query(
            "ListUsersByIdAndName",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE id = $1
                  AND name = $2;
                """
        );

        assertEquals(
            List.of("$1", "$2"),
            analyzer.analyze(indexed, PARSER.parse(indexed.sql()), schema).placeholders()
        );

        Query named = new Query(
            "FindUserByName",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE name = :name
                  AND active = :active;
                """
        );

        assertEquals(
            List.of(":name", ":active"),
            analyzer.analyze(named, PARSER.parse(named.sql()), schema).placeholders()
        );

        Query grouped = new Query(
            "ListUserPage",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE name = :name
                ORDER BY id
                LIMIT :page.size OFFSET :page.offset;
                """
        );

        assertEquals(
            List.of(":name", ":page.size", ":page.offset"),
            analyzer.analyze(grouped, PARSER.parse(grouped.sql()), schema).placeholders()
        );
    }

    /**
     * A query a caller analyzes without stating its placeholders names each
     * parameter of a group by its group and field and every other one by its
     * index, so a model built by hand documents the same placeholders.
     */
    @Test
    void shouldDefaultThePlaceholderOfEachParameterToItsIndexOrGroupField() {
        QueryModel model = new QueryModel(
            "ListUserPage",
            QueryType.MANY,
            "users",
            "SELECT * FROM users WHERE name = ? LIMIT ? OFFSET ?",
            List.of(1, 2, 3),
            List.of(),
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                new QueryParameter(2, "size", ColumnType.INTEGER, null, false, false, false, "page"),
                new QueryParameter(3, "offset", ColumnType.INTEGER, null, false, false, false, "page")
            ),
            null
        );

        assertEquals(List.of("$1", ":page.size", ":page.offset"), model.placeholders());
    }

    @Test
    void shouldAnalyzeSelectWithSingleParameter() {
        Query query = new Query(
            "GetUser",
            QueryType.ONE,
            """
                SELECT *
                FROM users
                WHERE id = $1;
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());
        QueryModel model = analyzer.analyze(query, parsedSql, schema);

        assertEquals("users", model.table());
        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    @Test
    void shouldAnalyzeSelectWithMultipleParameters() {
        Query query = new Query(
            "ListUsersByIdAndName",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE id = $1
                  AND name = $2;
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());
        QueryModel model = analyzer.analyze(query, parsedSql, schema);

        assertEquals("users", model.table());
        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );
    }

    @Test
    void shouldAnalyzeInsert() {
        Query query = new Query(
            "InsertUser",
            QueryType.EXEC,
            """
                INSERT INTO users (id, name)
                VALUES ($1, $2)
                """
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals("InsertUser", model.name());
        assertEquals(QueryType.EXEC, model.type());
        assertEquals("users", model.table());
        assertTrue(model.columns().isEmpty());

        assertEquals(
            """
                INSERT INTO users (id, name)
                VALUES (?, ?)
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(
            List.of(1, 2),
            model.bindingParameterIndexes()
        );
    }

    @Test
    void shouldAnalyzeUpdate() {
        Query query = new Query(
            "UpdateUser",
            QueryType.EXEC,
            """
                UPDATE users
                SET name = $2,
                    active = $3
                WHERE id = $1
                """
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals("UpdateUser", model.name());
        assertEquals(QueryType.EXEC, model.type());
        assertEquals("users", model.table());
        assertTrue(model.columns().isEmpty());

        assertEquals(
            """
                UPDATE users
                SET name = ?,
                    active = ?
                WHERE id = ?
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "active", ColumnType.BOOLEAN).asNullable()
            ),
            model.parameters()
        );

        assertEquals(
            List.of(2, 3, 1),
            model.bindingParameterIndexes()
        );
    }

    @Test
    void shouldAnalyzeDelete() {
        Query query = new Query(
            "DeleteUser",
            QueryType.EXEC,
            """
                DELETE FROM users
                WHERE id = $1
                  AND active = $2
                """
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals("DeleteUser", model.name());
        assertEquals(QueryType.EXEC, model.type());
        assertEquals("users", model.table());
        assertTrue(model.columns().isEmpty());

        assertEquals(
            """
                DELETE FROM users
                WHERE id = ?
                  AND active = ?
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "active", ColumnType.BOOLEAN)
            ),
            model.parameters()
        );

        assertEquals(
            List.of(1, 2),
            model.bindingParameterIndexes()
        );
    }

    @Test
    void shouldAnalyzeDeleteWithoutWhere() {
        Query query = new Query(
            "DeleteUsers",
            QueryType.EXEC,
            "DELETE FROM users"
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals("users", model.table());
        assertTrue(model.columns().isEmpty());
        assertTrue(model.parameters().isEmpty());
        assertTrue(model.bindingParameterIndexes().isEmpty());
    }

    @Test
    void shouldRejectWriteWithoutExecQueryType() {
        Query query = new Query(
            "InsertUser",
            QueryType.ONE,
            """
                INSERT INTO users (id)
                VALUES ($1)
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Write queries without RETURNING must be declared as :exec or :batchexec",
            exception.getMessage()
        );
    }

    @Test
    void shouldAnalyzeSelectWithExplicitColumns() {
        Query query = new Query(
            "GetUser",
            QueryType.ONE,
            "SELECT id, name FROM users WHERE id = $1"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals("GetUser", model.name());
        assertEquals(QueryType.ONE, model.type());
        assertEquals("users", model.table());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A parenthesized {@code SELECT} is the query it encloses, at any depth, so
     * it analyzes to the model of that query.
     */
    @Test
    void shouldAnalyzeParenthesizedSelectAsTheQueryItEncloses() {
        String sql = "((SELECT id FROM users WHERE id = $1))";

        QueryModel model = analyzer.analyze(
            new Query("GetUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
        assertEquals("((SELECT id FROM users WHERE id = ?))", model.executableSql());
    }

    @Test
    void shouldResolveAllColumns() {
        Query query = new Query(
            "ListUsers",
            QueryType.MANY,
            "SELECT * FROM users"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("active", ColumnType.BOOLEAN, true)
            ),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
    }

    @Test
    void shouldResolveParameterTypeFromColumn() {
        Query query = new Query(
            "GetUser",
            QueryType.ONE,
            "SELECT * FROM users WHERE id = $1"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    @Test
    void shouldResolveMultipleParameters() {
        Query query = new Query(
            "ListUsersByIdAndName",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE id = $1
                  AND name = $2
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );
    }

    @Test
    void shouldNotCreateParametersForLiteralExpressions() {
        Query query = new Query(
            "ListUsers",
            QueryType.MANY,
            "SELECT * FROM users WHERE 1 = 1"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertTrue(model.parameters().isEmpty());
    }

    @Test
    void shouldThrowWhenTableDoesNotExist() {
        Query query = new Query(
            "GetOrder",
            QueryType.ONE,
            "SELECT * FROM orders"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );
    }

    @Test
    void shouldThrowWhenColumnDoesNotExist() {
        Query query = new Query(
            "GetUser",
            QueryType.ONE,
            "SELECT username FROM users"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );
    }

    @Test
    void shouldResolveQueryParameterFromReferencedColumn() {
        Query query = new Query(
            "GetUser",
            QueryType.ONE,
            "SELECT * FROM users WHERE id = $1"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(1, model.parameters().size());

        QueryParameter parameter = model.parameters().get(0);

        assertEquals(1, parameter.index());
        assertEquals("id", parameter.name());
        assertEquals(ColumnType.BIGINT, parameter.type());
    }

    @Test
    void shouldResolveMultipleQueryParameters() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            "SELECT * FROM users WHERE id = $1 AND active = $2"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(2, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("active", second.name());
        assertEquals(ColumnType.BOOLEAN, second.type());
    }

    @Test
    void shouldResolveMultipleParametersForSameColumn() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            "SELECT * FROM users WHERE id = $1 AND id = $2"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(2, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("id", second.name());
        assertEquals(ColumnType.BIGINT, second.type());
    }

    @Test
    void shouldResolveQueryParametersInIndexOrder() {
        Query query = new Query(
            "FindUser",
            QueryType.ONE,
            "SELECT * FROM users WHERE active = $2 AND id = $1"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(2, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("active", second.name());
        assertEquals(ColumnType.BOOLEAN, second.type());
    }

    @Test
    void shouldResolveQueryParametersInsideOrExpression() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            "SELECT * FROM users WHERE id = $1 OR active = $2"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(2, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("active", second.name());
        assertEquals(ColumnType.BOOLEAN, second.type());
    }

    @Test
    void shouldResolveQueryParametersInsideNestedAndOrExpressions() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE id = $1
                  AND (active = $2 OR name = $3)
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(3, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("active", second.name());
        assertEquals(ColumnType.BOOLEAN, second.type());

        QueryParameter third = model.parameters().get(2);
        assertEquals(3, third.index());
        assertEquals("name", third.name());
        assertEquals(ColumnType.VARCHAR, third.type());
    }

    @Test
    void shouldResolveQueryParametersForComparisonOperators() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE id > $1
                  AND active = $2
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(2, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("active", second.name());
        assertEquals(ColumnType.BOOLEAN, second.type());
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "=",
            "<>",
            ">",
            ">=",
            "<",
            "<="
        }
    )
    void shouldResolveQueryParameterForComparisonOperator(
        String operator
    ) {
        Query query = new Query(
            "FindUser",
            QueryType.ONE,
            """
                SELECT *
                FROM users
                WHERE id %s $1
                """
                .formatted(operator)
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(1, model.parameters().size());

        QueryParameter parameter = model.parameters().get(0);

        assertEquals(1, parameter.index());
        assertEquals("id", parameter.name());
        assertEquals(ColumnType.BIGINT, parameter.type());
    }

    @Test
    void shouldResolveQueryParameterWhenParameterIsOnLeftSide() {
        Query query = new Query(
            "FindUser",
            QueryType.ONE,
            "SELECT * FROM users WHERE $1 = id"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(1, model.parameters().size());

        QueryParameter parameter = model.parameters().get(0);

        assertEquals(1, parameter.index());
        assertEquals("id", parameter.name());
        assertEquals(ColumnType.BIGINT, parameter.type());
    }

    @Test
    void shouldResolveLikePatternParameterInTextualBindingOrder() {
        String sql = "SELECT id FROM users WHERE name ILIKE $2 AND id > $1";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE name ILIKE ? AND id > ?",
            model.executableSql()
        );
    }

    @Test
    void shouldResolveLikePatternParameterFromTextColumn() {
        String sql = "SELECT id FROM users WHERE bio LIKE $1";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            predicateSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "bio", ColumnType.TEXT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    @Test
    void shouldNotCreateParameterForLiteralLikePattern() {
        String sql = "SELECT id FROM users WHERE name LIKE 'A%' AND id = $1";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(
            "SELECT id FROM users WHERE name LIKE 'A%' AND id = ?",
            model.executableSql()
        );
    }

    @Test
    void shouldResolveNullPredicateColumnsWithoutParameters() {
        String sql = """
            SELECT u.id
            FROM users u
            WHERE u.bio IS NOT NULL
              AND bio IS NULL
              AND u.id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindUser", QueryType.OPTIONAL, sql),
            PARSER.parse(sql),
            predicateSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    @Test
    void shouldRejectUnknownColumnInNullPredicate() {
        String sql = "SELECT id FROM users WHERE missing IS NULL";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Column not found in sources users: missing",
            exception.getMessage()
        );
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users WHERE name NOT LIKE $1"
                + "|The pattern of a negated LIKE needs a cast, such as $1::text",
            "SELECT id FROM users WHERE name NOT ILIKE $1"
                + "|The pattern of a negated LIKE needs a cast, such as $1::text",
            "SELECT id FROM users WHERE name NOT LIKE :term"
                + "|The pattern of a negated LIKE needs a cast, such as :term::text",
            "SELECT id FROM users WHERE name SIMILAR TO $1"
                + "|Cannot infer the type of $1 in SIMILAR TO $1;"
                + " state it with a cast, such as $1::<type>",
            "SELECT id FROM users WHERE name LIKE $1 ESCAPE '!'"
                + "|Cannot infer the type of $1 in LIKE $1 ESCAPE '!';"
                + " state it with a cast, such as $1::<type>",
            "SELECT id FROM users WHERE name LIKE BINARY $1"
                + "|Placeholder $1 has unsupported cast type BINARY",
            "SELECT id FROM users WHERE id LIKE $1"
                + "|A LIKE pattern placeholder requires a VARCHAR, TEXT, or CITEXT column,"
                + " but id is BIGINT.",
            "SELECT id FROM users WHERE $1 LIKE name"
                + "|A LIKE placeholder must be the pattern, not the tested value.",
            "SELECT id FROM users WHERE :pattern LIKE name"
                + "|A LIKE placeholder must be the pattern, not the tested value."
        }
    )
    void shouldRejectUnsupportedLikePlaceholderForm(String sql, String message) {
        Query query = new Query("SearchUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(message, exception.getMessage());
    }

    @Test
    void shouldResolveRangeBoundParametersFromTestedColumn() {
        String sql = "SELECT id FROM users WHERE id BETWEEN $1 AND $2";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE id BETWEEN ? AND ?",
            model.executableSql()
        );
    }

    @Test
    void shouldResolveNegatedRangeBoundParameters() {
        String sql = "SELECT id FROM users WHERE id NOT BETWEEN $1 AND $2";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE id NOT BETWEEN ? AND ?",
            model.executableSql()
        );
    }

    @Test
    void shouldResolveRangeBoundParametersInTextualBindingOrder() {
        String sql = "SELECT id FROM users WHERE name = $1 AND id NOT BETWEEN $3 AND $2";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                new QueryParameter(2, "id", ColumnType.BIGINT),
                new QueryParameter(3, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 3, 2), model.bindingParameterIndexes());
    }

    @Test
    void shouldResolveRangeBoundParameterBesideLiteralBound() {
        String sql = "SELECT id FROM users WHERE id BETWEEN $1 AND 10";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE id BETWEEN ? AND 10",
            model.executableSql()
        );
    }

    @Test
    void shouldNotCreateParameterForLiteralRange() {
        String sql = "SELECT id FROM users WHERE id BETWEEN 1 AND 10 AND name = $1";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(
            "SELECT id FROM users WHERE id BETWEEN 1 AND 10 AND name = ?",
            model.executableSql()
        );
    }

    @Test
    void shouldRejectUnknownColumnInRangePredicate() {
        String sql = "SELECT id FROM users WHERE missing BETWEEN $1 AND $2";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Column not found in sources users: missing",
            exception.getMessage()
        );
    }

    @Test
    void shouldResolveNamedRangeBoundParameters() {
        String sql = "SELECT id FROM users WHERE id BETWEEN :lo AND :hi";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "lo", ColumnType.BIGINT),
                new QueryParameter(2, "hi", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE id BETWEEN ? AND ?",
            model.executableSql()
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE name LIKE '%' || $1 || '%'",
            "SELECT id FROM users WHERE $1 IS NULL",
            "SELECT id FROM users WHERE $1 BETWEEN id AND id",
            "SELECT id FROM users WHERE id BETWEEN $1 + 1 AND $2"
        }
    )
    void shouldRejectPlaceholderThatIsNotAnAnalyzedPredicateOperand(String sql) {
        Query query = new Query("SearchUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );
    }

    /**
     * A placeholder written as an operand of {@code +}, {@code -}, {@code *},
     * or {@code /} beside a numeric column takes that column's type, in either
     * operand of the comparison and on either side of the operator.
     */
    @Test
    void shouldTypeAnArithmeticPlaceholderFromTheNumericColumnBesideIt() {
        String sql = """
            SELECT id
            FROM users
            WHERE balance - :amount >= 0
              AND visits >= score + :qty""";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "amount", ColumnType.DECIMAL),
                new QueryParameter(2, "qty", ColumnType.SMALLINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /** A write's predicate types an arithmetic placeholder as a read's does. */
    @Test
    void shouldTypeAnArithmeticPlaceholderInAWritePredicate() {
        String sql = "DELETE FROM users WHERE visits - :used <= 0";

        QueryModel model = analyzer.analyze(
            new Query("PruneUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "used", ColumnType.INTEGER)),
            model.parameters()
        );

        assertEquals("DELETE FROM users WHERE visits - ? <= 0", model.executableSql());
    }

    /**
     * The rule reads through nested arithmetic and through parentheses around
     * one expression, so each placeholder takes the type of the column its own
     * operator writes it beside.
     */
    @Test
    void shouldTypeAnArithmeticPlaceholderThroughNestedArithmetic() {
        String sql = """
            SELECT id
            FROM users
            WHERE visits + :a + 1 > 0
              AND (score + :b) * 2 < 100""";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "a", ColumnType.INTEGER),
                new QueryParameter(2, "b", ColumnType.SMALLINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    @Test
    void shouldResolvePaginationParametersAfterPredicateParameters() {
        String sql = "SELECT id FROM users WHERE name = $1 ORDER BY id LIMIT $2 OFFSET $3";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                rowCount(2, "limit"),
                rowCount(3, "offset")
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE name = ? ORDER BY id LIMIT ? OFFSET ?",
            model.executableSql()
        );
    }

    @Test
    void shouldResolvePaginationParametersInTextualBindingOrder() {
        String sql = "SELECT id FROM users ORDER BY id OFFSET $2 LIMIT $1";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                rowCount(1, "limit"),
                rowCount(2, "offset")
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users ORDER BY id OFFSET ? LIMIT ?",
            model.executableSql()
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users ORDER BY id LIMIT 10 OFFSET $1",
            "SELECT id FROM users ORDER BY id LIMIT ALL OFFSET $1"
        }
    )
    void shouldResolveOffsetParameterBesideUnanalyzedRowCount(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(rowCount(1, "offset")),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    @Test
    void shouldNotCreateParametersForLiteralPagination() {
        String sql = "SELECT id FROM users ORDER BY id LIMIT 10 OFFSET 5";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertTrue(model.parameters().isEmpty());
        assertTrue(model.bindingParameterIndexes().isEmpty());

        assertEquals(
            "SELECT id FROM users ORDER BY id LIMIT 10 OFFSET 5",
            model.executableSql()
        );
    }

    /**
     * A named pagination value is named after its placeholder rather than after
     * its clause, so the generated method states the caller's own name.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users ORDER BY id LIMIT :pageSize",
            "SELECT id FROM users ORDER BY id OFFSET :pageSize"
        }
    )
    void shouldNameNamedPaginationParameterAfterItsPlaceholder(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(rowCount(1, "pageSize")),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A cast pagination value states its own type and keeps its clause's name.
     */
    @Test
    void shouldResolveCastPaginationParameters() {
        String sql = "SELECT id FROM users ORDER BY id LIMIT $1::int OFFSET $2::int";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "limit", ColumnType.INTEGER),
                new QueryParameter(2, "offset", ColumnType.INTEGER)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users ORDER BY id LIMIT ?::int OFFSET ?::int",
            model.executableSql()
        );
    }

    /**
     * The parser stores an {@code OFFSET} written before its {@code LIMIT} like
     * one written after it, so the two cast values bind in the order the query
     * writes them.
     */
    @Test
    void shouldResolveCastPaginationParametersInTextualBindingOrder() {
        String sql = "SELECT id FROM users ORDER BY id OFFSET $2::int LIMIT $1::int";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "limit", ColumnType.INTEGER),
                new QueryParameter(2, "offset", ColumnType.INTEGER)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());
    }

    /**
     * A cast pagination value is typed by its cast rather than by its clause,
     * and a named one is still named after its placeholder.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id FROM users ORDER BY id LIMIT $1::bigint|limit|BIGINT",
            "SELECT id FROM users ORDER BY id OFFSET $1::bigint|offset|BIGINT",
            "SELECT id FROM users ORDER BY id LIMIT :pageSize::int|pageSize|INTEGER",
            "SELECT id FROM users ORDER BY id OFFSET CAST(:skip AS int)|skip|INTEGER"
        }
    )
    void shouldTypeCastPaginationParameterByItsCast(String sql, String name, ColumnType type) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, name, type)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users ORDER BY id LIMIT $1 + 1",
            "SELECT id FROM users ORDER BY id OFFSET $1 + 1"
        }
    )
    void shouldRejectPlaceholderInUnsupportedPaginationValue(String sql) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );
    }

    @Test
    void shouldResolveScalarCountColumnFromItsAlias() {
        String sql = "SELECT COUNT(*) AS total FROM users";

        QueryModel model = analyzer.analyze(
            new Query("CountUsers", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("total", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
        assertNull(model.rowTable());
    }

    @Test
    void shouldResolveScalarCountBesidePredicateParameter() {
        String sql = "SELECT count(*) user_count FROM users WHERE name LIKE $1";

        QueryModel model = analyzer.analyze(
            new Query("CountMatchingUsers", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("user_count", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );
    }

    /**
     * A grouped count stands beside a direct column and keeps its own
     * position, while the grouped result is no longer one complete table row.
     */
    @Test
    void shouldResolveScalarCountBesideDirectColumn() {
        String sql = "SELECT name, COUNT(*) AS n FROM users GROUP BY name";

        QueryModel model = analyzer.analyze(
            new Query("CountUsersByName", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("n", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
        assertNull(model.rowTable());
    }

    /** A count written before the grouped column keeps that position. */
    @Test
    void shouldResolveScalarCountBeforeDirectColumn() {
        String sql = "SELECT COUNT(*) AS n, name FROM users GROUP BY name";

        QueryModel model = analyzer.analyze(
            new Query("CountUsersByName", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("n", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /** A grouped count keeps the parameters of its predicate. */
    @Test
    void shouldResolveGroupedCountBesidePredicateParameter() {
        String sql = "SELECT name, COUNT(*) AS n FROM users WHERE active = $1 GROUP BY name";

        QueryModel model = analyzer.analyze(
            new Query("CountActiveUsersByName", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("n", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "active", ColumnType.BOOLEAN)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * An aliased {@code COUNT} of one argument is a non-null {@code BIGINT}
     * however the argument is written: with {@code DISTINCT} or {@code ALL}, as
     * a qualified wildcard, as a column of a type sqlcj does not map, and as an
     * expression that reaches the database as written.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT COUNT(id) AS n FROM users",
            "SELECT COUNT(DISTINCT id) AS n FROM users",
            "SELECT COUNT(ALL id) AS n FROM users",
            "SELECT count(u.*) AS n FROM users u",
            "SELECT COUNT(DISTINCT u.*) AS n FROM users u",
            "SELECT COUNT(tags) AS n FROM users",
            "SELECT COUNT(lower(name)) AS n FROM users",
            "SELECT COUNT(1) AS n FROM users"
        }
    )
    void shouldTypeCountOfOneArgumentAsANonNullBigint(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("CountUsers", QueryType.ONE, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
        assertNull(model.rowTable());
    }

    /**
     * A {@code COUNT} of a left-joined column is non-null too, because a group
     * whose join found no match counts {@code 0} rows rather than none.
     */
    @Test
    void shouldTypeCountOfALeftJoinedColumnAsNonNull() {
        String sql = """
            SELECT u.id, COUNT(o.id) AS orders
            FROM users u
                     LEFT JOIN orders o ON o.user_id = u.id
            GROUP BY u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("CountUserOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("orders", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * An aliased {@code MIN} or {@code MAX} is a nullable column of its own
     * column's type, because it reads {@code NULL} over no row, whether the
     * column is numeric, textual, temporal, or blank padded.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT MIN(id) AS n FROM users|BIGINT",
            "SELECT MAX(score) AS n FROM users|SMALLINT",
            "SELECT MIN(visits) AS n FROM users|INTEGER",
            "SELECT MAX(balance) AS n FROM users|DECIMAL",
            "SELECT MIN(ratio) AS n FROM users|REAL",
            "SELECT MAX(weight) AS n FROM users|DOUBLE_PRECISION",
            "SELECT max(name) AS n FROM users|VARCHAR",
            "SELECT MIN(bio) AS n FROM users|TEXT",
            "SELECT MAX(created_at) AS n FROM users|TIMESTAMP",
            "SELECT MIN(code) AS n FROM users|VARCHAR",
            "SELECT MAX(DISTINCT name) AS n FROM users|VARCHAR",
            "SELECT MIN(u.created_at) AS n FROM users u|TIMESTAMP"
        }
    )
    void shouldTypeExtremumAggregateFromItsColumn(String sql, ColumnType type) {
        QueryModel model = analyzer.analyze(
            new Query("ReadUserExtremum", QueryType.ONE, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn("n", type, true)),
            model.columns()
        );

        assertNull(model.rowTable());
    }

    /** A {@code MIN} or {@code MAX} of an enum column keeps its enum type. */
    @Test
    void shouldTypeExtremumAggregateOfAnEnumColumn() {
        String sql = "SELECT MAX(role) AS n FROM users";

        QueryModel model = analyzer.analyze(
            new Query("ReadUserExtremum", QueryType.ONE, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.ENUM, true, "user_role")),
            model.columns()
        );
    }

    /**
     * A {@code MIN} or {@code MAX} of an array column is an array of the
     * column's element type, because PostgreSQL orders arrays.
     */
    @Test
    void shouldTypeExtremumAggregateOfAnArrayColumn() {
        String sql = "SELECT MIN(labels) AS n FROM users";

        QueryModel model = analyzer.analyze(
            new Query("ReadUserExtremum", QueryType.ONE, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.VARCHAR, true, null, true)),
            model.columns()
        );
    }

    /**
     * An aliased {@code SUM} or {@code AVG} is a nullable column of the type
     * PostgreSQL 16 defines for its column's scalar type, which widens an
     * integral sum and makes every average exact or floating. It is nullable
     * even over a {@code NOT NULL} column, because it reads {@code NULL} over
     * no row.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT SUM(score) AS n FROM users|BIGINT",
            "SELECT SUM(visits) AS n FROM users|BIGINT",
            "SELECT SUM(id) AS n FROM users|DECIMAL",
            "SELECT sum(balance) AS n FROM users|DECIMAL",
            "SELECT SUM(ratio) AS n FROM users|REAL",
            "SELECT SUM(weight) AS n FROM users|DOUBLE_PRECISION",
            "SELECT AVG(score) AS n FROM users|DECIMAL",
            "SELECT AVG(visits) AS n FROM users|DECIMAL",
            "SELECT AVG(id) AS n FROM users|DECIMAL",
            "SELECT avg(balance) AS n FROM users|DECIMAL",
            "SELECT AVG(DISTINCT ratio) AS n FROM users|DOUBLE_PRECISION",
            "SELECT AVG(weight) AS n FROM users|DOUBLE_PRECISION"
        }
    )
    void shouldTypeSumAndAverageByTheirColumnType(String sql, ColumnType type) {
        QueryModel model = analyzer.analyze(
            new Query("ReadUserTotal", QueryType.ONE, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn("n", type, true)),
            model.columns()
        );

        assertNull(model.rowTable());
    }

    /**
     * A derived source exposes an aggregate as a column of its own, so the
     * outer query of a common table expression and of a subquery source reads
     * its type, its nullability, and the blank-padded spelling a {@code MIN}
     * carries, without restating a cast.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            """
                WITH stats AS (SELECT COUNT(id) AS visits, MIN(code) AS first_code
                               FROM users)
                SELECT stats.visits, stats.first_code
                FROM stats
                WHERE stats.first_code = $1
                """,
            """
                SELECT stats.visits, stats.first_code
                FROM (SELECT COUNT(id) AS visits, MIN(code) AS first_code
                      FROM users) stats
                WHERE stats.first_code = $1
                """
        }
    )
    void shouldReadAnAggregateColumnThroughADerivedSource(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUserStats", QueryType.MANY, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("visits", ColumnType.BIGINT, false),
                new QueryColumn("first_code", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "first_code", ColumnType.VARCHAR, null, false, true)
            ),
            model.parameters()
        );
    }

    /**
     * An aggregate written without an alias names its own result column after
     * the name PostgreSQL gives it, which is the function's name in lower case
     * whatever case the query writes and with or without {@code DISTINCT}, and
     * keeps the type and the nullability its aliased form has.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT COUNT(*) FROM users|count|BIGINT|false",
            "SELECT COUNT(id) FROM users|count|BIGINT|false",
            "SELECT count(DISTINCT id) FROM users|count|BIGINT|false",
            "SELECT MIN(code) FROM users|min|VARCHAR|true",
            "SELECT MAX(created_at) FROM users|max|TIMESTAMP|true",
            "SELECT sum(balance) FROM users|sum|DECIMAL|true",
            "SELECT AVG(score) FROM users|avg|DECIMAL|true"
        }
    )
    void shouldNameAnUnaliasedAggregateAfterItsFunction(
        String sql,
        String name,
        ColumnType type,
        boolean nullable
    ) {
        QueryModel model = analyzer.analyze(
            new Query("ReadUserTotal", QueryType.ONE, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn(name, type, nullable)),
            model.columns()
        );

        assertNull(model.rowTable());
    }

    /**
     * An unaliased aggregate is one result column in its own position, so it
     * stands beside a grouped direct column in projection order and the
     * executed statement keeps the aggregate as the query writes it.
     */
    @Test
    void shouldNameAnUnaliasedAggregateBesideAGroupedColumn() {
        String sql = "SELECT active, COUNT(*) FROM users GROUP BY active";

        QueryModel model = analyzer.analyze(
            new Query("CountUsersByActive", QueryType.MANY, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("active", ColumnType.BOOLEAN, true),
                new QueryColumn("count", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertEquals(sql, model.executableSql());
    }

    /**
     * A {@code COUNT} written with {@code FILTER (WHERE ...)}, which the
     * parser reports as a filtered analytic expression, counts the rows its
     * condition keeps, so it is the non-null {@code BIGINT} a plain
     * {@code COUNT} is, named by its alias or by the name PostgreSQL gives it
     * and taking the arguments a plain {@code COUNT} takes. The condition
     * itself reaches the database as written.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT count(*) FILTER (WHERE active) FROM users|count",
            "SELECT count(*) FILTER (WHERE active) AS n FROM users|n",
            "SELECT COUNT(*) FILTER (WHERE active) n FROM users|n",
            "SELECT COUNT(DISTINCT name) FILTER (WHERE active) FROM users|count",
            "SELECT COUNT(DISTINCT name) FILTER (WHERE active) AS n FROM users|n",
            "SELECT COUNT(id) FILTER (WHERE active) AS n FROM users|n",
            "SELECT COUNT(u.*) FILTER (WHERE u.active) AS n FROM users u|n"
        }
    )
    void shouldTypeAFilteredCountAsANonNullBigint(String sql, String name) {
        QueryModel model = analyzer.analyze(
            new Query("CountActiveUsers", QueryType.ONE, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn(name, ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(sql, model.executableSql());
    }

    /**
     * An unaliased aggregate takes the name PostgreSQL gives its column, so a
     * projection another of whose result columns already takes that name,
     * compared ignoring case and through the columns a wildcard expands, is
     * rejected naming the first such aggregate it writes, which an alias
     * fixes.
     */
    @Test
    void shouldRejectAnUnaliasedAggregateWhoseNameAnotherColumnTakes() {
        assertEquals(
            "count(*) requires a result alias, such as count(*) AS total.",
            aggregateRejection("SELECT count(*), count(DISTINCT name) FROM users")
        );

        assertEquals(
            "COUNT(*) requires a result alias, such as COUNT(*) AS total.",
            aggregateRejection("SELECT id AS count, COUNT(*) FROM users GROUP BY id")
        );

        assertEquals(
            "COUNT(*) requires a result alias, such as COUNT(*) AS total.",
            aggregateRejection("SELECT COUNT(*), id AS count FROM users GROUP BY id")
        );

        assertEquals(
            "count(*) requires a result alias, such as count(*) AS total.",
            aggregateRejection("SELECT id AS \"Count\", count(*) FROM users GROUP BY id")
        );

        assertEquals(
            "count(*) requires a result alias, such as count(*) AS total.",
            aggregateRejection(
                "SELECT s.*, count(*) FROM (SELECT count(*) FROM users) s GROUP BY s.count"
            )
        );
    }

    /**
     * The name PostgreSQL gives an unaliased aggregate is the name it stores
     * for the column, so a derived source exposes it under that name: the
     * outer query reads it as a column of its own, and a wildcard of the
     * source writes it as a delimited identifier.
     */
    @Test
    void shouldExposeAnUnaliasedAggregateUnderItsStoredName() {
        String subquerySource = "SELECT s.count FROM (SELECT count(*) FROM users) s";

        QueryModel read = analyzer.analyze(
            new Query("ReadUserCount", QueryType.ONE, subquerySource),
            PARSER.parse(subquerySource),
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryColumn("count", ColumnType.BIGINT, false)),
            read.columns()
        );

        assertEquals(subquerySource, read.executableSql());

        String commonTableExpression = """
            WITH c AS (SELECT user_id, count(*)
                       FROM orders
                       GROUP BY user_id)
            SELECT *
            FROM c
            """;

        QueryModel expanded = analyzer.analyze(
            new Query("ListOrderCounts", QueryType.MANY, commonTableExpression),
            PARSER.parse(commonTableExpression),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("count", ColumnType.BIGINT, false)
            ),
            expanded.columns()
        );

        assertTrue(
            expanded.executableSql().contains("SELECT \"c\".\"user_id\", \"c\".\"count\""),
            expanded.executableSql()
        );
    }

    /**
     * An uncast placeholder compared with a typed aggregate in {@code HAVING}
     * takes that aggregate's type, under each of the six comparisons and on
     * either side of them, and is non-null as a placeholder compared with a
     * column is. A named placeholder keeps its own name and an indexed one
     * takes the name PostgreSQL gives the aggregate's column, so the statement
     * executes the placeholder as a bare {@code ?} and adds no cast.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT active, count(id) AS n FROM users GROUP BY active"
                + " HAVING count(id) > :min|min|BIGINT",
            "SELECT active FROM users GROUP BY active HAVING count(*) >= :min|min|BIGINT",
            "SELECT active FROM users GROUP BY active HAVING $1 < count(*)|count|BIGINT",
            "SELECT active FROM users GROUP BY active HAVING sum(balance) <> :total|total|DECIMAL",
            "SELECT active FROM users GROUP BY active HAVING $1 = sum(balance)|sum|DECIMAL",
            "SELECT active FROM users GROUP BY active HAVING avg(score) <= :average"
                + "|average|DECIMAL",
            "SELECT active FROM users GROUP BY active HAVING max(created_at) > :at|at|TIMESTAMP",
            "SELECT active FROM users GROUP BY active HAVING $1 > min(created_at)|min|TIMESTAMP",
            "SELECT active FROM users GROUP BY active"
                + " HAVING count(*) FILTER (WHERE active) > :kept|kept|BIGINT",
            "SELECT active FROM users GROUP BY active"
                + " HAVING $1 < count(*) FILTER (WHERE active)|count|BIGINT"
        }
    )
    void shouldTypeAHavingPlaceholderFromTheAggregateItIsComparedWith(
        String sql,
        String name,
        ColumnType type
    ) {
        ParsedSql parsedSql = PARSER.parse(sql);

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            parsedSql,
            aggregateSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, name, type)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());

        assertEquals(parsedSql.parameters().executableSql(), model.executableSql());
    }

    /**
     * Such a placeholder carries the whole spelling of the aggregate's column,
     * so a {@code MAX} of an enum, of a blank-padded character, and of an array
     * column each bind the value that column's own aggregate reads.
     */
    @Test
    void shouldCarryTheAggregateSpellingInAHavingPlaceholder() {
        assertEquals(
            List.of(new QueryParameter(1, "r", ColumnType.ENUM, "user_role", false, false)),
            analyzeAggregates(
                "SELECT active FROM users GROUP BY active HAVING max(role) = :r"
            )
                .parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "c", ColumnType.VARCHAR, null, false, true)),
            analyzeAggregates(
                "SELECT active FROM users GROUP BY active HAVING min(code) = :c"
            )
                .parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "l", ColumnType.VARCHAR, null, true, false)),
            analyzeAggregates(
                "SELECT active FROM users GROUP BY active HAVING max(labels) = :l"
            )
                .parameters()
        );
    }

    /**
     * The rule reads through {@code AND}, {@code OR}, {@code NOT}, and
     * parentheses, as the predicate rules of a {@code WHERE} clause do, and
     * types a placeholder in the {@code HAVING} of every plain {@code SELECT}
     * level: a branch of a set operation, a {@code WITH} body, a subquery
     * source, and a predicate subquery.
     */
    @Test
    void shouldTypeAHavingPlaceholderThroughConnectivesAndEveryLevel() {
        assertEquals(
            List.of(
                new QueryParameter(1, "n", ColumnType.BIGINT),
                new QueryParameter(2, "at", ColumnType.TIMESTAMP)
            ),
            analyzeAggregates(
                "SELECT active FROM users GROUP BY active"
                    + " HAVING NOT (count(*) > :n OR min(created_at) < :at)"
            )
                .parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.BIGINT)),
            analyzeAggregates(
                "SELECT active FROM users GROUP BY active HAVING (count(*) > :n)"
            )
                .parameters()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "n", ColumnType.BIGINT),
                new QueryParameter(2, "total", ColumnType.DECIMAL)
            ),
            analyzeAggregates(
                "SELECT active FROM users GROUP BY active HAVING count(*) > :n"
                    + " UNION SELECT active FROM users GROUP BY active HAVING sum(balance) > :total"
            )
                .parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.BIGINT)),
            analyzeAggregates(
                "WITH grouped AS (SELECT active FROM users GROUP BY active"
                    + " HAVING count(*) > :n)"
                    + " SELECT grouped.active FROM grouped"
            )
                .parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            analyzeAggregates(
                "SELECT grouped.active FROM (SELECT active FROM users GROUP BY active"
                    + " HAVING sum(balance) > :total) grouped"
            )
                .parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.BIGINT)),
            analyzeAggregates(
                "SELECT id FROM users WHERE EXISTS (SELECT 1 FROM users u2"
                    + " GROUP BY u2.active HAVING count(u2.id) > :n)"
            )
                .parameters()
        );
    }

    /**
     * A {@code HAVING} comparison types a parameter only where no other clause
     * and no cast states a type for it, so a query that compiles without this
     * rule keeps the parameter it has and keeps the type sqlcj writes at the
     * occurrence standing in {@code HAVING}.
     */
    @Test
    void shouldKeepTheParameterAnotherClauseOrACastStatesBesideAHavingComparison() {
        QueryModel compared = analyzeAggregates(
            "SELECT active FROM users WHERE visits = $1 GROUP BY active HAVING count(*) > $1"
        );

        assertEquals(
            List.of(new QueryParameter(1, "visits", ColumnType.INTEGER)),
            compared.parameters()
        );

        assertEquals(
            "SELECT active FROM users WHERE visits = ? GROUP BY active"
                + " HAVING count(*) > ?::int4",
            compared.executableSql()
        );

        QueryModel paged = analyzeAggregates(
            "SELECT active FROM users GROUP BY active HAVING count(*) > :n LIMIT :n"
        );

        assertEquals(
            List.of(rowCount(1, "n")),
            paged.parameters()
        );

        assertEquals(
            "SELECT active FROM users GROUP BY active HAVING count(*) > ?::int4 LIMIT ?",
            paged.executableSql()
        );

        QueryModel cast = analyzeAggregates(
            "SELECT active FROM users GROUP BY active HAVING count(*) > $1::int"
        );

        assertEquals(
            List.of(new QueryParameter(1, "param1", ColumnType.INTEGER)),
            cast.parameters()
        );

        assertEquals(
            "SELECT active FROM users GROUP BY active HAVING count(*) > ?::int",
            cast.executableSql()
        );
    }

    /**
     * A catalogue argument position states a type before a {@code HAVING}
     * comparison does, so a query that compiles without the comparison keeps
     * the parameter that position states and keeps the type sqlcj writes at
     * the occurrence standing in {@code HAVING}.
     */
    @Test
    void shouldKeepTheParameterACataloguePositionStatesBesideAHavingComparison() {
        QueryModel text = analyzeAggregates(
            "SELECT active, upper(:s) AS u FROM users GROUP BY active HAVING max(name) = :s"
        );

        assertEquals(
            List.of(new QueryParameter(1, "s", ColumnType.TEXT)),
            text.parameters()
        );

        assertEquals(
            "SELECT active, upper(?) AS u FROM users GROUP BY active"
                + " HAVING max(name) = ?::text",
            text.executableSql()
        );

        QueryModel lock = analyzeAggregates(
            "SELECT active FROM users GROUP BY active"
                + " HAVING count(*) > :k AND pg_try_advisory_xact_lock(:k)"
        );

        assertEquals(
            List.of(new QueryParameter(1, "k", ColumnType.BIGINT)),
            lock.parameters()
        );

        assertEquals(
            "SELECT active FROM users GROUP BY active"
                + " HAVING count(*) > ?::int8 AND pg_try_advisory_xact_lock(?)",
            lock.executableSql()
        );

        QueryModel offset = analyzeAggregates(
            "SELECT active, lag(active, :k) OVER (ORDER BY active) AS l FROM users"
                + " GROUP BY active HAVING count(*) > :k"
        );

        assertEquals(
            List.of(new QueryParameter(1, "k", ColumnType.INTEGER)),
            offset.parameters()
        );

        assertEquals(
            "SELECT active, lag(active, ?) OVER (ORDER BY active) AS l FROM users"
                + " GROUP BY active HAVING count(*) > ?::int4",
            offset.executableSql()
        );
    }

    /**
     * The clause reaches the database as written, so a reference inside a
     * compared aggregate that reads no modeled column — a whole-row reference
     * or a system column — states no type instead of being rejected, on the plain
     * and on the filtered-{@code COUNT} path alike. Such a comparison types
     * nothing, so the parameter and the executable SQL stay the ones the rest
     * of the query states.
     */
    @Test
    void shouldTypeNothingFromAHavingAggregateOfAnUnresolvedReference() {
        QueryModel paged = analyzeAggregates(
            "SELECT u.active FROM users u GROUP BY u.active HAVING count(u) > :n LIMIT :n"
        );

        assertEquals(
            List.of(rowCount(1, "n")),
            paged.parameters()
        );

        assertEquals(
            "SELECT u.active FROM users u GROUP BY u.active"
                + " HAVING count(u) > ?::int4 LIMIT ?",
            paged.executableSql()
        );

        QueryModel compared = analyzeAggregates(
            "SELECT active FROM users WHERE id = :n GROUP BY active HAVING count(xmin) > :n"
        );

        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.BIGINT)),
            compared.parameters()
        );

        assertEquals(
            "SELECT active FROM users WHERE id = ? GROUP BY active"
                + " HAVING count(xmin) > ?::int8",
            compared.executableSql()
        );

        QueryModel catalogued = analyzeAggregates(
            "SELECT u.active, upper(:s) AS x FROM users u GROUP BY u.active"
                + " HAVING max(xmin) = :s"
        );

        assertEquals(
            List.of(new QueryParameter(1, "s", ColumnType.TEXT)),
            catalogued.parameters()
        );

        assertEquals(
            "SELECT u.active, upper(?) AS x FROM users u GROUP BY u.active"
                + " HAVING max(xmin) = ?::text",
            catalogued.executableSql()
        );

        QueryModel filtered = analyzeAggregates(
            "SELECT u.active FROM users u WHERE u.id = :n GROUP BY u.active"
                + " HAVING count(u) FILTER (WHERE u.active) > :n"
        );

        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.BIGINT)),
            filtered.parameters()
        );

        assertEquals(
            "SELECT u.active FROM users u WHERE u.id = ? GROUP BY u.active"
                + " HAVING count(u) FILTER (WHERE u.active) > ?::int8",
            filtered.executableSql()
        );

        assertEquals(
            "Cannot infer the type of :n in count(u) > :n;"
                + " state it with a cast, such as :n::<type>",
            aggregateRejection(
                "SELECT u.active FROM users u GROUP BY u.active HAVING count(u) > :n"
            )
        );

        for (String filter : List.of("", " FILTER (WHERE u.active)")) {
            assertEquals(
                "Unknown source qualifier in query: x; the sources are u",
                assertThrows(
                    IllegalArgumentException.class,
                    () -> analyzeAggregates(
                        "SELECT u.active FROM users u GROUP BY u.active HAVING count(x.*)"
                            + filter
                            + " > :n"
                    )
                ).getMessage()
            );
        }
    }

    /**
     * A {@code HAVING} comparison this rule types no aggregate of keeps the
     * unanalyzed-placeholder rejection: an {@code array_agg}, an aggregate
     * PostgreSQL defines no result type of, one of a column the schema
     * recorded without a mapped type, a grouped column, and arithmetic over an
     * aggregate each leave the placeholder to the cast that states its type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT active FROM users GROUP BY active HAVING array_agg(name) > :n"
                + "|array_agg(name) > :n",
            "SELECT active FROM users GROUP BY active HAVING min(active) > :n|min(active) > :n",
            "SELECT active FROM users GROUP BY active HAVING max(tags) > :n|max(tags) > :n",
            "SELECT active FROM users GROUP BY active HAVING active > :n|active > :n",
            "SELECT active FROM users GROUP BY active HAVING count(*) > :n * 2"
                + "|:n * 2"
        }
    )
    void shouldRejectAHavingPlaceholderNoAggregateTypes(String sql, String written) {
        assertEquals(
            "Cannot infer the type of :n in %s; state it with a cast, such as :n::<type>"
                .formatted(written),
            aggregateRejection(sql)
        );
    }

    /**
     * An {@code array_agg} of one column collects a nullable array of that
     * column's own type, named by its alias, written with or without
     * {@code AS}, and by the name PostgreSQL gives it, {@code array_agg},
     * where the query writes none. The call reaches the database as written.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT array_agg(name) FROM users|array_agg|VARCHAR",
            "SELECT array_agg(name) AS names FROM users|names|VARCHAR",
            "SELECT ARRAY_AGG(name) names FROM users|names|VARCHAR",
            "SELECT array_agg(u.name) AS names FROM users u|names|VARCHAR",
            "SELECT array_agg(code) AS codes FROM users|codes|VARCHAR",
            "SELECT array_agg(created_at) AS days FROM users|days|TIMESTAMP"
        }
    )
    void shouldTypeAProjectedArrayAggregateAsANullableArray(
        String sql,
        String name,
        ColumnType type
    ) {
        QueryModel model = analyzeAggregates(sql);

        assertEquals(
            List.of(new QueryColumn(name, type, true, null, true)),
            model.columns()
        );

        assertEquals(sql, model.executableSql());
    }

    /**
     * The collected column's enum type is carried too, and {@code DISTINCT},
     * {@code ALL}, and an {@code ORDER BY} inside the call leave the collected
     * column as it is, so each form is the same nullable array.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT array_agg(role) AS roles FROM users",
            "SELECT array_agg(DISTINCT role) AS roles FROM users",
            "SELECT array_agg(ALL role) AS roles FROM users",
            "SELECT array_agg(DISTINCT role ORDER BY role) AS roles FROM users"
        }
    )
    void shouldCarryTheEnumTypeAndTheModifiersOfAProjectedArrayAggregate(String sql) {
        QueryModel model = analyzeAggregates(sql);

        assertEquals(
            List.of(new QueryColumn("roles", ColumnType.ENUM, true, "user_role", true)),
            model.columns()
        );

        assertEquals(sql, model.executableSql());
    }

    /**
     * Only an {@code array_agg} of one direct, unsubscripted, non-array column
     * an array of whose type sqlcj maps is collected, so an array column, a
     * {@code BYTEA}, {@code JSON}, or {@code JSONB} column, another argument, a
     * qualified name, and the {@code FILTER} and {@code OVER} forms stay
     * computed projections, while a column the schema recorded without a mapped
     * type is rejected as a {@code MIN} of one is.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT array_agg(labels) AS l FROM users"
                + "|Cannot infer the type of array_agg(labels) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as array_agg(labels)::<type> AS l",
            "SELECT array_agg(avatar) AS a FROM users"
                + "|Cannot infer the type of array_agg(avatar) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as array_agg(avatar)::<type> AS a",
            "SELECT array_agg(payload) AS p FROM users"
                + "|Cannot infer the type of array_agg(payload) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as array_agg(payload)::<type> AS p",
            "SELECT array_agg(document) AS d FROM users"
                + "|Cannot infer the type of array_agg(document) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as array_agg(document)::<type> AS d",
            "SELECT array_agg(labels[1]) AS l FROM users"
                + "|Cannot infer the type of array_agg(labels[1]) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as array_agg(labels[1])::<type> AS l",
            "SELECT array_agg(lower(name)) AS n FROM users"
                + "|Cannot infer the type of array_agg(lower(name)) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as array_agg(lower(name))::<type> AS n",
            "SELECT array_agg(name, bio) AS n FROM users"
                + "|Cannot infer the type of array_agg(name, bio) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as array_agg(name, bio)::<type> AS n",
            "SELECT pg_catalog.array_agg(name) AS n FROM users"
                + "|Cannot infer the type of pg_catalog.array_agg(name) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as pg_catalog.array_agg(name)::<type> AS n",
            "SELECT array_agg(name) FILTER (WHERE active) AS n FROM users"
                + "|Cannot infer the type of array_agg(name) FILTER (WHERE active) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (array_agg(name) FILTER (WHERE active))::<type> AS n",
            "SELECT array_agg(name) OVER () AS n FROM users"
                + "|Cannot infer the type of array_agg(name) OVER () in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (array_agg(name) OVER ())::<type> AS n",
            "SELECT array_agg(tags) AS t FROM users"
                + "|Column 'tags' has unsupported type JSONB[]"
        }
    )
    void shouldRejectUnsupportedArrayAggregateForm(String sql, String message) {
        assertEquals(message, aggregateRejection(sql));
    }

    /**
     * The driver converts the elements of an array of one of these types by the
     * name of its element type, which for a domain is the domain's own name.
     */
    @ParameterizedTest
    @CsvSource(
        value = {
            "SMALLINT, smallint",
            "INTEGER, integer",
            "BIGINT, bigint",
            "\"NUMERIC(10,2)\", numeric",
            "REAL, real",
            "DOUBLE PRECISION, double precision",
            "BOOLEAN, boolean",
            "UUID, uuid",
            "DATE, date",
            "TIME, time",
            "TIMESTAMP, timestamp",
            "TIMESTAMPTZ, timestamptz"
        },
        quoteCharacter = '"'
    )
    void shouldRejectAnArrayAggregateOfADomainTheDriverCannotRead(String base, String cast) {
        Schema domains = measureSchema(base);

        assertEquals(
            "array_agg(DISTINCT v ORDER BY v) is an array of the domain measure, which the PostgreSQL driver cannot"
                + " read; cast it to an array of the base type, such as"
                + " array_agg(DISTINCT v ORDER BY v)::" + cast + "[] AS a",
            assertThrows(
                UnsupportedOperationException.class,
                () -> analyzeMany("SELECT array_agg(DISTINCT v ORDER BY v) AS a FROM items", domains)
            ).getMessage()
        );

        assertTrue(
            analyzeMany("SELECT array_agg(v)::" + cast + "[] AS a FROM items", domains).columns().get(0).array()
        );
    }

    @ParameterizedTest
    @ValueSource(strings = { "TEXT", "VARCHAR(20)", "CHAR(3)", "INET", "CIDR", "MACADDR", "MACADDR8", "INTERVAL" })
    void shouldAcceptAnArrayAggregateOfADomainTheDriverReads(String base) {
        assertTrue(
            analyzeMany("SELECT array_agg(v) AS a FROM items", measureSchema(base)).columns().get(0).array()
        );
    }

    /** Such an array is rejected where the statement returns it, with a cast that works there. */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '`',
        value = {
            "SELECT t.a FROM (SELECT array_agg(v) AS a FROM items) t;t.a::integer[] AS a",
            "WITH t(b) AS (SELECT array_agg(v) FROM items) SELECT b AS c FROM t;b::integer[] AS c",
            "SELECT vs FROM collected;vs::integer[] AS vs",
            "SELECT * FROM collected;vs::integer[] AS vs",
            "SELECT 1 AS one, c.* FROM collected c;vs::integer[] AS vs",
            "SELECT coalesce(vs, '{}') AS c FROM collected;coalesce(vs, '{}')::integer[] AS c",
            "SELECT (SELECT array_agg(v) FROM items) AS c;(SELECT array_agg(v) FROM items)::integer[] AS c",
            "SELECT array_agg(v) AS a FROM items UNION ALL SELECT vs FROM collected;array_agg(v)::integer[] AS a",
            "UPDATE items SET v = 1 FROM collected c RETURNING c.vs;c.vs::integer[] AS vs"
        }
    )
    void shouldRejectAReturnedArrayOfADomain(String sql, String cast) {
        String message = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzeMany(sql, measureSchema("INTEGER"))
        ).getMessage();

        assertTrue(message.endsWith("such as " + cast), message);
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT cardinality(t.a) AS n FROM (SELECT array_agg(v) AS a FROM items) t",
            "WITH s AS (SELECT array_agg(v) AS a FROM items) SELECT i.v FROM items i, s WHERE i.v = ANY (s.a)",
            "SELECT t.a::integer[] AS a FROM (SELECT array_agg(v) AS a FROM items) t",
            "SELECT n FROM collected",
            "SELECT vs::integer[] AS vs, n FROM collected",
            "SELECT array_agg(v)::integer[] AS a FROM items UNION ALL SELECT vs FROM collected",
            "SELECT unnest(vs) AS v FROM collected"
        }
    )
    void shouldAcceptAnArrayOfADomainThatIsNotReturned(String sql) {
        assertDoesNotThrow(() -> analyzeMany(sql, measureSchema("INTEGER")));
    }

    /** PostgreSQL has no operator for an array of a domain and the array of the base type a parameter binds. */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '`',
        value = {
            "SELECT t.a = :v AS e FROM (SELECT array_agg(v) AS a FROM items) t; t.a",
            "SELECT i.v FROM items i, (SELECT array_agg(v) AS a FROM items) t WHERE :v = t.a; t.a",
            "WITH t AS (SELECT array_agg(v) AS a FROM items) SELECT a <> :v AS e FROM t; a",
            "SELECT n FROM collected WHERE vs = :v; vs",
            "SELECT n FROM collected WHERE vs IS DISTINCT FROM :v; vs",
            "SELECT n FROM collected WHERE vs @> :v; vs",
            "SELECT n FROM collected WHERE vs IN (:v, '{}'); vs",
            "SELECT n FROM collected WHERE vs BETWEEN '{}' AND :v; vs",
            "SELECT count(*) FROM collected HAVING max(vs) = :v; max(vs)"
        }
    )
    void shouldRejectAParameterComparedWithAnArrayOfADomain(String sql, String array) {
        for (String base : List.of("integer", "text")) {
            assertEquals(
                array + " is an array of the domain measure, which PostgreSQL does not compare with the array that :v"
                    + " binds; cast both to an array of the base type, such as "
                    + array + "::" + base + "[] and :v::" + base + "[]",
                assertThrows(
                    UnsupportedOperationException.class,
                    () -> analyzeMany(sql, measureSchema(base))
                ).getMessage()
            );
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT n FROM collected WHERE vs::integer[] = :v::integer[]",
            "SELECT i.v FROM items i, collected c WHERE i.v = ANY (c.vs)",
            "SELECT n FROM collected WHERE :v = ANY (vs) AND :w <> ALL (vs)",
            "SELECT cardinality(vs) AS c FROM collected WHERE n = :n",
            "SELECT t.a = :v AS e FROM (SELECT array_agg(n) AS a FROM collected) t"
        }
    )
    void shouldAcceptOtherUsesOfAnArrayOfADomain(String sql) {
        assertDoesNotThrow(() -> analyzeMany(sql, measureSchema("INTEGER")));
    }

    private static Schema measureSchema(String base) {
        return new DdlSchemaParser().parse(
            new Schema(Schema.PUBLIC_NAMESPACE),
            "CREATE DOMAIN measure AS " + base + "; CREATE TABLE items (v measure);"
                + "CREATE VIEW collected AS SELECT array_agg(v) AS vs, count(*) AS n FROM items;"
        );
    }

    private QueryModel analyzeMany(String sql, Schema analyzed) {
        return analyzer.analyze(new Query("Read", QueryType.MANY, sql), PARSER.parse(sql), analyzed);
    }

    /**
     * The tree states no location for the last words of these items, so the item
     * and its cast are checked by parsing them again.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '`',
        value = {
            "name COLLATE \"C\";(name COLLATE \"C\")",
            "(name COLLATE \"C\");((name COLLATE \"C\"))",
            "(u).name;((u).name)",
            "((u).name);(((u).name))",
            "(ARRAY[1,2])[1];((ARRAY[1,2])[1])",
            "(array_agg(name ORDER BY id))[1];((array_agg(name ORDER BY id))[1])",
            "created_at AT TIME ZONE 'UTC';(created_at AT TIME ZONE 'UTC')",
            "name IS NORMALIZED;name IS NORMALIZED",
            "name IS NFC NORMALIZED;name IS NFC NORMALIZED",
            "name IS JSON OBJECT;(name IS JSON OBJECT)",
            "initcap(:prefix::text || name) COLLATE \"C\";(initcap(:prefix::text || name) COLLATE \"C\")",
            "initcap(name);initcap(name)",
            "id # 3;(id # 3)"
        }
    )
    void shouldQuoteTheWholeItemThatNeedsACast(String item, String operand) {
        String sql = "SELECT " + item + " AS v FROM users u WHERE id = 1";
        Schema users = new DdlSchemaParser().parse(
            new Schema(Schema.PUBLIC_NAMESPACE),
            "CREATE TABLE users (id bigint PRIMARY KEY, name text, created_at timestamptz);"
        );

        List<String> messages = assertThrows(MissingTypesException.class, () -> analyzeMany(sql, users)).messages();

        assertEquals(
            "Cannot infer the type of " + item + " in SELECT; state it with a cast and an alias, such as "
                + operand + "::<type> AS v",
            messages.get(0)
        );

        String cast = "SELECT " + operand + "::text AS v FROM users u WHERE id = 1";
        ResTarget written = (ResTarget) ((SelectStmt) PARSER.parse(sql).statement()).targetList().get(0);
        ResTarget casted = (ResTarget) ((SelectStmt) PARSER.parse(cast).statement()).targetList().get(0);

        assertTrue(
            NodeWalk.isSame(written.val(), ((TypeCast) casted.val()).arg(), (first, second) -> false),
            cast
        );
    }

    /**
     * An unaliased {@code array_agg} takes the name PostgreSQL gives it as its
     * own column name, so a second one of the same projection is rejected as
     * every other colliding aggregate is, and a derived source exposes it under
     * that name, which a wildcard of the source reads.
     */
    @Test
    void shouldNameAnUnaliasedArrayAggregateAfterItsFunction() {
        assertEquals(
            "array_agg(name) requires a result alias, such as array_agg(name) AS total.",
            aggregateRejection("SELECT array_agg(name), array_agg(code) FROM users")
        );

        QueryModel expanded = analyzeAggregates(
            "WITH collected AS (SELECT array_agg(role) FROM users) SELECT * FROM collected"
        );

        assertEquals(
            List.of(new QueryColumn("array_agg", ColumnType.ENUM, true, "user_role", true)),
            expanded.columns()
        );

        assertEquals(
            "WITH collected AS (SELECT array_agg(role) FROM users)"
                + " SELECT \"collected\".\"array_agg\" FROM collected",
            expanded.executableSql()
        );
    }

    /**
     * A projected JSON path whose last step is {@code ->>} or {@code #>>} is a
     * nullable {@code TEXT} column, because both operators always return
     * {@code text} and either may read a key the document does not hold, and
     * the path reaches the database as written.
     */
    @Test
    void shouldTypeAProjectedJsonTextPathAsNullableText() {
        QueryModel key = analyzeUntyped("SELECT metadata ->> 'k' AS k FROM users");

        assertEquals(
            List.of(new QueryColumn("k", ColumnType.TEXT, true)),
            key.columns()
        );

        assertEquals("SELECT metadata ->> 'k' AS k FROM users", key.executableSql());

        assertEquals(
            List.of(new QueryColumn("p", ColumnType.TEXT, true)),
            analyzeUntyped("SELECT metadata -> 'a' #>> '{b}' AS p FROM users").columns()
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("k", ColumnType.TEXT, true)
            ),
            analyzeUntyped("SELECT id, metadata #>> '{a,b}' k FROM users").columns()
        );

        assertEquals(
            "Column not found in sources users: missing",
            assertThrows(
                IllegalArgumentException.class,
                () -> analyzeUntyped("SELECT missing ->> 'k' AS k FROM users")
            )
                .getMessage()
        );
    }

    /**
     * PostgreSQL names such a column {@code ?column?}, so the alias is required
     * exactly where a catalogue call's is: a projection that names the result
     * columns rejects a path without one, and a branch of a set operation other
     * than the leftmost takes the path as written instead.
     */
    @Test
    void shouldRejectAProjectedJsonTextPathWithoutAResultAlias() {
        assertEquals(
            "metadata ->> 'k' requires a result alias,"
                + " such as metadata ->> 'k' AS <alias>.",
            untypedRejection("SELECT metadata ->> 'k' FROM users")
        );

        assertEquals(
            List.of(new QueryColumn("k", ColumnType.TEXT, true)),
            analyzeUntyped(
                "SELECT metadata ->> 'k' AS k FROM users"
                    + " UNION SELECT metadata ->> 'j' FROM users"
            )
                .columns()
        );
    }

    /**
     * Only a path whose last step reads {@code text} is this projection, and a
     * path that ends in {@code ->} or {@code #>} is the {@code jsonb} element
     * access instead, so a path that reads {@code text} and then an element of
     * it states no {@code jsonb} value and stays a computed projection a cast
     * states the type of.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT metadata ->> 'a' -> 'b' AS k FROM users"
                + "|Cannot infer the type of metadata ->> 'a' -> 'b' in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (metadata ->> 'a' -> 'b')::<type> AS k"
        }
    )
    void shouldRejectAProjectedJsonPathThatReadsNoText(String sql, String message) {
        assertEquals(message, untypedRejection(sql));
    }

    /**
     * An aliased cast projection is a result column of the cast type, in either
     * cast spelling and with or without {@code AS}. A {@code SUM} is no operand
     * sqlcj knows to read no {@code NULL}, so the column is nullable, and the
     * operand reaches the database as written.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT SUM(id)::numeric AS total FROM users",
            "SELECT CAST(SUM(id) AS numeric) AS total FROM users",
            "SELECT SUM(id)::numeric total FROM users"
        }
    )
    void shouldResolveCastProjectionColumnFromItsAlias(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("SumUserIds", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("total", ColumnType.DECIMAL, true)),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
        assertNull(model.rowTable());
    }

    /** A cast projection may name a declared enum type. */
    @Test
    void shouldResolveEnumCastProjectionColumn() {
        String sql = "SELECT handle::stage_setting AS s FROM stages";

        QueryModel model = analyzer.analyze(
            new Query("ListStageSettings", QueryType.MANY, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(new QueryColumn("s", ColumnType.ENUM, true, "stage_setting")),
            model.columns()
        );
    }

    /** A cast projection of a one-dimensional array is an array column. */
    @Test
    void shouldResolveArrayCastProjectionColumn() {
        String sql = "SELECT handle::text[] AS labels FROM stages";

        QueryModel model = analyzer.analyze(
            new Query("ListStageLabels", QueryType.MANY, sql),
            PARSER.parse(sql),
            arraySchema
        );

        assertEquals(
            List.of(new QueryColumn("labels", ColumnType.TEXT, true, null, true)),
            model.columns()
        );
    }

    /**
     * A cast of an operand sqlcj knows reads no {@code NULL} is a non-null
     * result column of the cast type: a {@code NOT NULL} column of a source no
     * join null-extends, written qualified or not and in either cast spelling,
     * a {@code COUNT} of one argument, written with or without
     * {@code DISTINCT} or {@code FILTER (WHERE ...)}, and a cast of such an
     * operand.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id::text AS v FROM users|TEXT",
            "SELECT u.id::text AS v FROM users u|TEXT",
            "SELECT CAST(id AS text) AS v FROM users|TEXT",
            "SELECT COUNT(*)::int AS v FROM users|INTEGER",
            "SELECT COUNT(DISTINCT name)::int AS v FROM users|INTEGER",
            "SELECT count(*) FILTER (WHERE active)::bigint AS v FROM users|BIGINT",
            "SELECT CAST(count(*) FILTER (WHERE active) AS bigint) AS v FROM users|BIGINT",
            "SELECT COUNT(*)::int::bigint AS v FROM users|BIGINT",
            "SELECT id::text::varchar AS v FROM users|VARCHAR"
        }
    )
    void shouldResolveCastOfKnownNonNullOperandAsNonNull(String sql, ColumnType type) {
        QueryModel model = analyzer.analyze(
            new Query("ReadUserValue", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(List.of(new QueryColumn("v", type, false)), model.columns());
    }

    /**
     * A cast of any other operand stays nullable: a nullable column, an
     * aggregate other than {@code COUNT}, a {@code COUNT} over a window, which
     * reads {@code NULL} over no row, and a qualified {@code count}. An operand
     * that resolves to no modeled column, such as a system column, is unknown
     * here rather than rejected, because it reaches the database as written.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT name::text AS v FROM users|TEXT",
            "SELECT SUM(id)::numeric AS v FROM users|DECIMAL",
            "SELECT COUNT(*) OVER ()::bigint AS v FROM users|BIGINT",
            "SELECT pg_catalog.count(*)::bigint AS v FROM users|BIGINT",
            "SELECT ctid::text AS v FROM users|TEXT",
            "SELECT users.xmin::text AS v FROM users|TEXT"
        }
    )
    void shouldLeaveCastOfAnyOtherOperandNullable(String sql, ColumnType type) {
        QueryModel model = analyzer.analyze(
            new Query("ReadUserValue", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(List.of(new QueryColumn("v", type, true)), model.columns());
    }

    /**
     * A cast of a {@code NOT NULL} column of a null-extended source is
     * nullable, because an outer join whose other side finds no match reads
     * that column as {@code NULL}.
     */
    @Test
    void shouldLeaveCastOfNullExtendedColumnNullable() {
        String sql = """
            SELECT p.id::text AS v
            FROM users u
            LEFT JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ReadUserProfileId", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(List.of(new QueryColumn("v", ColumnType.TEXT, true)), model.columns());
    }

    /**
     * A cast projection without an alias names no result column, and a cast
     * type sqlcj does not map is rejected naming the result column and the
     * declared type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT SUM(id)::numeric FROM users"
                + "|A cast projection requires a result alias,"
                + " such as SUM(amount)::numeric AS total.",
            "SELECT CAST(SUM(id) AS numeric) FROM users"
                + "|A cast projection requires a result alias,"
                + " such as SUM(amount)::numeric AS total.",
            "SELECT id::money AS i FROM users"
                + "|Result column 'i' has unsupported cast type MONEY"
        }
    )
    void shouldRejectUnsupportedCastProjectionForm(String sql, String message) {
        Query query = new Query("SumUserIds", QueryType.ONE, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A cast projection whose operand is a placeholder types that placeholder.
     * No column names it, so it is named after its own index, and the cast
     * still names the result column after the projection's alias.
     */
    @Test
    void shouldResolveCastPlaceholderProjection() {
        String sql = "SELECT $1::text AS label, id FROM users WHERE id = $2";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("label", ColumnType.TEXT, true),
                new QueryColumn("id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "param1", ColumnType.TEXT),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "SELECT ?::text AS label, id FROM users WHERE id = ?",
            model.executableSql()
        );
    }

    /**
     * A named placeholder is numbered by its first textual occurrence, so a
     * projected one is the query's first logical parameter even though the
     * {@code WHERE} clause is analyzed before the projection's placeholders.
     */
    @Test
    void shouldNumberNamedProjectionPlaceholderBeforeThePredicateOne() {
        String sql = "SELECT :label::text AS label, id FROM users WHERE id = :id";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "label", ColumnType.TEXT),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * An aggregate form this subset types no result of keeps the
     * computed-projection rejection: a {@code *} written with {@code DISTINCT}
     * or {@code ALL}, which PostgreSQL's grammar admits no such {@code *} for,
     * a column type PostgreSQL defines the aggregate for none of, a
     * subscripted argument, a qualified name, two arguments, another function,
     * and the {@code OVER} form. A {@code FILTER} is typed for a {@code COUNT}
     * of one argument alone, so a {@code FILTER} on another aggregate, on a
     * qualified name, on two arguments, on a {@code DISTINCT *}, and beside an
     * {@code OVER} keeps the rejection too. A column of a type sqlcj does not
     * map keeps the unsupported-type rejection instead.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT MAX(active) AS n FROM users"
                + "|Cannot infer the type of MAX(active) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as MAX(active)::<type> AS n",
            "SELECT MIN(external_id) AS n FROM users"
                + "|Cannot infer the type of MIN(external_id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as MIN(external_id)::<type> AS n",
            "SELECT SUM(bio) AS n FROM users"
                + "|Cannot infer the type of SUM(bio) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as SUM(bio)::<type> AS n",
            "SELECT SUM(labels) AS n FROM users"
                + "|Cannot infer the type of SUM(labels) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as SUM(labels)::<type> AS n",
            "SELECT MIN(labels[1]) AS n FROM users"
                + "|Cannot infer the type of MIN(labels[1]) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as MIN(labels[1])::<type> AS n",
            "SELECT MAX(id, name) AS n FROM users"
                + "|Cannot infer the type of MAX(id, name) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as MAX(id, name)::<type> AS n",
            "SELECT pg_catalog.count(*) AS n FROM users"
                + "|Cannot infer the type of pg_catalog.count(*) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as pg_catalog.count(*)::<type> AS n",
            "SELECT pg_catalog.max(id) AS n FROM users"
                + "|Cannot infer the type of pg_catalog.max(id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as pg_catalog.max(id)::<type> AS n",
            "SELECT initcap(name) AS n FROM users"
                + "|Cannot infer the type of initcap(name) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as initcap(name)::<type> AS n",
            "SELECT pg_catalog.count(*) FILTER (WHERE id > 1) AS n FROM users"
                + "|Cannot infer the type of pg_catalog.count(*) FILTER (WHERE id > 1) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (pg_catalog.count(*) FILTER (WHERE id > 1))::<type> AS n",
            "SELECT count(id, name) FILTER (WHERE id > 1) AS n FROM users"
                + "|Cannot infer the type of count(id, name) FILTER (WHERE id > 1) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (count(id, name) FILTER (WHERE id > 1))::<type> AS n",
            "SELECT SUM(id) FILTER (WHERE id > 1) AS n FROM users"
                + "|Cannot infer the type of SUM(id) FILTER (WHERE id > 1) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (SUM(id) FILTER (WHERE id > 1))::<type> AS n",
            "SELECT count(*) FILTER (WHERE id > 1) OVER () AS n FROM users"
                + "|Cannot infer the type of count(*) FILTER (WHERE id > 1) OVER () in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (count(*) FILTER (WHERE id > 1) OVER ())::<type> AS n",
            "SELECT MAX(tags) AS n FROM users"
                + "|Column 'tags' has unsupported type JSONB[]"
        }
    )
    void shouldRejectUnsupportedAggregateProjectionForm(String sql, String message) {
        Query query = new Query("CountUsers", QueryType.ONE, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, aggregateSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * The computed-projection rejection quotes the user's own expression and
     * alias rather than a fixed example: the expression as the query writes it,
     * cast directly where the query writes it as a call, a {@code nullif}
     * PostgreSQL states as an operation of its own included, and in parentheses
     * otherwise, followed by {@code <type>} for the user to fill in and the
     * query's own alias, or {@code <alias>} where the query writes none.
     *
     * <p>A value function is quoted with the precision it writes, which
     * PostgreSQL states in the node rather than as a location, so the alias
     * written after that precision is the query's own.
     */
    @Test
    void shouldQuoteTheProjectionAndItsAliasInTheComputedProjectionRejection() {
        assertEquals(
            "Cannot infer the type of initcap(name) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as initcap(name)::<type> AS cased",
            aggregateRejection("SELECT initcap(name) AS cased FROM users")
        );

        assertEquals(
            "Cannot infer the type of nullif(visits ^ score, 0) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as nullif(visits ^ score, 0)::<type> AS s",
            aggregateRejection("SELECT nullif(visits ^ score, 0) AS s FROM users")
        );

        assertEquals(
            "Cannot infer the type of current_time(3) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (current_time(3))::<type> AS d",
            aggregateRejection("SELECT current_time(3) AS d FROM users")
        );

        assertEquals(
            "Cannot infer the type of current_time in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (current_time)::<type> AS <alias>",
            aggregateRejection("SELECT current_time FROM users")
        );

        assertEquals(
            "Cannot infer the type of visits ^ score in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (visits ^ score)::<type> AS <alias>",
            aggregateRejection("SELECT visits ^ score FROM users")
        );

        assertEquals(
            "Cannot infer the type of visits ^ score in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (visits ^ score)::<type> AS \"My Power\"",
            aggregateRejection("SELECT visits ^ score AS \"My Power\" FROM users")
        );
    }

    /**
     * The cast the rejection names is accepted once the user writes a type and,
     * where the query wrote none, an alias in place of the quoted placeholders,
     * so the named fix compiles.
     */
    @Test
    void shouldAcceptTheQuotedComputedProjectionCast() {
        String function = "SELECT initcap(name)::text AS cased FROM users";

        assertEquals(
            List.of(new QueryColumn("cased", ColumnType.TEXT, true)),
            analyzer.analyze(
                new Query("ListCasedNames", QueryType.MANY, function),
                PARSER.parse(function),
                aggregateSchema
            )
                .columns()
        );

        String arithmetic = "SELECT (visits + score)::int AS total FROM users";

        assertEquals(
            List.of(new QueryColumn("total", ColumnType.INTEGER, true)),
            analyzer.analyze(
                new Query("ListTotals", QueryType.MANY, arithmetic),
                PARSER.parse(arithmetic),
                aggregateSchema
            )
                .columns()
        );
    }

    /** One analyzed read of the schema whose columns a projected aggregate reads. */
    private QueryModel analyzeAggregates(String sql) {
        return analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            aggregateSchema
        );
    }

    /** The rejection one read of the aggregate schema reports. */
    private String aggregateRejection(String sql) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        return assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, aggregateSchema)
        )
            .getMessage();
    }

    /**
     * A catalogue call whose result type is fixed is typed without a cast:
     * {@code now}, {@code gen_random_uuid}, and {@code nextval}, which never
     * return {@code NULL}, the advisory lock, which is strict and so reads no
     * {@code NULL} where every key does, and the ranking window functions,
     * which count rows rather than read them. The name is matched
     * case-insensitively, and an untyped literal and an argument of no type are
     * accepted where the result does not depend on them.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT now() AS n|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT NOW() AS n|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT gen_random_uuid() AS n|UUID|false",
            "SELECT nextval('event_id_seq') AS n|BIGINT|false",
            "SELECT nextval(tags) AS n FROM events|BIGINT|true",
            "SELECT pg_try_advisory_xact_lock(id) AS n FROM events|BOOLEAN|false",
            "SELECT pg_try_advisory_xact_lock(visits) AS n FROM events|BOOLEAN|false",
            "SELECT pg_try_advisory_xact_lock(score) AS n FROM events|BOOLEAN|true",
            "SELECT pg_try_advisory_xact_lock(total) AS n FROM events|BOOLEAN|true",
            "SELECT pg_try_advisory_xact_lock('42') AS n|BOOLEAN|false",
            "SELECT pg_try_advisory_xact_lock(visits, visits) AS n FROM events|BOOLEAN|false",
            "SELECT pg_try_advisory_xact_lock(visits, score) AS n FROM events|BOOLEAN|true",
            "SELECT row_number() OVER (ORDER BY id) AS n FROM events|BIGINT|false",
            "SELECT rank() OVER (ORDER BY score) AS n FROM events|BIGINT|false",
            "SELECT DENSE_RANK() OVER (ORDER BY score) AS n FROM events|BIGINT|false"
        }
    )
    void shouldTypeACatalogueCallOfAFixedResultType(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code lower}, {@code upper}, and {@code trim} are a {@code TEXT} of
     * every text argument PostgreSQL 16 defines them for — {@code text},
     * {@code varchar}, {@code char(n)}, and {@code citext} — and of an untyped
     * literal, and each is non-null where every argument reads no {@code NULL}.
     * {@code trim} accepts its characters and its string alike, in each
     * spelling the parser reports.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT lower(label) AS n FROM events|TEXT|false",
            "SELECT LOWER(label) AS n FROM events|TEXT|false",
            "SELECT upper(label) AS n FROM events|TEXT|false",
            "SELECT lower(note) AS n FROM events|TEXT|true",
            "SELECT lower(nickname) AS n FROM events|TEXT|true",
            "SELECT lower(code) AS n FROM events|TEXT|true",
            "SELECT lower(handle) AS n FROM events|TEXT|true",
            "SELECT lower(tags) AS n FROM events|TEXT|true",
            "SELECT lower('X') AS n|TEXT|false",
            "SELECT lower(NULL) AS n|TEXT|true",
            "SELECT trim(label) AS n FROM events|TEXT|false",
            "SELECT TRIM(label) AS n FROM events|TEXT|false",
            "SELECT trim(note) AS n FROM events|TEXT|true",
            "SELECT trim(BOTH ' ' FROM label) AS n FROM events|TEXT|false",
            "SELECT trim(TRAILING note FROM label) AS n FROM events|TEXT|true",
            "SELECT trim(' ' FROM label) AS n FROM events|TEXT|false",
            "SELECT trim(label, ' ') AS n FROM events|TEXT|false"
        }
    )
    void shouldTypeATextCatalogueCallFromItsArguments(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code date_trunc} takes its unit and its time zone as {@code lower}
     * takes its argument and its result type from the truncated value and from
     * whether a time zone is written, as PostgreSQL 16 defines it: a
     * {@code timestamp} alone stays a {@code timestamp}, an {@code interval}
     * stays an {@code interval}, and a {@code date}, a {@code timestamptz}, and
     * every value written beside a time zone are a {@code timestamptz}. It is
     * strict, so it reads no {@code NULL} where every argument does.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT date_trunc('day', at_local) AS n FROM events|TIMESTAMP|true",
            "SELECT date_trunc('day', at_zoned) AS n FROM events|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT date_trunc('day', at_day) AS n FROM events|TIMESTAMP_WITH_TIME_ZONE|true",
            "SELECT date_trunc('hour', span) AS n FROM events|INTERVAL|true",
            "SELECT DATE_TRUNC('day', at_zoned) AS n FROM events|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT date_trunc(note, at_zoned) AS n FROM events|TIMESTAMP_WITH_TIME_ZONE|true",
            "SELECT date_trunc('day', at_zoned, 'UTC') AS n FROM events"
                + "|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT date_trunc('day', at_local, 'UTC') AS n FROM events"
                + "|TIMESTAMP_WITH_TIME_ZONE|true",
            "SELECT date_trunc('day', at_zoned, note) AS n FROM events"
                + "|TIMESTAMP_WITH_TIME_ZONE|true"
        }
    )
    void shouldTypeDateTruncFromItsValueAndItsTimeZone(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code coalesce}, {@code greatest}, and {@code least} are the common type
     * of their arguments and read no {@code NULL} as soon as one argument does.
     * An untyped literal takes no part in that type and arguments of one type
     * have it, while scalar numeric arguments of different types widen to the
     * widest of them, which is PostgreSQL 16's own resolution; an integer
     * literal is the narrowest integer type that holds it, with or without a
     * sign, and one written with a decimal point or an exponent is
     * {@code numeric}.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT coalesce(note, label) AS n FROM events|TEXT|false",
            "SELECT COALESCE(note, note) AS n FROM events|TEXT|true",
            "SELECT coalesce(note, 'x') AS n FROM events|TEXT|false",
            "SELECT coalesce(note, NULL) AS n FROM events|TEXT|true",
            "SELECT coalesce('x', 'y') AS n|TEXT|false",
            "SELECT coalesce(NULL, NULL) AS n|TEXT|true",
            "SELECT coalesce(active, TRUE) AS n FROM events|BOOLEAN|false",
            "SELECT coalesce(score, 0) AS n FROM events|INTEGER|false",
            "SELECT coalesce(score, -1) AS n FROM events|INTEGER|false",
            "SELECT coalesce(score, 2147483648) AS n FROM events|BIGINT|false",
            "SELECT coalesce(score, 9223372036854775808) AS n FROM events|DECIMAL|false",
            "SELECT coalesce(score, 1.5) AS n FROM events|DECIMAL|false",
            "SELECT coalesce(amount, 1e3) AS n FROM events|DECIMAL|false",
            "SELECT coalesce(score, total) AS n FROM events|BIGINT|true",
            "SELECT coalesce(amount, ratio) AS n FROM events|REAL|true",
            "SELECT coalesce(amount, weight) AS n FROM events|DOUBLE_PRECISION|true",
            "SELECT coalesce(score, visits, total, amount, ratio, weight) AS n FROM events"
                + "|DOUBLE_PRECISION|false",
            "SELECT greatest(score, visits) AS n FROM events|INTEGER|false",
            "SELECT greatest(score, visits, total) AS n FROM events|BIGINT|false",
            "SELECT least(note, label) AS n FROM events|TEXT|false",
            "SELECT least(at_zoned, at_zoned) AS n FROM events|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT greatest(document, document) AS n FROM events|JSONB|true"
        }
    )
    void shouldTypeACommonTypeCatalogueCallFromItsArguments(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code lag} and {@code lead} are the type of the value they read, or the
     * common type of that value and the default beside it, with the offset
     * between them a {@code smallint}, an {@code integer}, or an untyped
     * literal, and {@code first_value} and {@code last_value} are the type of
     * the value they read. Each is nullable however its arguments read, because
     * the row it reads may be absent from the window frame.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT lag(score) OVER (ORDER BY id) AS n FROM events|SMALLINT|true",
            "SELECT lead(label) OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT LAG(label) OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT lag(score, 1) OVER (ORDER BY id) AS n FROM events|SMALLINT|true",
            "SELECT lag(label, visits) OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT lag(label, score) OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT lag(label, '1') OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT lag(score, 1, 0) OVER (ORDER BY id) AS n FROM events|INTEGER|true",
            "SELECT lead(label, 1, note) OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT lag(label, 1, 'x') OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT first_value(score) OVER (ORDER BY id) AS n FROM events|SMALLINT|true",
            "SELECT last_value(label) OVER (ORDER BY id) AS n FROM events|TEXT|true",
            "SELECT first_value(label) OVER (PARTITION BY note ORDER BY id) AS n FROM events"
                + "|TEXT|true"
        }
    )
    void shouldTypeAWindowValueCatalogueCallFromItsArguments(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * An argument that is itself a catalogue call or an aggregate this subset
     * types carries that call's own result type and nullness, so a nested call
     * types the call around it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT lower(trim(label)) AS n FROM events|TEXT|false",
            "SELECT coalesce(lower(note), label) AS n FROM events|TEXT|false",
            "SELECT lower(coalesce(note, label)) AS n FROM events|TEXT|false",
            "SELECT coalesce(lower(note), note) AS n FROM events|TEXT|true",
            "SELECT date_trunc('day', coalesce(at_zoned, at_zoned)) AS n FROM events"
                + "|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT coalesce(COUNT(*), 0) AS n FROM events|BIGINT|false",
            "SELECT coalesce(SUM(total), 0) AS n FROM events|DECIMAL|false",
            "SELECT coalesce(AVG(score), 0) AS n FROM events|DECIMAL|false",
            "SELECT coalesce(MIN(at_day), at_day) AS n FROM events|DATE|true",
            "SELECT lower(MAX(label)) AS n FROM events|TEXT|true"
        }
    )
    void shouldTypeACatalogueCallFromItsNestedCallAndAggregateArguments(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * A common type keeps the enum type and the array spelling its arguments
     * state, because arguments of one type have that type however it is
     * declared.
     */
    @Test
    void shouldKeepTheEnumTypeAndArraySpellingOfACommonType() {
        assertEquals(
            List.of(new QueryColumn("n", ColumnType.ENUM, true, "event_state")),
            catalogueColumns("SELECT coalesce(state, state) AS n FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.VARCHAR, true, null, true)),
            catalogueColumns("SELECT greatest(labels, labels) AS n FROM events")
        );
    }

    /**
     * A placeholder argument takes the type its position states and reads no
     * {@code NULL} unless the query tests its logical parameter for null,
     * wherever that test is written, because such a parameter is non-null and
     * so fails before the statement runs. An uncast placeholder at such a
     * position is typed by it, and one at a position that states no type is
     * still rejected unless another occurrence types it.
     */
    @Test
    void shouldReadACatalogueCallOfAPlaceholderArgument() {
        assertEquals(
            List.of(new QueryColumn("locked", ColumnType.BOOLEAN, false)),
            catalogueColumns("SELECT pg_try_advisory_xact_lock($1::bigint) AS locked")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns("SELECT lower(:name::text) AS n")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, true)),
            catalogueColumns(
                "SELECT lower(:name::text) AS n FROM events"
                    + " WHERE :name IS NULL OR label = :name"
            ),
            "a parameter the query tests for null leaves the call nullable"
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns("SELECT lower($1) AS n FROM events WHERE label = $1"),
            "an uncast placeholder another occurrence types is read at its position"
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns("SELECT lower($1) AS n"),
            "the position itself types an uncast placeholder of its own"
        );

        assertEquals(
            "Cannot infer the type of :name in coalesce(:name, label);"
                + " state it with a cast, such as :name::<type>",
            catalogueRejection("SELECT id FROM events WHERE label = coalesce(:name, label)"),
            "a position that states no placeholder type keeps the rejection"
        );
    }

    /**
     * An uncast placeholder that is a direct argument of a catalogue call, at a
     * position the catalogue states a placeholder type for, is typed by that
     * position wherever the call stands, because PostgreSQL 16 infers that type
     * there. It is named after its own placeholder, which for an indexed one is
     * its index, and is non-null, because nothing in the query tests it for
     * null.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM events WHERE label = lower(:name)|name TEXT non-null",
            "SELECT id FROM events WHERE label = upper(:name)|name TEXT non-null",
            "SELECT id FROM events WHERE label = trim(:name)|name TEXT non-null",
            "SELECT id FROM events WHERE label = trim(:chars FROM label)"
                + "|chars TEXT non-null",
            "SELECT id FROM events WHERE label = trim(BOTH ' ' FROM :name)"
                + "|name TEXT non-null",
            "SELECT id FROM events WHERE label = trim(BOTH FROM :name)|name TEXT non-null",
            "SELECT id FROM events WHERE at_zoned = date_trunc(:unit, at_zoned)"
                + "|unit TEXT non-null",
            "SELECT id FROM events WHERE at_zoned = date_trunc(:unit, at_local, :zone)"
                + "|unit TEXT non-null, zone TEXT non-null",
            "SELECT pg_try_advisory_xact_lock(:key) AS locked|key BIGINT non-null",
            "SELECT pg_try_advisory_xact_lock($1) AS locked|param1 BIGINT non-null",
            "SELECT pg_try_advisory_xact_lock(:first, :second) AS locked"
                + "|first INTEGER non-null, second INTEGER non-null",
            "SELECT lag(score, :step) OVER (ORDER BY id) AS p FROM events"
                + "|step INTEGER non-null",
            "SELECT lead(score, :step, score) OVER (ORDER BY id) AS p FROM events"
                + "|step INTEGER non-null",
            "SELECT lower(:name) AS n|name TEXT non-null",
            "SELECT e.id FROM events e JOIN events f ON f.label = lower(:name)"
                + "|name TEXT non-null",
            "UPDATE events SET label = lower(:name)|name TEXT non-null",
            "INSERT INTO events (id, label) VALUES (1, lower(:name))|name TEXT non-null"
        }
    )
    void shouldTypeAnUncastPlaceholderFromItsCataloguePosition(String sql, String parameters) {
        assertEquals(parameters, catalogueParameters(sql));
    }

    /**
     * A call-typed occurrence states its type itself, so it stays a bare
     * {@code ?}, and the parameter it types is the one an uncast occurrence
     * elsewhere takes, with that type written at it.
     */
    @Test
    void shouldExecuteACallArgumentWithoutAWrittenType() {
        assertEquals(
            "SELECT id FROM events WHERE label = lower(?)",
            catalogueSql("SELECT id FROM events WHERE label = lower(:name)")
        );

        assertEquals(
            "name TEXT non-null",
            catalogueParameters("SELECT lower(:name) AS n FROM events ORDER BY :name")
        );

        assertEquals(
            "SELECT lower(?) AS n FROM events ORDER BY ?::text",
            catalogueSql("SELECT lower(:name) AS n FROM events ORDER BY :name"),
            "an uncast occurrence elsewhere takes the parameter the call typed"
        );
    }

    /**
     * A clause and a cast type a parameter before its call does, and they type
     * it wherever the query states them, so every query that compiles without
     * this rule keeps the parameter and the executable statement it has.
     */
    @Test
    void shouldTypeACallArgumentOnlyWhereNoClauseOrCastTypesItsParameter() {
        assertEquals(
            "label TEXT non-null",
            catalogueParameters("SELECT lower($1) AS n FROM events WHERE label = $1")
        );

        assertEquals(
            "SELECT lower(?::text) AS n FROM events WHERE label = ?",
            catalogueSql("SELECT lower($1) AS n FROM events WHERE label = $1")
        );

        assertEquals(
            "nickname VARCHAR non-null",
            catalogueParameters(
                "SELECT id FROM events WHERE nickname = $1 AND label = lower($1)"
            ),
            "a clause types and names the parameter its call would type otherwise"
        );

        assertEquals(
            "label VARCHAR non-null",
            catalogueParameters(
                "SELECT lower($1) AS n FROM events WHERE label = $1::varchar"
            ),
            "a cast types the parameter its call would type otherwise"
        );

        assertEquals(
            "name VARCHAR non-null",
            catalogueParameters("SELECT lower(:name::varchar) AS n"),
            "the cast of the argument itself types it"
        );
    }

    /**
     * Two occurrences of one parameter that two catalogue positions type
     * differently are rejected as conflicting, as two clause-typed occurrences
     * are.
     */
    @Test
    void shouldRejectTwoCataloguePositionsOfConflictingTypes() {
        assertEquals(
            "Placeholder :key has conflicting types: String and Long"
                + "; write the same cast at every use, such as :key::<type>,"
                + " or use two placeholders",
            catalogueRejection(
                "SELECT trim(:key) AS t, pg_try_advisory_xact_lock(:key) AS locked"
            )
        );
    }

    /**
     * A placeholder at a catalogue position that states no type of its own —
     * every position whose type PostgreSQL 16 takes from the arguments rather
     * than from the position — keeps the rejection it has, naming where the
     * query writes it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM events WHERE label = coalesce(:x, label)"
                + "|:x|coalesce(:x, label)",
            "SELECT id FROM events WHERE label = greatest(:x, label)"
                + "|:x|greatest(:x, label)",
            "SELECT id FROM events WHERE label = least(:x, label)|:x|least(:x, label)",
            "SELECT id FROM events WHERE id = nextval(:x)|:x|nextval(:x)",
            "SELECT id FROM events WHERE at_zoned = date_trunc('day', :x)"
                + "|:x|date_trunc('day', :x)",
            "SELECT id FROM events ORDER BY lag(:x) OVER (ORDER BY id)|:x|lag(:x)",
            "SELECT id FROM events ORDER BY lag(score, 1, :x) OVER (ORDER BY id)"
                + "|:x|lag(score, 1, :x)",
            "SELECT id FROM events ORDER BY first_value(:x) OVER (ORDER BY id)"
                + "|:x|first_value(:x)",
            "SELECT id FROM events ORDER BY last_value(:x) OVER (ORDER BY id)"
                + "|:x|last_value(:x)"
        }
    )
    void shouldRejectAPlaceholderAtACataloguePositionThatStatesNoType(
        String sql,
        String placeholder,
        String enclosing
    ) {
        assertEquals(
            "Cannot infer the type of %s in %s; state it with a cast, such as %s::<type>"
                .formatted(placeholder, enclosing, placeholder),
            catalogueRejection(sql)
        );
    }

    /** A bound of one of PostgreSQL's own ranges can be missing, so it is always nullable. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "lower(stay)|DATE|true",
            "upper(s.stay)|DATE|true",
            "lower(numrange(1.5, 2))|DECIMAL|true",
            "upper('[1,3)'::int4range)|INTEGER|true",
            "coalesce(lower(stay), current_date)|DATE|false",
            "upper(stay) - lower(stay)|INTEGER|true"
        }
    )
    void shouldTypeABoundOfABuiltInRange(String bound, ColumnType type, boolean nullable) {
        assertEquals(
            List.of(new QueryColumn("a", type, nullable)),
            rangeColumns("SELECT " + bound + " AS a FROM stays s")
        );
    }

    /**
     * {@code lower} and {@code upper} of another range return the type of its
     * bounds, which sqlcj does not know, so such a call needs a cast. A range
     * type can have any name.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "lower(ratios)",
            "lower(stay * daterange('2026-01-01', '2026-02-01'))",
            "lower(coalesce(stay, stay))",
            "lower(nullif(stay, 'empty'))",
            "max(lower(nullif(stay, 'empty')))",
            "upper(CASE WHEN title = 'a' THEN stay END)",
            "max(lower(CASE WHEN title = 'a' THEN NULL ELSE stay END))",
            "lower(greatest(stay, stay))",
            "max(lower(stays[1]))",
            "max(lower((SELECT x.stay FROM stays x LIMIT 1)))",
            "string_agg(lower((SELECT x.stay FROM stays x LIMIT 1)), ',')"
        }
    )
    void shouldRequireACastOfARangeBound(String bound) {
        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> rangeColumns("SELECT " + bound + " AS a FROM stays s")
        );

        assertTrue(
            exception.getMessage().contains("such as " + bound + "::<type> AS a"),
            exception.getMessage()
        );
    }

    @Test
    void shouldAcceptACastOfARangeBound() {
        assertEquals(
            List.of(new QueryColumn("a", ColumnType.DATE, true)),
            rangeColumns("SELECT lower(stay)::date AS a FROM stays")
        );
    }

    /** Every other argument of no known type is still read as a text. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "lower(owner)",
            "upper(kind)",
            "lower(concat_ws(' ', title, title))",
            "lower(current_user)",
            "lower(left(title, 2))",
            "lower(nullif(owner, 'x'))",
            "lower(CASE WHEN title = 'a' THEN kind END)",
            "lower((SELECT x.owner FROM stays x LIMIT 1))",
            "lower((SELECT x.title FROM stays x JOIN stays y ON y.title = x.title))",
            "lower((SELECT d.t FROM (SELECT initcap(x.title) AS t FROM stays x) d))",
            "lower((SELECT 'a'))"
        }
    )
    void shouldTypeACaseChangeOfAnUnknownText(String call) {
        assertEquals(
            List.of(new QueryColumn("a", ColumnType.TEXT, true)),
            rangeColumns("SELECT " + call + " AS a FROM stays")
        );
    }

    private List<QueryColumn> rangeColumns(String sql) {
        Schema schema = new Schema(
            List.of(
                new Table(
                    "stays",
                    List.of(
                        new Column("stay", null, false, "DATERANGE"),
                        new Column("stays", null, false, "DATERANGE[]"),
                        new Column("ratios", null, true, "FLOATRANGE"),
                        new Column("owner", null, false, "NAME"),
                        new Column("kind", null, true, "\"char\""),
                        new Column("title", ColumnType.TEXT, false)
                    ),
                    List.of()
                )
            )
        );

        return analyzer.analyze(
            new Query("Bounds", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        )
            .columns();
    }

    /**
     * A {@code trim} written without characters is read as the spelling it is,
     * which is the trimmed string alone, wherever the query writes it: the
     * parse tree reports no characters expression there, and the walks that
     * read one stop at such a call instead of failing.
     */
    @Test
    void shouldReadATrimWrittenWithoutCharacters() {
        assertEquals(
            List.of(new QueryColumn("t", ColumnType.TEXT, false)),
            catalogueColumns("SELECT trim(BOTH FROM label) AS t FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            catalogueColumns(
                "SELECT e.id FROM events e JOIN events f ON trim(BOTH FROM e.label) = f.label"
            )
        );

        assertEquals(
            "name TEXT non-null",
            catalogueParameters(
                "SELECT e.id FROM events e JOIN events f"
                    + " ON f.label = trim(BOTH FROM :name)"
            )
        );
    }

    /**
     * A call the catalogue types no result of keeps the computed-projection
     * rejection exactly as it had it: a typed argument the position does not
     * accept, an argument of no type where the result depends on it, arguments
     * that resolve to no single type, a call of another arity, a qualified name,
     * a function outside the catalogue, and every spelling the catalogue does
     * not read — {@code DISTINCT}, an {@code ORDER BY} inside the call, a named
     * argument, {@code IGNORE NULLS}, a window call of a plain name, and a plain
     * call of a window name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT lower(visits) AS n FROM events"
                + "|Cannot infer the type of lower(visits) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(visits)::<type> AS n",
            "SELECT lower(now()) AS n"
                + "|Cannot infer the type of lower(now()) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(now())::<type> AS n",
            "SELECT lower(labels) AS n FROM events"
                + "|Cannot infer the type of lower(labels) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(labels)::<type> AS n",
            "SELECT lower(label, label) AS n FROM events"
                + "|Cannot infer the type of lower(label, label) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(label, label)::<type> AS n",
            "SELECT coalesce(nickname, note) AS n FROM events"
                + "|Cannot infer the type of coalesce(nickname, note) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as coalesce(nickname, note)::<type> AS n",
            "SELECT coalesce(labels, label) AS n FROM events"
                + "|Cannot infer the type of coalesce(labels, label) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as coalesce(labels, label)::<type> AS n",
            "SELECT coalesce(tags, label) AS n FROM events"
                + "|Cannot infer the type of coalesce(tags, label) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as coalesce(tags, label)::<type> AS n",
            "SELECT greatest(payload, payload) AS n FROM events"
                + "|Cannot infer the type of greatest(payload, payload) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as greatest(payload, payload)::<type> AS n",
            "SELECT date_trunc('day', '2026-01-01') AS n"
                + "|Cannot infer the type of date_trunc('day', '2026-01-01') in SELECT;"
                + " state it with a cast and an alias,"
                + " such as date_trunc('day', '2026-01-01')::<type> AS n",
            "SELECT date_trunc('day', at_zoned, 1) AS n FROM events"
                + "|Cannot infer the type of date_trunc('day', at_zoned, 1) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as date_trunc('day', at_zoned, 1)::<type> AS n",
            "SELECT date_trunc('hour', span, 'UTC') AS n FROM events"
                + "|Cannot infer the type of date_trunc('hour', span, 'UTC') in SELECT;"
                + " state it with a cast and an alias,"
                + " such as date_trunc('hour', span, 'UTC')::<type> AS n",
            "SELECT nextval(id) AS n FROM events"
                + "|Cannot infer the type of nextval(id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as nextval(id)::<type> AS n",
            "SELECT now(id) AS n FROM events"
                + "|Cannot infer the type of now(id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as now(id)::<type> AS n",
            "SELECT pg_try_advisory_xact_lock(visits, id) AS n FROM events"
                + "|Cannot infer the type of pg_try_advisory_xact_lock(visits, id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as pg_try_advisory_xact_lock(visits, id)::<type> AS n",
            "SELECT pg_catalog.lower(label) AS n FROM events"
                + "|Cannot infer the type of pg_catalog.lower(label) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as pg_catalog.lower(label)::<type> AS n",
            "SELECT initcap(label) AS n FROM events"
                + "|Cannot infer the type of initcap(label) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as initcap(label)::<type> AS n",
            "SELECT initcap(xmin) AS n FROM events"
                + "|Cannot infer the type of initcap(xmin) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as initcap(xmin)::<type> AS n",
            "SELECT lower(DISTINCT label) AS n FROM events"
                + "|Cannot infer the type of lower(DISTINCT label) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(DISTINCT label)::<type> AS n",
            "SELECT lower(label ORDER BY id) AS n FROM events"
                + "|Cannot infer the type of lower(label ORDER BY id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(label ORDER BY id)::<type> AS n",
            "SELECT lower(s => label) AS n FROM events"
                + "|Cannot infer the type of lower(s => label) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(s => label)::<type> AS n",
            "SELECT lag('x') OVER (ORDER BY id) AS n FROM events"
                + "|Cannot infer the type of lag('x') OVER (ORDER BY id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (lag('x') OVER (ORDER BY id))::<type> AS n",
            "SELECT lag(score, id) OVER (ORDER BY id) AS n FROM events"
                + "|Cannot infer the type of lag(score, id) OVER (ORDER BY id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (lag(score, id) OVER (ORDER BY id))::<type> AS n",
            "SELECT first_value('x') OVER (ORDER BY id) AS n FROM events"
                + "|Cannot infer the type of first_value('x') OVER (ORDER BY id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (first_value('x') OVER (ORDER BY id))::<type> AS n",
            "SELECT first_value(label, 1) OVER (ORDER BY id) AS n FROM events"
                + "|Cannot infer the type of first_value(label, 1) OVER (ORDER BY id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (first_value(label, 1) OVER (ORDER BY id))::<type> AS n",
            "SELECT lower(label) OVER () AS n FROM events"
                + "|Cannot infer the type of lower(label) OVER () in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (lower(label) OVER ())::<type> AS n",
            "SELECT row_number() AS n FROM events"
                + "|Cannot infer the type of row_number() in SELECT;"
                + " state it with a cast and an alias,"
                + " such as row_number()::<type> AS n",
            "SELECT row_number(id) OVER (ORDER BY id) AS n FROM events"
                + "|Cannot infer the type of row_number(id) OVER (ORDER BY id) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as (row_number(id) OVER (ORDER BY id))::<type> AS n"
        }
    )
    void shouldKeepTheComputedProjectionRejectionForAnUntypedCall(String sql, String message) {
        assertEquals(message, catalogueRejection(sql));
    }

    /**
     * A catalogue call written without an alias needs none, because it names
     * its own result column after the name PostgreSQL 16 gives it, and keeps
     * the type and the nullability its aliased form has.
     *
     * <p>The name is the one PostgreSQL stores the called function under, which
     * a plain and a window call alike take their own function's name from, and
     * which {@code trim} spells {@code btrim} written as {@code trim(x)} and
     * with {@code BOTH}, {@code ltrim} with {@code LEADING}, and {@code rtrim}
     * with {@code TRAILING}. A call the grammar writes as a node of its own is
     * named after the function it is: {@code coalesce}, {@code greatest},
     * {@code least}, {@code nullif}, {@code current_date}, and {@code extract}.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT now()|now|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT NOW()|now|TIMESTAMP_WITH_TIME_ZONE|false",
            "SELECT lower(label) FROM events|lower|TEXT|false",
            "SELECT LOWER(note) FROM events|lower|TEXT|true",
            "SELECT row_number() OVER (ORDER BY id) FROM events|row_number|BIGINT|false",
            "SELECT lag(score) OVER (ORDER BY id) FROM events|lag|SMALLINT|true",
            "SELECT md5(label) FROM events|md5|TEXT|false",
            "SELECT nullif(label, 'x') FROM events|nullif|TEXT|true",
            "SELECT current_date|current_date|DATE|false",
            "SELECT CURRENT_DATE|current_date|DATE|false",
            "SELECT extract(YEAR FROM at_day) FROM events|extract|DECIMAL|true",
            "SELECT trim(label) FROM events|btrim|TEXT|false",
            "SELECT trim(BOTH ' ' FROM label) FROM events|btrim|TEXT|false",
            "SELECT trim(LEADING ' ' FROM label) FROM events|ltrim|TEXT|false",
            "SELECT trim(TRAILING ' ' FROM label) FROM events|rtrim|TEXT|false",
            "SELECT coalesce(note, label) FROM events|coalesce|TEXT|false",
            "SELECT greatest(score, visits) FROM events|greatest|INTEGER|false",
            "SELECT least(note, label) FROM events|least|TEXT|false"
        }
    )
    void shouldNameAnUnaliasedCatalogueCallAfterTheNamePostgresGivesIt(
        String sql,
        String name,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn(name, type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * A call this catalogue types no result of stays a computed projection
     * whether or not the query writes an alias on it, because the type is
     * resolved before the item is named at all, so it says why rather than
     * naming a column it has no type for.
     */
    @Test
    void shouldKeepTheComputedProjectionRejectionForAnUnaliasedUntypedCall() {
        assertEquals(
            "Cannot infer the type of lower(visits) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as lower(visits)::<type> AS <alias>",
            catalogueRejection("SELECT lower(visits) FROM events")
        );
    }

    /**
     * The name PostgreSQL gives an unaliased catalogue call is the name it
     * stores for the column, so every position that reads the projection reads
     * it under that name: a derived source exposes it as a column of its own
     * and expands it through a wildcard as a delimited identifier, a
     * {@code WITH} body exposes it to the query that reads the name, and the
     * leftmost branch of a set operation names the paired column.
     */
    @Test
    void shouldExposeAnUnaliasedCatalogueCallUnderItsStoredName() {
        String derived = "SELECT s.btrim FROM (SELECT trim(label) FROM events) s";

        assertEquals(
            List.of(new QueryColumn("btrim", ColumnType.TEXT, false)),
            catalogueColumns(derived)
        );

        assertEquals(derived, catalogueModel(derived).executableSql());

        QueryModel expanded = catalogueModel(
            "SELECT * FROM (SELECT trim(label) FROM events) s"
        );

        assertEquals(
            List.of(new QueryColumn("btrim", ColumnType.TEXT, false)),
            expanded.columns()
        );

        assertTrue(
            expanded.executableSql().contains("SELECT \"s\".\"btrim\""),
            expanded.executableSql()
        );

        assertEquals(
            List.of(new QueryColumn("lower", ColumnType.TEXT, false)),
            catalogueColumns(
                "WITH recent AS (SELECT lower(label) FROM events) SELECT lower FROM recent"
            )
        );

        assertEquals(
            List.of(new QueryColumn("md5", ColumnType.TEXT, false)),
            catalogueColumns(
                "SELECT md5(label) FROM events UNION ALL SELECT md5(label) FROM events"
            )
        );
    }

    /**
     * An unaliased catalogue call takes the name PostgreSQL gives its column,
     * so a projection another of whose result columns already takes that name,
     * compared ignoring case and through the columns a wildcard expands, is
     * rejected naming the first such call it writes, which an alias fixes.
     */
    @Test
    void shouldRejectAnUnaliasedCatalogueCallWhoseNameAnotherColumnTakes() {
        assertEquals(
            "lower(label) requires a result alias, such as lower(label) AS <alias>.",
            catalogueRejection("SELECT lower(label), lower(note) FROM events")
        );

        assertEquals(
            "lower(label) requires a result alias, such as lower(label) AS <alias>.",
            catalogueRejection("SELECT id AS lower, lower(label) FROM events")
        );

        assertEquals(
            "lower(label) requires a result alias, such as lower(label) AS <alias>.",
            catalogueRejection("SELECT lower(label), id AS lower FROM events")
        );

        assertEquals(
            "lower(label) requires a result alias, such as lower(label) AS <alias>.",
            catalogueRejection("SELECT id AS \"Lower\", lower(label) FROM events")
        );

        assertEquals(
            "lower(s.label) requires a result alias, such as lower(s.label) AS <alias>.",
            catalogueRejection(
                "SELECT s.lower, lower(s.label) FROM (SELECT lower(label), label FROM events) s"
            )
        );

        assertEquals(
            "lower(s.label) requires a result alias, such as lower(s.label) AS <alias>.",
            catalogueRejection(
                "SELECT s.*, lower(s.label) FROM (SELECT lower(label), label FROM events) s"
            )
        );

        assertEquals(
            "lower(s.label) requires a result alias, such as lower(s.label) AS <alias>.",
            catalogueRejection(
                "SELECT lower(s.label), s.* FROM (SELECT lower(label), label FROM events) s"
            )
        );
    }

    /**
     * Every item that took the name PostgreSQL gives its column is checked once
     * the whole projection has resolved, so where an aggregate's name is taken
     * beside a catalogue call's, the first such item in projection order is the
     * one rejected, with its own diagnostic.
     */
    @Test
    void shouldRejectTheFirstItemInProjectionOrderWhoseNameIsTaken() {
        assertEquals(
            "lower(label) requires a result alias, such as lower(label) AS <alias>.",
            catalogueRejection(
                "SELECT lower(label), lower(note), count(*), count(id) FROM events"
            )
        );

        assertEquals(
            "count(*) requires a result alias, such as count(*) AS total.",
            catalogueRejection(
                "SELECT count(*), count(id), lower(label), lower(note) FROM events"
            )
        );
    }

    /**
     * A catalogue call is typed wherever a projection item is resolved: at the
     * top level, in a {@code WITH} body, in a subquery source, and in a branch
     * of a set operation. A projection that names no result column — a branch
     * other than the leftmost and a position a column list on a {@code WITH}
     * name renames — may write the call without an alias, as an aggregate may.
     */
    @Test
    void shouldTypeACatalogueCallWhereverAProjectionIsResolved() {
        assertEquals(
            List.of(new QueryColumn("lowered", ColumnType.TEXT, false)),
            catalogueColumns(
                "WITH recent AS (SELECT lower(label) AS lowered FROM events)"
                    + " SELECT lowered FROM recent"
            )
        );

        assertEquals(
            List.of(new QueryColumn("lowered", ColumnType.TEXT, false)),
            catalogueColumns(
                "SELECT s.lowered FROM (SELECT lower(label) AS lowered FROM events) s"
            )
        );

        assertEquals(
            List.of(new QueryColumn("lowered", ColumnType.TEXT, false)),
            catalogueColumns(
                "SELECT lower(label) AS lowered FROM events"
                    + " UNION ALL SELECT upper(label) FROM events"
            )
        );

        assertEquals(
            List.of(new QueryColumn("lowered", ColumnType.TEXT, false)),
            catalogueColumns(
                "WITH recent (lowered) AS (SELECT lower(label) FROM events)"
                    + " SELECT lowered FROM recent"
            )
        );
    }

    /**
     * A cast over a catalogue call keeps the cast's own type and the cast
     * rule's own nullness, so every cast projection that compiles today keeps
     * its result column, and writing the call without the cast gives the
     * catalogue's type and nullness instead.
     */
    @Test
    void shouldKeepTheCastTypeAndNullnessOverACatalogueCall() {
        assertEquals(
            List.of(new QueryColumn("next", ColumnType.BIGINT, true)),
            catalogueColumns("SELECT nextval('event_id_seq')::bigint AS next")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.VARCHAR, true)),
            catalogueColumns("SELECT lower(label)::varchar AS n FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("day", ColumnType.TIMESTAMP, true)),
            catalogueColumns("SELECT date_trunc('day', at_zoned)::timestamp AS day FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("rn", ColumnType.INTEGER, true)),
            catalogueColumns(
                "SELECT (row_number() OVER (ORDER BY id))::int AS rn FROM events"
            )
        );
    }

    /**
     * A catalogue call reaches the database exactly as the query writes it, so
     * the executable statement is unchanged and the column it selects is read
     * by its alias.
     */
    @Test
    void shouldWriteACatalogueCallIntoTheExecutableStatementAsWritten() {
        String sql = "SELECT lower(label) AS lowered, now() AS read_at FROM events WHERE id = $1";

        QueryModel model = analyzer.analyze(
            new Query("ListEvents", QueryType.MANY, sql),
            PARSER.parse(sql),
            catalogueSchema
        );

        assertEquals(
            "SELECT lower(label) AS lowered, now() AS read_at FROM events WHERE id = ?",
            model.executableSql()
        );

        assertEquals(
            List.of(
                new QueryColumn("lowered", ColumnType.TEXT, false),
                new QueryColumn("read_at", ColumnType.TIMESTAMP_WITH_TIME_ZONE, false)
            ),
            model.columns()
        );
    }

    /**
     * A column argument of a catalogue call resolves against the levels in
     * scope exactly as a selected column does, so an unknown reference is
     * rejected there rather than left to the database.
     */
    @Test
    void shouldRejectAnUnknownColumnArgumentOfACatalogueCall() {
        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> catalogueColumns("SELECT lower(missing) AS n FROM events")
        );

        assertEquals("Column not found in sources events: missing", exception.getMessage());
    }

    /**
     * The operand of a cast argument reaches the database as written, as a cast
     * projection's operand does, so it is read for its nullness alone and
     * nothing in it is required to resolve: a reference no source has, such as
     * a row reference or a system column, leaves the cast nullable rather than
     * rejecting the query, while the cast keeps the type it states.
     */
    @Test
    void shouldReadACastArgumentWithoutResolvingItsOperand() {
        assertEquals(
            List.of(new QueryColumn("x", ColumnType.TEXT, true)),
            catalogueColumns("SELECT lower(e::text) AS x FROM events e")
        );

        assertEquals(
            List.of(new QueryColumn("x", ColumnType.TEXT, true)),
            catalogueColumns("SELECT lower(xmin::text) AS x FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("x", ColumnType.TEXT, false)),
            catalogueColumns("SELECT lower(label::text) AS x FROM events"),
            "an operand that resolves still states its own nullness"
        );

        assertEquals(
            List.of(new QueryColumn("x", ColumnType.TEXT, false)),
            catalogueColumns("SELECT lower(upper(label)::text) AS x FROM events"),
            "a catalogue call under a cast keeps the nullness the catalogue states"
        );

        assertEquals(
            List.of(new QueryColumn("x", ColumnType.TEXT, false)),
            catalogueColumns("SELECT lower(count(xmin)::text) AS x FROM events"),
            "a COUNT under a cast is non-null and resolves nothing"
        );
    }

    /**
     * An aggregate of a column the schema recorded without a mapped type states
     * no type as a catalogue argument rather than rejecting the query, so the
     * call around it is typed where its result does not depend on the argument
     * and keeps the computed-projection rejection where it does.
     */
    @Test
    void shouldReadAnAggregateArgumentOfAnUnmappedColumnAsUntyped() {
        assertEquals(
            List.of(new QueryColumn("x", ColumnType.TEXT, false)),
            catalogueColumns("SELECT coalesce(max(tags)::text, label) AS x FROM events")
        );

        assertEquals(
            "Cannot infer the type of coalesce(max(tags), tags) in SELECT;"
                + " state it with a cast and an alias,"
                + " such as coalesce(max(tags), tags)::<type> AS x",
            catalogueRejection("SELECT coalesce(max(tags), tags) AS x FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("x", ColumnType.TEXT, true)),
            catalogueColumns("SELECT lower(max(tags)::text) AS x FROM events"),
            "such an aggregate under a cast leaves the cast nullable"
        );

        assertEquals(
            "Column 'tags' has unsupported type JSONB[]",
            assertThrows(
                UnsupportedOperationException.class,
                () -> catalogueColumns("SELECT max(tags) AS x FROM events")
            )
                .getMessage(),
            "the aggregate projection itself keeps its own rejection"
        );
    }

    /**
     * {@code length} and {@code md5} measure one value of PostgreSQL's text
     * category — {@code text}, {@code varchar}, {@code char(n)}, and
     * {@code citext} — or one {@code bytea}, and each is strict, so it reads no
     * {@code NULL} where its argument does. An untyped literal and an argument
     * of no type are accepted, because the result does not depend on them.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT length(label) AS n FROM events|INTEGER|false",
            "SELECT LENGTH(label) AS n FROM events|INTEGER|false",
            "SELECT length(note) AS n FROM events|INTEGER|true",
            "SELECT length(nickname) AS n FROM events|INTEGER|true",
            "SELECT length(code) AS n FROM events|INTEGER|true",
            "SELECT length(handle) AS n FROM events|INTEGER|true",
            "SELECT length(avatar) AS n FROM events|INTEGER|true",
            "SELECT length('x') AS n|INTEGER|false",
            "SELECT length(tags) AS n FROM events|INTEGER|true",
            "SELECT md5(label) AS n FROM events|TEXT|false",
            "SELECT MD5(label) AS n FROM events|TEXT|false",
            "SELECT md5(note) AS n FROM events|TEXT|true",
            "SELECT md5(nickname) AS n FROM events|TEXT|true",
            "SELECT md5(code) AS n FROM events|TEXT|true",
            "SELECT md5(handle) AS n FROM events|TEXT|true",
            "SELECT md5(avatar) AS n FROM events|TEXT|true",
            "SELECT md5('x') AS n|TEXT|false",
            "SELECT md5(tags) AS n FROM events|TEXT|true"
        }
    )
    void shouldTypeAMeasuredCatalogueCallFromItsArgument(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code abs} is its argument's own numeric type and {@code round} is the
     * type PostgreSQL 16 resolves for it: a {@code numeric} of a
     * {@code numeric}, which the scale form takes alone, and the
     * {@code double precision} it prefers for every other numeric type. Each
     * value has to state its type, and each call is strict.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT abs(score) AS n FROM events|SMALLINT|true",
            "SELECT abs(visits) AS n FROM events|INTEGER|false",
            "SELECT ABS(visits) AS n FROM events|INTEGER|false",
            "SELECT abs(total) AS n FROM events|BIGINT|true",
            "SELECT abs(amount) AS n FROM events|DECIMAL|true",
            "SELECT abs(ratio) AS n FROM events|REAL|true",
            "SELECT abs(weight) AS n FROM events|DOUBLE_PRECISION|true",
            "SELECT round(amount) AS n FROM events|DECIMAL|true",
            "SELECT ROUND(amount) AS n FROM events|DECIMAL|true",
            "SELECT round(score) AS n FROM events|DOUBLE_PRECISION|true",
            "SELECT round(visits) AS n FROM events|DOUBLE_PRECISION|false",
            "SELECT round(total) AS n FROM events|DOUBLE_PRECISION|true",
            "SELECT round(ratio) AS n FROM events|DOUBLE_PRECISION|true",
            "SELECT round(weight) AS n FROM events|DOUBLE_PRECISION|true",
            "SELECT round(amount, 2) AS n FROM events|DECIMAL|true",
            "SELECT round(amount, score) AS n FROM events|DECIMAL|true",
            "SELECT round(amount, visits) AS n FROM events|DECIMAL|true",
            "SELECT round(amount, tags) AS n FROM events|DECIMAL|true"
        }
    )
    void shouldTypeANumericCatalogueCallFromItsValue(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code concat} and {@code jsonb_build_object} take arguments of any kind
     * and never return {@code NULL}, because PostgreSQL 16 skips a {@code NULL}
     * argument rather than returning one, and {@code jsonb_build_object} takes
     * an even number of them, the empty object included. {@code split_part},
     * {@code regexp_replace}, and {@code to_char} are a {@code text} of the
     * arguments PostgreSQL 16 defines each for and are strict.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT concat(label) AS n FROM events|TEXT|false",
            "SELECT CONCAT(note) AS n FROM events|TEXT|false",
            "SELECT concat(note, visits, NULL, 'x') AS n FROM events|TEXT|false",
            "SELECT concat(payload, labels, tags) AS n FROM events|TEXT|false",
            "SELECT jsonb_build_object() AS n|JSONB|false",
            "SELECT jsonb_build_object('k', note) AS n FROM events|JSONB|false",
            "SELECT jsonb_build_object('k', tags, 'j', NULL) AS n FROM events|JSONB|false",
            "SELECT split_part(label, ',', 1) AS n FROM events|TEXT|false",
            "SELECT split_part(note, ',', visits) AS n FROM events|TEXT|true",
            "SELECT split_part(code, nickname, score) AS n FROM events|TEXT|true",
            "SELECT split_part(handle, ',', tags) AS n FROM events|TEXT|true",
            "SELECT regexp_replace(label, 'a', 'b') AS n FROM events|TEXT|false",
            "SELECT regexp_replace(label, 'a', 'b', 'g') AS n FROM events|TEXT|false",
            "SELECT regexp_replace(note, 'a', 'b') AS n FROM events|TEXT|true",
            "SELECT regexp_replace(label, nickname, code) AS n FROM events|TEXT|true",
            "SELECT regexp_replace(label, 'a', 'b', tags) AS n FROM events|TEXT|true",
            "SELECT to_char(amount, '9') AS n FROM events|TEXT|true",
            "SELECT TO_CHAR(visits, '9') AS n FROM events|TEXT|false",
            "SELECT to_char(score, '9') AS n FROM events|TEXT|true",
            "SELECT to_char(total, '9') AS n FROM events|TEXT|true",
            "SELECT to_char(ratio, '9') AS n FROM events|TEXT|true",
            "SELECT to_char(weight, '9') AS n FROM events|TEXT|true",
            "SELECT to_char(at_day, 'YYYY') AS n FROM events|TEXT|true",
            "SELECT to_char(at_local, 'YYYY') AS n FROM events|TEXT|true",
            "SELECT to_char(at_zoned, 'YYYY') AS n FROM events|TEXT|false",
            "SELECT to_char(span, 'HH') AS n FROM events|TEXT|true",
            "SELECT to_char(at_zoned, note) AS n FROM events|TEXT|true",
            "SELECT to_char(tags, '9') AS n FROM events|TEXT|true"
        }
    )
    void shouldTypeATextCatalogueCallOfTheAddedFunctions(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code extract} is the {@code numeric} PostgreSQL 16 returns for every
     * field of every source it reads one from — a {@code date}, a {@code time},
     * a {@code timestamp}, a {@code timestamptz}, and an {@code interval} — and
     * is strict. The field is the string constant PostgreSQL's grammar writes,
     * whether the query spells it as a word or as a string.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT extract(YEAR FROM at_day) AS n FROM events|DECIMAL|true",
            "SELECT EXTRACT(year FROM at_day) AS n FROM events|DECIMAL|true",
            "SELECT extract('year' FROM at_day) AS n FROM events|DECIMAL|true",
            "SELECT extract(HOUR FROM at_time) AS n FROM events|DECIMAL|true",
            "SELECT extract(HOUR FROM at_local) AS n FROM events|DECIMAL|true",
            "SELECT extract(EPOCH FROM at_zoned) AS n FROM events|DECIMAL|false",
            "SELECT extract(HOUR FROM span) AS n FROM events|DECIMAL|true",
            "SELECT extract(YEAR FROM tags) AS n FROM events|DECIMAL|true"
        }
    )
    void shouldTypeExtractFromItsSource(String sql, ColumnType type, boolean nullable) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code current_date} is the {@code date} PostgreSQL 16 returns and is
     * never {@code NULL}. {@code to_jsonb} and {@code jsonb_agg} convert one
     * value of any type into a {@code jsonb}: {@code to_jsonb} is strict, while
     * {@code jsonb_agg} is nullable however its value reads, because the
     * aggregate returns {@code NULL} over no row. {@code array_length} and
     * {@code cardinality} read one array and a {@code smallint} or an
     * {@code integer} dimension; {@code array_length} is nullable however its
     * arguments read, because an array holds no such dimension, and
     * {@code cardinality} is strict.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT current_date AS n|DATE|false",
            "SELECT CURRENT_DATE AS n FROM events|DATE|false",
            "SELECT to_jsonb(label) AS n FROM events|JSONB|false",
            "SELECT TO_JSONB(note) AS n FROM events|JSONB|true",
            "SELECT to_jsonb(state) AS n FROM events|JSONB|true",
            "SELECT to_jsonb(labels) AS n FROM events|JSONB|true",
            "SELECT to_jsonb(payload) AS n FROM events|JSONB|true",
            "SELECT to_jsonb(tags) AS n FROM events|JSONB|true",
            "SELECT jsonb_agg(label) AS n FROM events|JSONB|true",
            "SELECT JSONB_AGG(document) AS n FROM events|JSONB|true",
            "SELECT jsonb_agg(tags) AS n FROM events|JSONB|true",
            "SELECT array_length(labels, 1) AS n FROM events|INTEGER|true",
            "SELECT ARRAY_LENGTH(topics, visits) AS n FROM events|INTEGER|true",
            "SELECT array_length(topics, score) AS n FROM events|INTEGER|true",
            "SELECT array_length(tags, 1) AS n FROM events|INTEGER|true",
            "SELECT cardinality(labels) AS n FROM events|INTEGER|true",
            "SELECT CARDINALITY(topics) AS n FROM events|INTEGER|false",
            "SELECT cardinality(tags) AS n FROM events|INTEGER|true"
        }
    )
    void shouldTypeAValueCatalogueCallOfTheAddedFunctions(
        String sql,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryColumn("n", type, nullable)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code nullif} is the type PostgreSQL 16 returns its first operand as its
     * {@code =} reads it — a scalar {@code varchar} as the {@code text} the
     * comparison resolves to and every other type as itself — and is nullable,
     * because the equal case returns {@code NULL}. The second argument is an
     * untyped literal, a value of that same compared type, or, beside a numeric
     * first argument, a numeric one of the same family or no wider.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT nullif(label, 'x') AS n FROM events|TEXT",
            "SELECT NULLIF(label, NULL) AS n FROM events|TEXT",
            "SELECT nullif(label, note) AS n FROM events|TEXT",
            "SELECT nullif(nickname, '') AS n FROM events|TEXT",
            "SELECT nullif(nickname, label) AS n FROM events|TEXT",
            "SELECT nullif(label, nickname) AS n FROM events|TEXT",
            "SELECT nullif(code, 'AA') AS n FROM events|VARCHAR",
            "SELECT nullif(code, code) AS n FROM events|VARCHAR",
            "SELECT nullif(handle, handle) AS n FROM events|CITEXT",
            "SELECT nullif(visits, 0) AS n FROM events|INTEGER",
            "SELECT nullif(score, 0) AS n FROM events|SMALLINT",
            "SELECT nullif(total, score) AS n FROM events|BIGINT",
            "SELECT nullif(amount, score) AS n FROM events|DECIMAL",
            "SELECT nullif(amount, 2.5) AS n FROM events|DECIMAL",
            "SELECT nullif(ratio, weight) AS n FROM events|REAL",
            "SELECT nullif(weight, ratio) AS n FROM events|DOUBLE_PRECISION",
            "SELECT nullif(active, TRUE) AS n FROM events|BOOLEAN",
            "SELECT nullif(at_day, at_day) AS n FROM events|DATE",
            "SELECT nullif(at_zoned, at_zoned) AS n FROM events|TIMESTAMP_WITH_TIME_ZONE",
            "SELECT nullif(span, span) AS n FROM events|INTERVAL",
            "SELECT nullif(avatar, avatar) AS n FROM events|BYTEA",
            "SELECT nullif(document, document) AS n FROM events|JSONB"
        }
    )
    void shouldTypeNullifFromItsFirstArgument(String sql, ColumnType type) {
        assertEquals(
            List.of(new QueryColumn("n", type, true)),
            catalogueColumns(sql)
        );
    }

    /**
     * {@code nullif} keeps the enum type and the array spelling its first
     * argument states, because PostgreSQL returns that operand as written.
     */
    @Test
    void shouldKeepTheEnumTypeAndArraySpellingOfNullif() {
        assertEquals(
            List.of(new QueryColumn("n", ColumnType.ENUM, true, "event_state")),
            catalogueColumns("SELECT nullif(state, state) AS n FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.VARCHAR, true, null, true)),
            catalogueColumns("SELECT nullif(labels, labels) AS n FROM events")
        );
    }

    /**
     * An added catalogue function keeps the computed-projection rejection
     * wherever PostgreSQL 16 defines no such call or states a type this
     * catalogue does not read: a typed argument the position does not accept,
     * another arity, a literal or a placeholder where the result type is read
     * from the argument itself, a {@code VARIADIC} spelling, which passes one
     * array as the arguments themselves, a qualified name, and a quoted
     * {@code "nullif"}, which is a call of the function PostgreSQL stores under
     * that name rather than the operation its grammar writes.
     *
     * <p>A {@code nullif} whose second argument PostgreSQL 16 converts before
     * comparing it, such as {@code nullif(visits, 2.5)}, which it types
     * {@code numeric}, is rejected too, as is one of a type it compares none of.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT length(visits) AS n FROM events",
            "SELECT length(document) AS n FROM events",
            "SELECT length(labels) AS n FROM events",
            "SELECT length(label, label) AS n FROM events",
            "SELECT md5(at_day) AS n FROM events",
            "SELECT abs(label) AS n FROM events",
            "SELECT abs('1') AS n",
            "SELECT abs(NULL) AS n",
            "SELECT round(label) AS n FROM events",
            "SELECT round(weight, 2) AS n FROM events",
            "SELECT round(amount, label) AS n FROM events",
            "SELECT round(amount, 2, 2) AS n FROM events",
            "SELECT concat() AS n",
            "SELECT concat(VARIADIC labels) AS n FROM events",
            "SELECT jsonb_build_object('k') AS n",
            "SELECT split_part(label, ',') AS n FROM events",
            "SELECT split_part(visits, ',', 1) AS n FROM events",
            "SELECT split_part(label, ',', amount) AS n FROM events",
            "SELECT regexp_replace(label, 'a') AS n FROM events",
            "SELECT regexp_replace(label, 'a', 'b', 'g', 'x') AS n FROM events",
            "SELECT regexp_replace(visits, 'a', 'b') AS n FROM events",
            "SELECT to_char(amount) AS n FROM events",
            "SELECT to_char(active, '9') AS n FROM events",
            "SELECT to_char(labels, '9') AS n FROM events",
            "SELECT to_char('1', '9') AS n",
            "SELECT to_char(amount, visits) AS n FROM events",
            "SELECT extract(YEAR FROM label) AS n FROM events",
            "SELECT extract(YEAR FROM 'x') AS n",
            "SELECT pg_catalog.extract('year', at_day) AS n FROM events",
            "SELECT to_jsonb(label, label) AS n FROM events",
            "SELECT to_jsonb('x') AS n",
            "SELECT jsonb_agg('x') AS n",
            "SELECT jsonb_agg(DISTINCT label) AS n FROM events",
            "SELECT array_length(label, 1) AS n FROM events",
            "SELECT array_length(labels) AS n FROM events",
            "SELECT array_length(labels, label) AS n FROM events",
            "SELECT cardinality(label) AS n FROM events",
            "SELECT cardinality(tags, 1) AS n FROM events",
            "SELECT pg_catalog.length(label) AS n FROM events",
            "SELECT \"nullif\"(score, 0) AS n FROM events",
            "SELECT nullif(visits, 2.5) AS n FROM events",
            "SELECT nullif(score, amount) AS n FROM events",
            "SELECT nullif(label, visits) AS n FROM events",
            "SELECT nullif(code, label) AS n FROM events",
            "SELECT nullif(at_zoned, at_local) AS n FROM events",
            "SELECT nullif('x', 'y') AS n",
            "SELECT nullif(tags, tags) AS n FROM events",
            "SELECT nullif(payload, payload) AS n FROM events",
            "SELECT nullif(network, network) AS n FROM events"
        }
    )
    void shouldKeepTheComputedProjectionRejectionForAnUntypedAddedCall(String sql) {
        String written = sql.substring("SELECT ".length(), sql.indexOf(" AS n"));

        assertEquals(
            "Cannot infer the type of %s in SELECT;".formatted(written)
                + " state it with a cast and an alias,"
                + " such as %s::<type> AS n".formatted(written),
            catalogueRejection(sql)
        );
    }

    /**
     * A projection that names no result column keeps the call as the query
     * writes it as the column's own name, as it does an aggregate, so a branch
     * of a set operation other than the leftmost and a position a column list
     * renames each take the name their own position states instead of the one
     * PostgreSQL gives the call.
     */
    @Test
    void shouldKeepTheWrittenCallWhereAProjectionNamesNoResultColumn() {
        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns(
                "SELECT md5(label) AS n FROM events UNION ALL SELECT md5(label) FROM events"
            ),
            "a branch other than the leftmost names no result column"
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.DATE, false)),
            catalogueColumns(
                "WITH days (n) AS (SELECT current_date) SELECT n FROM days"
            ),
            "a position a column list renames names no result column"
        );
    }

    /**
     * A call of the functions the catalogue held before these ones is read with
     * the added functions unread beneath it, at every depth and under a cast, so
     * every query that compiled without them keeps exactly the type and the
     * nullness it had: {@code lower(md5(label))} and
     * {@code lower(length(label)::text)} are nullable, because neither argument
     * stated a type before. An added function is read only where that reading
     * states nothing at all.
     */
    @Test
    void shouldReadTheAddedFunctionsOnlyWhereTheEarlierOnesStateNoResult() {
        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, true)),
            catalogueColumns("SELECT lower(md5(label)) AS n FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, true)),
            catalogueColumns("SELECT lower(length(label)::text) AS n FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns("SELECT coalesce(md5(label), 'x') AS n FROM events"),
            "an argument of no type leaves coalesce untyped, so the added reading types it"
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns("SELECT coalesce(nullif(nickname, ''), 'none') AS n FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TIMESTAMP_WITH_TIME_ZONE, false)),
            catalogueColumns("SELECT date_trunc('day', current_date) AS n")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.INTEGER, true)),
            catalogueColumns("SELECT length(lower(note)) AS n FROM events"),
            "an earlier function states its own result inside an added one"
        );
    }

    /**
     * A one-part reference no level in scope exposes as a column is the whole
     * row of the source it names at an argument of {@code concat},
     * {@code jsonb_build_object}, {@code to_jsonb}, and {@code jsonb_agg},
     * which PostgreSQL defines over a composite value, so the call states no
     * type for it and is read as nullable. A reference no source has at all is
     * still rejected, and so is a row reference at every other position.
     */
    @Test
    void shouldReadAWholeRowArgumentOfAJsonCatalogueCall() {
        assertEquals(
            List.of(new QueryColumn("n", ColumnType.JSONB, true)),
            catalogueColumns("SELECT jsonb_agg(e) AS n FROM events e")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.JSONB, true)),
            catalogueColumns("SELECT to_jsonb(e) AS n FROM events e")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.JSONB, true)),
            catalogueColumns("SELECT to_jsonb(events) AS n FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns("SELECT concat(e, '!') AS n FROM events e")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.JSONB, false)),
            catalogueColumns("SELECT jsonb_build_object('row', e) AS n FROM events e")
        );

        assertEquals(
            "Column not found in sources e: missing",
            assertThrows(
                IllegalArgumentException.class,
                () -> catalogueColumns("SELECT to_jsonb(missing) AS n FROM events e")
            )
                .getMessage()
        );

        assertEquals(
            "'e' names a source and not a column; write one of its columns, such as e.id",
            assertThrows(
                IllegalArgumentException.class,
                () -> catalogueColumns("SELECT md5(e) AS n FROM events e")
            )
                .getMessage(),
            "every other position resolves a reference as a catalogue argument does"
        );
    }

    /**
     * An uncast placeholder at an argument of an added function keeps the
     * rejection it has, because no added position states a type for one, so a
     * query that writes one still states it with a cast.
     */
    @Test
    void shouldKeepThePlaceholderRejectionAtAnAddedCataloguePosition() {
        assertEquals(
            "Cannot infer the type of :p in md5(:p); state it with a cast,"
                + " such as :p::<type>",
            catalogueRejection("SELECT md5(:p) AS n")
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.TEXT, false)),
            catalogueColumns("SELECT md5(:p::text) AS n"),
            "the cast of the argument itself types it"
        );

        assertEquals(
            "Cannot infer the type of :p in concat(:p, label);"
                + " state it with a cast, such as :p::<type>",
            catalogueRejection("SELECT concat(:p, label) AS n FROM events")
        );
    }

    /** The result columns one read of the catalogue schema analyzes. */
    private List<QueryColumn> catalogueColumns(String sql) {
        return catalogueModel(sql).columns();
    }

    /**
     * The parameters one query of the catalogue schema analyzes, in logical
     * order, each written as its name, its type, and its nullness.
     */
    private String catalogueParameters(String sql) {
        List<String> parameters = new ArrayList<>();

        for (QueryParameter parameter : catalogueModel(sql).parameters()) {
            parameters.add(
                "%s %s %s".formatted(
                    parameter.name(),
                    parameter.type(),
                    parameter.nullable()
                        ? "nullable"
                        : "non-null"
                )
            );
        }

        return String.join(", ", parameters);
    }

    /** The statement one query of the catalogue schema executes. */
    private String catalogueSql(String sql) {
        return catalogueModel(sql).executableSql();
    }

    /** The rejection one query of the catalogue schema reports. */
    private String catalogueRejection(String sql) {
        return assertThrows(
            UnsupportedOperationException.class,
            () -> catalogueModel(sql)
        )
            .getMessage();
    }

    /**
     * The model one query of the catalogue schema analyzes, read as the query
     * kind its own statement writes.
     */
    private QueryModel catalogueModel(String sql) {
        QueryType type = sql.startsWith("INSERT")
            || sql.startsWith("UPDATE")
            || sql.startsWith("DELETE")
                ? QueryType.EXEC
                : QueryType.MANY;

        return analyzer.analyze(
            new Query("ReadEvents", type, sql),
            PARSER.parse(sql),
            catalogueSchema
        );
    }

    /**
     * A projected literal carries the type PostgreSQL 16 reads it as and is
     * non-null: an integer literal is the narrowest integer type that holds it,
     * a literal written with a decimal point or an exponent is {@code numeric},
     * a string literal is {@code text}, and {@code TRUE} and {@code FALSE} are
     * {@code boolean}. A number written with a leading {@code -} is the signed
     * constant PostgreSQL's grammar folds it into, so it is typed by the value
     * that constant holds.
     *
     * <p>An integer written with a {@code 0x}, {@code 0o}, or {@code 0b} radix
     * prefix or with {@code _} between its digits states the same value as its
     * decimal spelling, so it carries the same type, whether PostgreSQL reports
     * it within its own integer node or as the text the query wrote.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT 1 AS v FROM items;INTEGER",
            "SELECT 2147483647 AS v FROM items;INTEGER",
            "SELECT 3000000000 AS v FROM items;BIGINT",
            "SELECT 100000000000000000000 AS v FROM items;DECIMAL",
            "SELECT 1.5 AS v FROM items;DECIMAL",
            "SELECT 1e3 AS v FROM items;DECIMAL",
            "SELECT -1 AS v FROM items;INTEGER",
            "SELECT -2147483648 AS v FROM items;INTEGER",
            "SELECT -3000000000 AS v FROM items;BIGINT",
            "SELECT -1.5 AS v FROM items;DECIMAL",
            "SELECT 'x' AS v FROM items;TEXT",
            "SELECT true AS v FROM items;BOOLEAN",
            "SELECT FALSE AS v FROM items;BOOLEAN",
            "SELECT 1 AS v;INTEGER",
            "SELECT 0x7fffffff AS v FROM items;INTEGER",
            "SELECT 0o17 AS v FROM items;INTEGER",
            "SELECT 0b101 AS v FROM items;INTEGER",
            "SELECT 1_000 AS v FROM items;INTEGER",
            "SELECT 0x80000000 AS v FROM items;BIGINT",
            "SELECT 0X80000000 AS v FROM items;BIGINT",
            "SELECT 5_000_000_000 AS v FROM items;BIGINT",
            "SELECT -0x80000000 AS v FROM items;INTEGER",
            "SELECT -5_000_000_000 AS v FROM items;BIGINT",
            "SELECT 0x8000000000000000 AS v FROM items;DECIMAL",
            "SELECT 1_000.5 AS v FROM items;DECIMAL",
            "SELECT 1_0e3 AS v FROM items;DECIMAL"
        }
    )
    void shouldTypeALiteralProjection(String sql, ColumnType type) {
        assertEquals(
            List.of(new QueryColumn("v", type, false)),
            expressionColumns(sql)
        );
    }

    /**
     * A bare {@code NULL} states no type of its own, so it stays a computed
     * projection that a cast states the type of, and so does a bit-string
     * literal, which sqlcj maps no type of.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT NULL AS v FROM items;NULL",
            "SELECT B'101' AS v FROM items;B'101'"
        }
    )
    void shouldRejectALiteralProjectionOfNoType(String sql, String written) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as (%s)::<type> AS v").formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A projected boolean expression is a {@code BOOLEAN} column, because
     * PostgreSQL returns {@code boolean} for each of these forms whichever
     * operands they are written on: a comparison, a regular-expression match,
     * a JSONB key test, a containment or overlap test,
     * {@code IS [NOT] NULL}, {@code IS [NOT] DISTINCT FROM}, {@code [NOT] IN},
     * {@code [NOT] LIKE} and {@code ILIKE}, {@code BETWEEN}, {@code AND},
     * {@code OR}, {@code NOT}, an {@code ANY} or {@code ALL} comparison, and an
     * {@code EXISTS}, {@code IN (SELECT ...)}, or quantified subquery.
     *
     * <p>A null test, an {@code IS [NOT] DISTINCT FROM}, and an {@code EXISTS}
     * read no {@code NULL} however their operands read. An {@code ANY} or
     * {@code ALL} form and a quantified subquery are nullable however they
     * read, because an element or a row of theirs may be {@code NULL}. Every
     * other form reads no {@code NULL} exactly where each of its operands does,
     * which a {@code NOT NULL} column of a source no join null-extends, a
     * literal, a cast of one, a non-null catalogue call, an aggregate that
     * counts, and a nested boolean form that reads none all do.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT score = 1 AS v FROM items;false",
            "SELECT score <> 1 AS v FROM items;false",
            "SELECT score != 1 AS v FROM items;false",
            "SELECT score < 1 AS v FROM items;false",
            "SELECT score > 1 AS v FROM items;false",
            "SELECT score <= 1 AS v FROM items;false",
            "SELECT score >= 1 AS v FROM items;false",
            "SELECT score = id AS v FROM items;false",
            "SELECT score = rating AS v FROM items;true",
            "SELECT rating > 1 AS v FROM items;true",
            "SELECT label ~ 'a' AS v FROM items;false",
            "SELECT label ~* 'a' AS v FROM items;false",
            "SELECT label !~ 'a' AS v FROM items;false",
            "SELECT label !~* 'a' AS v FROM items;false",
            "SELECT note ~ 'a' AS v FROM items;true",
            "SELECT document ? 'k' AS v FROM items;false",
            "SELECT document ?| tags AS v FROM items;false",
            "SELECT document ?& tags AS v FROM items;false",
            "SELECT extra ? 'k' AS v FROM items;true",
            "SELECT document @> extra AS v FROM items;true",
            "SELECT tags @> topics AS v FROM items;false",
            "SELECT tags <@ topics AS v FROM items;false",
            "SELECT tags && topics AS v FROM items;false",
            "SELECT tags && labels AS v FROM items;true",
            "SELECT note IS NULL AS v FROM items;false",
            "SELECT note IS NOT NULL AS v FROM items;false",
            "SELECT (rating > 1) IS NULL AS v FROM items;false",
            "SELECT rating IS DISTINCT FROM score AS v FROM items;false",
            "SELECT rating IS NOT DISTINCT FROM score AS v FROM items;false",
            "SELECT score IN (1, 2) AS v FROM items;false",
            "SELECT score NOT IN (1, 2) AS v FROM items;false",
            "SELECT rating IN (1, 2) AS v FROM items;true",
            "SELECT score IN (1, rating) AS v FROM items;true",
            "SELECT label LIKE 'a%' AS v FROM items;false",
            "SELECT label NOT LIKE 'a%' AS v FROM items;false",
            "SELECT note LIKE 'a%' AS v FROM items;true",
            "SELECT label ILIKE 'a%' AS v FROM items;false",
            "SELECT label NOT ILIKE 'a%' AS v FROM items;false",
            "SELECT note ILIKE 'a%' AS v FROM items;true",
            "SELECT score BETWEEN 1 AND 2 AS v FROM items;false",
            "SELECT score NOT BETWEEN 1 AND 2 AS v FROM items;false",
            "SELECT score BETWEEN SYMMETRIC 1 AND 2 AS v FROM items;false",
            "SELECT score NOT BETWEEN SYMMETRIC 1 AND 2 AS v FROM items;false",
            "SELECT score BETWEEN 1 AND rating AS v FROM items;true",
            "SELECT active AND true AS v FROM items;false",
            "SELECT active OR flagged AS v FROM items;true",
            "SELECT NOT active AS v FROM items;false",
            "SELECT NOT flagged AS v FROM items;true",
            "SELECT active AND score > 1 AS v FROM items;false",
            "SELECT active AND rating > 1 AS v FROM items;true",
            "SELECT active AND note IS NULL AS v FROM items;false",
            "SELECT score::bigint > 1 AS v FROM items;false",
            "SELECT rating::bigint > 1 AS v FROM items;true",
            "SELECT lower(label) = 'a' AS v FROM items;false",
            "SELECT lower(note) = 'a' AS v FROM items;true",
            "SELECT count(*) > 1 AS v FROM items;false",
            "SELECT score = ANY(ARRAY[1, 2]) AS v FROM items;true",
            "SELECT score <> ALL(ARRAY[1, 2]) AS v FROM items;true",
            "SELECT EXISTS (SELECT 1 FROM items i WHERE i.id = items.id) AS v FROM items;false",
            "SELECT NOT EXISTS (SELECT 1 FROM items i) AS v FROM items;false",
            "SELECT id IN (SELECT id FROM items i) AS v FROM items;true",
            "SELECT id = ANY (SELECT id FROM items i) AS v FROM items;true",
            "SELECT score > ALL (SELECT score FROM items i) AS v FROM items;true"
        }
    )
    void shouldTypeABooleanProjection(String sql, boolean nullable) {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.BOOLEAN, nullable)),
            expressionColumns(sql)
        );
    }

    /**
     * {@code SIMILAR TO} and {@code IS [NOT] TRUE} return a {@code boolean}
     * too, but are not of the forms this subset types, so each stays a computed
     * projection that a cast states the type of.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT label SIMILAR TO 'a%' AS v FROM items;label SIMILAR TO 'a%'",
            "SELECT active IS TRUE AS v FROM items;active IS TRUE",
            "SELECT active IS NOT FALSE AS v FROM items;active IS NOT FALSE"
        }
    )
    void shouldRejectABooleanFormOutsideTheTypedForms(String sql, String written) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as (%s)::<type> AS v").formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A typed literal and a typed boolean expression name no result column of
     * their own, because PostgreSQL names each {@code ?column?}, so each
     * requires a result alias wherever the projection names the result columns,
     * a derived source included. The rejection names the item as the query
     * writes it, a signed constant whole and the parentheses the query writes
     * around the whole item included.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT 1 FROM items;1",
            "SELECT -1 FROM items;-1",
            "SELECT 'x' FROM items;'x'",
            "SELECT true FROM items;true",
            "SELECT score > 1 FROM items;score > 1",
            "SELECT (score > 1) FROM items;(score > 1)",
            "SELECT note IS NULL FROM items;note IS NULL",
            "SELECT NOT EXISTS (SELECT 1 FROM items i) FROM items;NOT EXISTS (SELECT 1 FROM items i)",
            "SELECT d.* FROM (SELECT 1 FROM items) d;1"
        }
    )
    void shouldRejectATypedProjectionWithoutAResultAlias(String sql, String written) {
        assertEquals(
            "%s requires a result alias, such as %s AS <alias>.".formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A projection that names no result column needs no alias on such an item,
     * as it needs none on a catalogue call: a branch of a set operation other
     * than the leftmost, and a position a column list on a {@code WITH} name
     * renames, each take the type and the nullness the item states all the
     * same.
     */
    @Test
    void shouldTypeAnUnaliasedTypedProjectionWhereTheProjectionNamesNoResultColumn() {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.BOOLEAN, false)),
            expressionColumns(
                "SELECT score > 1 AS v FROM items UNION ALL SELECT active FROM items"
            ),
            "a branch other than the leftmost names no result column"
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.INTEGER, false)),
            expressionColumns("WITH listed (v) AS (SELECT 1 FROM items) SELECT v FROM listed"),
            "a column list on a WITH name renames the position"
        );
    }

    /**
     * The operands of a projected boolean expression are analyzed exactly as
     * the same expression's are in a {@code WHERE} clause, so a placeholder
     * compared with a column takes that column's type and a placeholder written
     * inside a subquery of the item is typed there.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT score > :min AS v FROM items;min INTEGER non-null",
            "SELECT :min < score AS v FROM items;min INTEGER non-null",
            "SELECT label LIKE :pattern AS v FROM items;pattern TEXT non-null",
            "SELECT score IN (:a, :b) AS v FROM items;a INTEGER non-null, b INTEGER non-null",
            "SELECT score BETWEEN :lo AND :hi AS v FROM items;lo INTEGER non-null, hi INTEGER non-null",
            "SELECT document ? :key AS v FROM items;key TEXT non-null",
            "SELECT NOT EXISTS (SELECT 1 FROM items i WHERE i.label = :label) AS v FROM items"
                + ";label TEXT non-null",
            "SELECT id IN (SELECT i.id FROM items i WHERE i.score = :score) AS v FROM items"
                + ";score INTEGER non-null"
        }
    )
    void shouldTypeAPlaceholderWrittenInABooleanProjection(String sql, String parameters) {
        assertEquals(parameters, expressionParameters(sql));
    }

    /**
     * PostgreSQL's grammar folds a leading {@code -} into the numeric constant
     * it signs and reports the location of that sign for it, so every
     * diagnostic quotes such a constant through its own number.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT score ^ -1 AS v FROM items;score ^ -1",
            "SELECT score ^ -1.5 AS v FROM items;score ^ -1.5",
            "SELECT score ^ -1 ^ 2 AS v FROM items;score ^ -1 ^ 2"
        }
    )
    void shouldQuoteASignedConstantWholeInAComputedProjection(String sql, String written) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as (%s)::<type> AS v").formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A placeholder diagnostic quotes the expression the placeholder stands in
     * as the query writes it, a signed constant whole.
     */
    @Test
    void shouldQuoteASignedConstantWholeInAPlaceholderRejection() {
        assertEquals(
            "Cannot infer the type of :p in :p > -1; state it with a cast, such as :p::<type>",
            expressionRejection("SELECT id FROM items WHERE :p > -1")
        );
    }

    /**
     * PostgreSQL's tree states no location for the words that close a null or a
     * boolean test, so a span over an expression that writes one inside itself
     * reaches that test's own last word and no further: an expression written
     * around such a test keeps its own end, and the words of a test written
     * around that expression belong to the test rather than to it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM items WHERE :p AND note IS NULL;:p AND note IS NULL",
            "SELECT id FROM items WHERE :p AND note IS NOT NULL;:p AND note IS NOT NULL",
            "SELECT id FROM items WHERE :p AND note ISNULL;:p AND note ISNULL",
            "SELECT id FROM items WHERE :p AND note NOTNULL;:p AND note NOTNULL",
            "SELECT id FROM items WHERE :p AND flagged IS NOT TRUE;:p AND flagged IS NOT TRUE",
            "SELECT id FROM items WHERE :p AND flagged IS UNKNOWN;:p AND flagged IS UNKNOWN",
            "SELECT id FROM items WHERE note IS NULL = :p IS NOT DISTINCT FROM true"
                + ";note IS NULL = :p",
            "SELECT id FROM items WHERE ROW(note IS NULL, :p) IS NOT DISTINCT FROM ROW(true, true)"
                + ";ROW(note IS NULL, :p)",
            "SELECT id FROM items WHERE upper(note IS NULL, :p) NOT IN (true)"
                + ";upper(note IS NULL, :p)",
            "SELECT (note IS NULL) = :p IS NOT DISTINCT FROM active AS v FROM items"
                + ";(note IS NULL) = :p"
        }
    )
    void shouldQuoteAnExpressionWrittenAroundANestedTestAsWritten(String sql, String written) {
        assertEquals(
            "Cannot infer the type of :p in %s; state it with a cast, such as :p::<type>"
                .formatted(written),
            expressionRejection(sql)
        );
    }

    /** From PostgreSQL 18 on, a JSON null of a NOT NULL column is cast to NULL. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "document::int|true",
            "document::boolean|true",
            "document::int::bigint|true",
            "document::jsonb::numeric|true",
            "abs(document::int)|true",
            "abs(coalesce(document, '1')::int)|true",
            "document::int = 1|true",
            "document::text|false",
            "document::jsonb|false",
            "document::text::int|false",
            "score::bigint|false",
            "abs(score::bigint)|false"
        }
    )
    void shouldReadACastOfAJsonNullAsNullable(String item, boolean nullable) {
        QueryColumn column = expressionColumns("SELECT " + item + " AS v FROM items").get(0);

        assertEquals(nullable, column.nullable());
    }

    /**
     * An alias is the name written after the whole item, also where the item
     * ends with words the tree states no location for, such as the parentheses
     * of a call without arguments.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "at_zoned < now()",
            "score < count(*)",
            "score < count(*) OVER ()",
            "score < rank() OVER w",
            "score > 1 AND at_zoned < now()",
            "at_zoned - now()",
            "score - count(*)",
            "at_zoned < current_timestamp(3)",
            "label = label COLLATE \"C\"",
            "at_zoned - at_zoned + interval '1 2' day to hour"
        }
    )
    void shouldNameAColumnAfterTheAliasBehindWordsWithoutALocation(String item) {
        for (String sql : List.of("SELECT %s AS past FROM items", "SELECT %s AS \"past\", id FROM items")) {
            assertEquals("past", expressionColumns(sql.formatted(item)).get(0).name(), sql);
        }
    }

    /** An alias keeps the spelling the query writes, also one that PostgreSQL cuts to 63 bytes. */
    @Test
    void shouldReadAnUnusualAliasAsWritten() {
        String name = "a".repeat(70);
        String cut = "a".repeat(63);

        for (String item : List.of("score", "at_zoned < current_timestamp(3)")) {
            for (String alias : List.of("AS as", "AS \"as\"")) {
                assertEquals(
                    "as",
                    expressionColumns("SELECT %s %s FROM items".formatted(item, alias)).get(0).name()
                );
            }

            for (String as : List.of("AS ", "")) {
                String sql = "SELECT %s %s%s FROM items ORDER BY %s".formatted(item, as, name, cut);

                assertEquals(name, expressionColumns(sql).get(0).name(), sql);
            }
        }

        assertEquals("Größe", expressionColumns("SELECT score Größe, id FROM items").get(0).name());
    }

    /** Arithmetic is typed from its operands and reads no NULL where neither of them does. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "score + 1|INTEGER|false",
            "score - id|BIGINT|false",
            "score * 1.5|DECIMAL|false",
            "score + rating|INTEGER|true",
            "(score + 1) * (id - 2)|BIGINT|false",
            "at_day - at_day|INTEGER|true",
            "at_zoned - now()|INTERVAL|true",
            "score - coalesce(rating, 0)|INTEGER|false",
            "sum(score) - count(*)|BIGINT|true",
            "count(*) OVER () - 1|BIGINT|false",
            "sum(score) OVER (ORDER BY id)|BIGINT|true",
            "max(at_day) OVER ()|DATE|true",
            "sum(score * rating)|BIGINT|true",
            "sum(score * 1.5) OVER ()|DECIMAL|true",
            "sum(CASE WHEN active THEN score ELSE 0 END)|BIGINT|true",
            "coalesce(sum(score * rating), 0)|BIGINT|false",
            "avg(score + 1)|DECIMAL|true",
            "max(at_zoned - now())|INTERVAL|true",
            "max(lower(label))|TEXT|true",
            "round(score * 1.19, 2)|DECIMAL|false",
            "round(avg(score * 2), 2)|DECIMAL|true",
            "abs(score - id)|BIGINT|false",
            "coalesce(rating + 1, 0)|INTEGER|false",
            "greatest(score + 1, rating)|INTEGER|false",
            "coalesce(rating > 1, false)|BOOLEAN|false",
            "string_agg(label, ', ')|TEXT|true",
            "string_agg(DISTINCT name, ', ' ORDER BY name)|TEXT|true",
            "string_agg(lower(handle), label) OVER ()|TEXT|true",
            "coalesce(string_agg(note, ', '), '')|TEXT|false",
            "current_timestamp|TIMESTAMP_WITH_TIME_ZONE|false",
            "current_timestamp(3)|TIMESTAMP_WITH_TIME_ZONE|false",
            "localtimestamp|TIMESTAMP|false",
            "localtime(0)|TIME|false",
            "current_timestamp - at_zoned|INTERVAL|true",
            "coalesce(at_zoned, current_timestamp)|TIMESTAMP_WITH_TIME_ZONE|false"
        }
    )
    void shouldTypeArithmeticAndAggregatesWithAWindow(String item, ColumnType type, boolean nullable) {
        QueryColumn column = expressionColumns("SELECT " + item + " AS v FROM items").get(0);

        assertEquals(type, column.type());
        assertEquals(nullable, column.nullable());
    }

    /** An operand without a type of its own leaves arithmetic to a cast. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "at_zoned + '1 day'",
            "score + :more",
            "score + label",
            "ranks + ranks",
            "score OPERATOR(pg_catalog.+) 1",
            "sum(score) FILTER (WHERE active) OVER ()",
            "sum(score ^ 2)",
            "sum(label || 'x')",
            "round(score * 1.19::real, 2)",
            "string_agg('a', ', ')",
            "string_agg(avatar, ', ')",
            "string_agg(score, ', ')",
            "string_agg(DISTINCT label, ', ') OVER ()",
            "min(active AND flagged)"
        }
    )
    void shouldRejectArithmeticOfAnUnknownOperandType(String item) {
        assertTrue(
            expressionRejection("SELECT " + item + " AS v FROM items").startsWith("Cannot infer the type of ")
        );
    }

    /** A cast around such an item keeps the type and the nullness it had. */
    @Test
    void shouldKeepTheNullnessOfACastAroundAWindowCount() {
        assertTrue(expressionColumns("SELECT (count(*) OVER ())::bigint AS v FROM items").get(0).nullable());
        assertTrue(expressionColumns("SELECT (score + 1)::bigint AS v FROM items").get(0).nullable());
        assertTrue(expressionColumns("SELECT coalesce(rating + 1, 0)::int AS v FROM items").get(0).nullable());
        assertTrue(expressionColumns("SELECT length(label || name) AS v FROM items").get(0).nullable());
        assertTrue(expressionColumns("SELECT lower(label || name) AS v FROM items").get(0).nullable());
        assertTrue(expressionColumns("SELECT extract(year FROM current_timestamp) AS v FROM items").get(0).nullable());
    }

    /** Each such item takes the name PostgreSQL gives it where the query writes no alias. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "sum(score * 2)|sum",
            "string_agg(label, ', ')|string_agg",
            "current_timestamp|current_timestamp",
            "localtimestamp(0)|localtimestamp",
            "round(score * 1.5, 1)|round"
        }
    )
    void shouldNameAnUnaliasedItemAsPostgresDoes(String item, String name) {
        assertEquals(name, expressionColumns("SELECT " + item + " FROM items").get(0).name());
    }

    /** Reading a call in several readings stays fast however deeply the calls nest. */
    @Test
    void shouldTypeDeeplyNestedCalls() {
        String item = "score";

        for (int depth = 0; depth < 40; depth++) {
            item = "coalesce(round(" + item + " + 1.5, 2), abs(score * 2), 0)";
        }

        String sql = "SELECT " + item + " AS v FROM items";

        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> assertEquals(ColumnType.DECIMAL, expressionColumns(sql).get(0).type())
        );
    }

    /** A placeholder inside such an expression is typed once, as in a {@code WHERE} clause. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "sum(CASE WHEN label = :p THEN score ELSE 0 END)|p TEXT non-null",
            "coalesce(sum(CASE WHEN score > :p THEN 1 ELSE 0 END), 0)|p INTEGER non-null",
            "round(coalesce(sum(CASE WHEN id = :p THEN score * 1.5 END), 0), 2)|p BIGINT non-null",
            "coalesce(label = :p, false)|p TEXT non-null",
            "coalesce((SELECT i.score + 1 FROM items i WHERE i.id = :p), 0)|p BIGINT non-null"
        }
    )
    void shouldTypeAPlaceholderInsideAnArgument(String item, String parameter) {
        assertEquals(parameter, expressionParameters("SELECT " + item + " AS v FROM items"));
    }

    /**
     * A projected {@code ||} of two operands of PostgreSQL's text category is a
     * {@code TEXT} column, because PostgreSQL 16 concatenates a {@code text}, a
     * {@code varchar}, a blank-padded {@code char}, a {@code citext}, and a
     * string literal as {@code text} in any pairing, and it reads no
     * {@code NULL} exactly where both of its operands read none.
     *
     * <p>An operand states the type and the nullness a catalogue argument
     * states, so a cast, a catalogue call, and a nested {@code ||} are each
     * concatenated by their own result, and a chain concatenates the nested
     * {@code ||} its own left operand is.
     *
     * <p>An operand written at the end of the item closes with words of its own
     * — the {@code END} of a {@code CASE} and the later words of a declared type
     * the query writes as several — which belong to the item, so the alias
     * written after them is the item's own alias, parenthesized or not.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT label || label AS v FROM items;false",
            "SELECT label || note AS v FROM items;true",
            "SELECT name || name AS v FROM items;false",
            "SELECT name || code AS v FROM items;true",
            "SELECT pad || pad AS v FROM items;false",
            "SELECT handle || handle AS v FROM items;false",
            "SELECT handle || nickname AS v FROM items;true",
            "SELECT label || name AS v FROM items;false",
            "SELECT pad || handle AS v FROM items;false",
            "SELECT label || 'x' AS v FROM items;false",
            "SELECT 'a' || 'b' AS v FROM items;false",
            "SELECT label || NULL AS v FROM items;true",
            "SELECT NULL || 'x' AS v FROM items;true",
            "SELECT label || name || handle AS v FROM items;false",
            "SELECT label || note || 'x' AS v FROM items;true",
            "SELECT score::text || label AS v FROM items;false",
            "SELECT rating::text || label AS v FROM items;true",
            "SELECT lower(label) || 'x' AS v FROM items;false",
            "SELECT lower(note) || 'x' AS v FROM items;true",
            "SELECT label || CASE WHEN active THEN 'x' END AS v FROM items;true",
            "SELECT label || (CASE WHEN active THEN 'x' END) AS v FROM items;true",
            "SELECT label || name::character varying AS v FROM items;false",
            "SELECT label || code::character varying AS v FROM items;true"
        }
    )
    void shouldTypeAConcatenationProjection(String sql, boolean nullable) {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.TEXT, nullable)),
            expressionColumns(sql)
        );
    }

    /**
     * A {@code ||} whose operand is outside PostgreSQL's text category states
     * no {@code text} result: PostgreSQL concatenates an array as an array and
     * converts a number, an enum, or a {@code bytea} by a rule this subset does
     * not state, and an uncast placeholder states no type at all. Each stays a
     * computed projection that a cast states the type of.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT name || id AS v FROM items;name || id",
            "SELECT score || label AS v FROM items;score || label",
            "SELECT tags || name AS v FROM items;tags || name",
            "SELECT tags || tags AS v FROM items;tags || tags",
            "SELECT avatar || avatar AS v FROM items;avatar || avatar",
            "SELECT status || 'x' AS v FROM items;status || 'x'",
            "SELECT document || extra AS v FROM items;document || extra"
        }
    )
    void shouldRejectAConcatenationOutsideTheTextCategory(String sql, String written) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as (%s)::<type> AS v").formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A projected {@code CASE} carries the type PostgreSQL 16 resolves its
     * results to, which it resolves over the {@code ELSE} result first and then
     * each {@code THEN} result as written, pairwise by the rules a set
     * operation's column follows: two character types resolve to the first of
     * them, blank-padded or not, two numeric types and two date and time types
     * to the wider, and one type to itself.
     *
     * <p>A string literal and {@code NULL} take no part in that resolution, and
     * a {@code CASE} of such literals alone is {@code text}. A result of its own
     * type is typed as that expression is projected, so a nested boolean
     * expression, a nested {@code ||}, and a nested scalar subquery each state
     * their own result.
     *
     * <p>The {@code CASE} reads {@code NULL} where any result does and where it
     * writes no {@code ELSE} at all, because an unmatched row reads it as
     * {@code NULL}. A simple {@code CASE} is typed by its results exactly as a
     * searched one is.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT CASE WHEN active THEN 'a' ELSE 'b' END AS v FROM items;TEXT;false",
            "SELECT CASE WHEN active THEN NULL ELSE NULL END AS v FROM items;TEXT;true",
            "SELECT CASE WHEN active THEN label END AS v FROM items;TEXT;true",
            "SELECT CASE WHEN active THEN label ELSE note END AS v FROM items;TEXT;true",
            "SELECT CASE WHEN active THEN label ELSE NULL END AS v FROM items;TEXT;true",
            "SELECT CASE WHEN active THEN label ELSE 'x' END AS v FROM items;TEXT;false",
            "SELECT CASE WHEN active THEN label ELSE name END AS v FROM items;VARCHAR;false",
            "SELECT CASE WHEN active THEN name ELSE label END AS v FROM items;TEXT;false",
            "SELECT CASE WHEN active THEN pad ELSE name END AS v FROM items;VARCHAR;false",
            "SELECT CASE WHEN active THEN name ELSE pad END AS v FROM items;VARCHAR;false",
            "SELECT CASE WHEN active THEN handle ELSE handle END AS v FROM items;CITEXT;false",
            "SELECT CASE WHEN active THEN score ELSE 2.5 END AS v FROM items;DECIMAL;false",
            "SELECT CASE WHEN active THEN score ELSE id END AS v FROM items;BIGINT;false",
            "SELECT CASE WHEN active THEN at_day ELSE at_zoned END AS v FROM items"
                + ";TIMESTAMP_WITH_TIME_ZONE;true",
            "SELECT CASE WHEN active THEN note IS NULL ELSE active END AS v FROM items"
                + ";BOOLEAN;false",
            "SELECT CASE WHEN active THEN note IS NULL ELSE flagged END AS v FROM items"
                + ";BOOLEAN;true",
            "SELECT CASE WHEN active THEN label || 'x' ELSE note END AS v FROM items;TEXT;true",
            "SELECT CASE WHEN active THEN (SELECT i.score FROM items i) ELSE score END AS v"
                + " FROM items;INTEGER;true",
            "SELECT CASE score WHEN 1 THEN label ELSE note END AS v FROM items;TEXT;true",
            "SELECT CASE score WHEN 1 THEN 'a' WHEN 2 THEN 'b' ELSE 'c' END AS v FROM items"
                + ";TEXT;false"
        }
    )
    void shouldTypeACaseProjection(String sql, ColumnType type, boolean nullable) {
        assertEquals(
            List.of(new QueryColumn("v", type, nullable)),
            expressionColumns(sql)
        );
    }

    /**
     * A {@code CASE} of an enum column and a string literal is that enum type,
     * because the literal takes no part in the resolution, so the result
     * carries the declared enum type its generated Java enum is named after.
     */
    @Test
    void shouldTypeACaseProjectionOfAnEnumColumnAndALiteral() {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.ENUM, true, "item_status")),
            expressionColumns(
                "SELECT CASE WHEN active THEN status ELSE 'happy' END AS v FROM items"
            )
        );
    }

    /**
     * A {@code CASE} whose results state no single type stays a computed
     * projection that a cast states the type of: a pair the common type rules
     * resolve to none, a result of no type at all, and an uncast placeholder
     * result each leave it untyped.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT CASE WHEN active THEN score ELSE label END AS v FROM items"
                + ";CASE WHEN active THEN score ELSE label END",
            "SELECT CASE WHEN active THEN status ELSE label END AS v FROM items"
                + ";CASE WHEN active THEN status ELSE label END",
            "SELECT CASE WHEN active THEN tags ELSE label END AS v FROM items"
                + ";CASE WHEN active THEN tags ELSE label END",
            "SELECT CASE WHEN active THEN avatar ELSE label END AS v FROM items"
                + ";CASE WHEN active THEN avatar ELSE label END",
            "SELECT CASE WHEN active THEN score ^ 2 ELSE score END AS v FROM items"
                + ";CASE WHEN active THEN score ^ 2 ELSE score END"
        }
    )
    void shouldRejectACaseProjectionOfNoSingleType(String sql, String written) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as (%s)::<type> AS v").formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A projected scalar subquery carries the type of the one column its own
     * {@code SELECT} returns and is always nullable, because a subquery that
     * returns no row reads as {@code NULL}. The subquery is analyzed as the
     * level inside this one, so a correlated reference resolves there, and its
     * own {@code ORDER BY}, {@code LIMIT}, aggregate, and set operation are
     * analyzed as a read's are.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT (SELECT count(*) FROM items i) AS v FROM items;BIGINT",
            "SELECT (SELECT i.label FROM items i WHERE i.id = items.id) AS v FROM items;TEXT",
            "SELECT (SELECT i.score FROM items i ORDER BY i.id LIMIT 1) AS v FROM items;INTEGER",
            "SELECT (SELECT max(i.at_day) FROM items i) AS v FROM items;DATE",
            "SELECT (SELECT i.label FROM items i UNION SELECT j.note FROM items j) AS v"
                + " FROM items;TEXT",
            "SELECT (SELECT lower(i.name) FROM items i) AS v FROM items;TEXT",
            "SELECT (SELECT i.pad FROM items i) AS v FROM items;VARCHAR"
        }
    )
    void shouldTypeAScalarSubqueryProjection(String sql, ColumnType type) {
        assertEquals(
            List.of(new QueryColumn("v", type, true)),
            expressionColumns(sql)
        );
    }

    /**
     * A scalar subquery keeps the enum type and the array spelling of the
     * column it returns, so the result is the same Java type a selected column
     * of it is.
     */
    @Test
    void shouldKeepTheEnumTypeAndArraySpellingOfAScalarSubqueryColumn() {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.ENUM, true, "item_status")),
            expressionColumns("SELECT (SELECT i.status FROM items i) AS v FROM items")
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.TEXT, true, null, true)),
            expressionColumns("SELECT (SELECT i.tags FROM items i) AS v FROM items")
        );
    }

    /**
     * A subquery that returns any number of columns other than one states no
     * single value, and {@code ARRAY(SELECT ...)} is a subquery of another kind
     * altogether, so each stays a computed projection.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT (SELECT i.id, i.label FROM items i) AS v FROM items"
                + ";(SELECT i.id, i.label FROM items i)",
            "SELECT ARRAY(SELECT i.id FROM items i) AS v FROM items"
                + ";ARRAY(SELECT i.id FROM items i)"
        }
    )
    void shouldRejectAScalarSubqueryOfNoSingleColumn(String sql, String written) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as (%s)::<type> AS v").formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * An item inside a scalar subquery that no rule types is rejected by its
     * own diagnostic, because the subquery is analyzed as the read it is rather
     * than carried to the database as written.
     */
    @Test
    void shouldRejectAnUntypedItemInsideAScalarSubqueryByItsOwnDiagnostic() {
        assertEquals(
            "Cannot infer the type of i.score ^ 2 in SELECT; state it with a cast and an alias,"
                + " such as (i.score ^ 2)::<type> AS <alias>",
            expressionRejection("SELECT (SELECT i.score ^ 2 FROM items i) AS v FROM items")
        );
    }

    /**
     * A placeholder written inside one of these items is typed where it stands:
     * the condition of a searched {@code CASE} states a placeholder's type as
     * the same expression in a {@code WHERE} clause does, and a placeholder
     * written inside a scalar subquery is typed by that subquery's own clauses.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT CASE WHEN score = :min THEN label ELSE note END AS v FROM items"
                + ";min INTEGER non-null",
            "SELECT CASE WHEN label LIKE :pattern THEN label END AS v FROM items"
                + ";pattern TEXT non-null",
            "SELECT (SELECT i.label FROM items i WHERE i.score = :min) AS v FROM items"
                + ";min INTEGER non-null",
            "SELECT label || (SELECT i.note FROM items i WHERE i.id = :key) AS v FROM items"
                + ";key BIGINT non-null"
        }
    )
    void shouldTypeAPlaceholderWrittenInATypedItem(String sql, String parameters) {
        assertEquals(parameters, expressionParameters(sql));
    }

    /**
     * A {@code ||}, a {@code CASE}, and a scalar subquery each name no result
     * column of their own, because PostgreSQL names them {@code ?column?},
     * {@code case}, and the inner column's own name, so each requires a result
     * alias wherever the projection names the result columns, a derived source
     * included. The rejection quotes the item whole, the {@code END} of a
     * {@code CASE} written at its end included.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT label || 'x' FROM items;label || 'x'",
            "SELECT CASE WHEN active THEN label END FROM items;CASE WHEN active THEN label END",
            "SELECT (SELECT i.label FROM items i) FROM items;(SELECT i.label FROM items i)",
            "SELECT d.* FROM (SELECT label || 'x' FROM items) d;label || 'x'",
            "SELECT label || CASE WHEN active THEN 'x' END FROM items"
                + ";label || CASE WHEN active THEN 'x' END"
        }
    )
    void shouldRejectATypedItemWithoutAResultAlias(String sql, String written) {
        assertEquals(
            "%s requires a result alias, such as %s AS <alias>.".formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A projection that names no result column needs no alias on one of these
     * items either: a branch of a set operation other than the leftmost, and a
     * position a column list on a {@code WITH} name renames, each take the type
     * and the nullness the item states all the same.
     */
    @Test
    void shouldTypeAnUnaliasedTypedItemWhereTheProjectionNamesNoResultColumn() {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.TEXT, true)),
            expressionColumns(
                "SELECT note AS v FROM items UNION ALL SELECT label || 'x' FROM items"
            ),
            "a branch other than the leftmost names no result column"
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.TEXT, true)),
            expressionColumns(
                "WITH listed (v) AS (SELECT CASE WHEN active THEN label END FROM items)"
                    + " SELECT v FROM listed"
            ),
            "a column list on a WITH name renames the position"
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.BIGINT, true)),
            expressionColumns(
                "WITH listed (v) AS (SELECT (SELECT count(*) FROM items i) FROM items)"
                    + " SELECT v FROM listed"
            ),
            "a scalar subquery needs no alias in a renamed position either"
        );
    }

    /**
     * A cast keeps its precedence over these rules, so a cast of one of these
     * items carries the cast's own type and the nullness a cast projection
     * states, and a scalar subquery written as a predicate's keeps the
     * predicate path.
     */
    @Test
    void shouldKeepTheCastAndPredicateRulesOverTheTypedItems() {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.VARCHAR, true)),
            expressionColumns("SELECT (label || 'x')::varchar AS v FROM items"),
            "a cast states the type of a concatenation it casts"
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            expressionColumns(
                "SELECT id FROM items WHERE (SELECT count(*) FROM items i) > 1"
            ),
            "a scalar subquery of a predicate stays a predicate subquery"
        );
    }

    /**
     * A projected {@code ->} or {@code #>} on a {@code jsonb} value is a
     * nullable {@code JSONB} column, because PostgreSQL 16 returns {@code jsonb}
     * for either operator and reads {@code NULL} for a key, an index, or a path
     * the document does not hold. Any operand that states a scalar {@code jsonb}
     * is such a value: a column, a cast to {@code jsonb}, and a nested
     * {@code ->} or {@code #>}, which also types the form as a {@code CASE}
     * result.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT document -> 'kind' AS v FROM items",
            "SELECT document -> 0 AS v FROM items",
            "SELECT document #> '{kind}' AS v FROM items",
            "SELECT document -> 'kind' -> 'x' AS v FROM items",
            "SELECT document #> '{kind}' -> 'x' AS v FROM items",
            "SELECT extra -> 'kind' AS v FROM items",
            "SELECT label::jsonb -> 'kind' AS v FROM items",
            "SELECT CASE WHEN active THEN document -> 'a' ELSE extra -> 'b' END AS v FROM items"
        }
    )
    void shouldTypeAJsonElementProjection(String sql) {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.JSONB, true)),
            expressionColumns(sql)
        );
    }

    /**
     * Only a scalar {@code jsonb} value states this item: a {@code json}
     * operand, which PostgreSQL types {@code json}, a column the schema recorded
     * without a mapped type, a text operand such as a {@code ->>} path or a
     * {@code text} column, a literal, and an uncast placeholder each leave the
     * item a computed projection that a cast states the type of. A {@code ||}
     * over such an item stays rejected too, because {@code jsonb} is outside
     * PostgreSQL's text category.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT payload -> 'k' AS v FROM items;payload -> 'k'",
            "SELECT docs -> 'k' AS v FROM items;docs -> 'k'",
            "SELECT document ->> 'a' -> 'b' AS v FROM items;document ->> 'a' -> 'b'",
            "SELECT label -> 'k' AS v FROM items;label -> 'k'",
            "SELECT 'x' -> 'k' AS v FROM items;'x' -> 'k'",
            "SELECT (document -> 'a') || label AS v FROM items;(document -> 'a') || label"
        }
    )
    void shouldRejectAJsonElementProjectionOfNoJsonbValue(String sql, String written) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as (%s)::<type> AS v").formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * The {@code jsonb} value of such an item resolves against the levels in
     * scope as a selected column does, so a reference no source exposes is
     * rejected there rather than left to the database.
     */
    @Test
    void shouldRejectAJsonElementProjectionOfAnUnknownValue() {
        assertEquals(
            "Column not found in sources items: missing",
            assertThrows(
                IllegalArgumentException.class,
                () -> expressionColumns("SELECT missing -> 'k' AS v FROM items")
            )
                .getMessage()
        );
    }

    /**
     * A projected {@code unnest} of an array column is that column's element
     * type, its enum type and its blank-padded spelling included, and always
     * nullable, because an element of the array may be {@code NULL}.
     */
    @Test
    void shouldTypeAnUnnestProjection() {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.TEXT, true)),
            expressionColumns("SELECT unnest(tags) AS v FROM items"),
            "a text array expands a text element"
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.INTEGER, true)),
            expressionColumns("SELECT unnest(ranks) AS v FROM items"),
            "an integer array expands an integer element"
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.ENUM, true, "item_status")),
            expressionColumns("SELECT unnest(states) AS v FROM items"),
            "an enum array keeps its declared enum type"
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.VARCHAR, true)),
            expressionColumns("SELECT unnest(pads) AS v FROM items"),
            "a blank-padded array expands a character element"
        );

        assertEquals(
            "Set operation column v has types bpchar and bytea;"
                + " cast it to one type in every branch, such as v::bpchar",
            expressionRejection(
                "SELECT unnest(pads) AS v FROM items UNION SELECT avatar FROM items"
            ),
            "the element keeps the blank-padded spelling of its own array"
        );
    }

    /**
     * Only PostgreSQL's own {@code unnest} of one array column is this item: a
     * non-array column, a cast argument, a placeholder argument, a qualified
     * call, a second argument, and the forms that change what the call expands
     * each leave the item a computed projection.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT unnest(label) AS v FROM items;unnest(label);unnest(label)",
            "SELECT unnest(tags::text[]) AS v FROM items"
                + ";unnest(tags::text[]);unnest(tags::text[])",
            "SELECT pg_catalog.unnest(tags) AS v FROM items"
                + ";pg_catalog.unnest(tags);pg_catalog.unnest(tags)",
            "SELECT unnest(tags, topics) AS v FROM items"
                + ";unnest(tags, topics);unnest(tags, topics)",
            "SELECT unnest(DISTINCT tags) AS v FROM items"
                + ";unnest(DISTINCT tags);unnest(DISTINCT tags)",
            "SELECT unnest(VARIADIC tags) AS v FROM items"
                + ";unnest(VARIADIC tags);unnest(VARIADIC tags)",
            "SELECT unnest(tags) FILTER (WHERE active) AS v FROM items"
                + ";unnest(tags) FILTER (WHERE active);(unnest(tags) FILTER (WHERE active))",
            "SELECT unnest(tags) OVER () AS v FROM items"
                + ";unnest(tags) OVER ();(unnest(tags) OVER ())"
        }
    )
    void shouldRejectAnUnnestProjectionOutsideTheSubset(
        String sql,
        String written,
        String operand
    ) {
        assertEquals(
            ("Cannot infer the type of %s in SELECT; state it with a cast and an alias,"
                + " such as %s::<type> AS v").formatted(written, operand),
            expressionRejection(sql)
        );
    }

    /**
     * An element type the schema maps no Java type for is rejected as a selected
     * column of that type is, naming the column and its declared type.
     */
    @Test
    void shouldRejectAnUnnestProjectionOfAnUnmappedElementType() {
        assertEquals(
            "Column 'docs' has unsupported type JSONB[]",
            expressionRejection("SELECT unnest(docs) AS v FROM items")
        );
    }

    /**
     * PostgreSQL names a {@code ->} or {@code #>} column {@code ?column?} and an
     * {@code unnest} column {@code unnest}, neither of which the item writes, so
     * each requires a result alias wherever the projection names its result
     * columns.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT document -> 'k' FROM items;document -> 'k'",
            "SELECT document #> '{k}' FROM items;document #> '{k}'",
            "SELECT unnest(tags) FROM items;unnest(tags)",
            "SELECT d.* FROM (SELECT unnest(tags) FROM items) d;unnest(tags)"
        }
    )
    void shouldRejectAJsonElementOrUnnestItemWithoutAResultAlias(String sql, String written) {
        assertEquals(
            "%s requires a result alias, such as %s AS <alias>.".formatted(written, written),
            expressionRejection(sql)
        );
    }

    /**
     * A projection that names no result column needs no alias on either item: a
     * branch of a set operation other than the leftmost and a position a column
     * list renames take the type and the nullness the item states all the same.
     */
    @Test
    void shouldTypeAnUnaliasedJsonElementOrUnnestWhereTheProjectionNamesNoResultColumn() {
        assertEquals(
            List.of(new QueryColumn("v", ColumnType.JSONB, true)),
            expressionColumns(
                "SELECT extra AS v FROM items UNION ALL SELECT document -> 'k' FROM items"
            ),
            "a branch other than the leftmost names no result column"
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.TEXT, true)),
            expressionColumns(
                "WITH listed (v) AS (SELECT unnest(tags) FROM items) SELECT v FROM listed"
            ),
            "a column list on a WITH name renames the position"
        );
    }

    /**
     * An uncast placeholder written as {@code = ANY} or {@code <> ALL} of an
     * array column takes that column's element type and is non-null as a
     * compared value is, in every clause the read predicates' rules analyze: a
     * {@code WHERE} clause, a join condition, a write's {@code WHERE}, and a
     * boolean select item alike. A named placeholder keeps its own name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM items WHERE :tag = ANY(tags);tag TEXT non-null",
            "SELECT id FROM items WHERE :tag <> ALL(tags);tag TEXT non-null",
            "SELECT id FROM items WHERE :tag != ALL(tags);tag TEXT non-null",
            "SELECT id FROM items WHERE :tag = ANY(items.tags);tag TEXT non-null",
            "SELECT id FROM items WHERE NOT (:tag = ANY(tags));tag TEXT non-null",
            "SELECT id FROM items WHERE :rank = ANY(ranks);rank INTEGER non-null",
            "SELECT id FROM items WHERE :state = ANY(states);state ENUM non-null",
            "SELECT id FROM items WHERE :pad <> ALL(pads);pad VARCHAR non-null",
            "SELECT i.id FROM items i JOIN items j ON :tag = ANY(j.tags);tag TEXT non-null",
            "SELECT :tag = ANY(tags) AS v FROM items;tag TEXT non-null",
            "SELECT :rank <> ALL(ranks) AS v FROM items;rank INTEGER non-null"
        }
    )
    void shouldTypeAnArrayComparedPlaceholder(String sql, String parameters) {
        assertEquals(parameters, expressionParameters(sql));
    }

    /**
     * Such a placeholder carries the enum type and the blank-padded spelling of
     * its array column's element, is named after that column where it states no
     * name of its own, and executes as a bare {@code ?}, because PostgreSQL
     * types the bound value from the array itself.
     */
    @Test
    void shouldNameAnArrayComparedPlaceholderAfterItsColumn() {
        QueryModel model = expressionModel("SELECT id FROM items WHERE $1 = ANY(topics)");

        assertEquals(
            List.of(new QueryParameter(1, "topics", ColumnType.TEXT)),
            model.parameters()
        );

        assertEquals("SELECT id FROM items WHERE ? = ANY(topics)", model.executableSql());

        assertEquals(
            List.of(new QueryParameter(1, "states", ColumnType.ENUM, "item_status")),
            expressionModel("SELECT id FROM items WHERE $1 = ANY(states)").parameters(),
            "an enum element names its declared enum type"
        );

        assertEquals(
            List.of(new QueryParameter(1, "pads", ColumnType.VARCHAR, null, false, true)),
            expressionModel("SELECT id FROM items WHERE $1 <> ALL(pads)").parameters(),
            "a blank-padded element keeps that spelling"
        );
    }

    /** A write's {@code WHERE} clause types such a placeholder as a read's does. */
    @Test
    void shouldTypeAnArrayComparedPlaceholderInAWrite() {
        assertEquals(
            List.of(new QueryParameter(1, "tag", ColumnType.TEXT)),
            expressionWrite("UPDATE items SET score = 0 WHERE :tag = ANY(tags)").parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "tag", ColumnType.TEXT)),
            expressionWrite("DELETE FROM items WHERE :tag <> ALL(tags)").parameters()
        );
    }

    /**
     * Only {@code = ANY} and {@code <> ALL} of an array column state such a
     * type: every other quantified operator, a non-array column, a column the
     * schema recorded without a mapped type, and a system column
     * each leave the placeholder needing a cast.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM items WHERE :p < ANY(tags);:p < ANY(tags)",
            "SELECT id FROM items WHERE :p = ALL(tags);:p = ALL(tags)",
            "SELECT id FROM items WHERE :p <> ANY(tags);:p <> ANY(tags)",
            "SELECT id FROM items WHERE :p = ANY(label);:p = ANY(label)",
            "SELECT id FROM items WHERE :p = ANY(docs);:p = ANY(docs)",
            "SELECT id FROM items WHERE :p = ANY(ctid);:p = ANY(ctid)",
            "SELECT id FROM items WHERE :p = ANY(tags || topics);:p = ANY(tags || topics)"
        }
    )
    void shouldRejectAPlaceholderComparedWithNoArrayColumn(String sql, String written) {
        assertEquals(
            "Cannot infer the type of :p in %s; state it with a cast, such as :p::<type>"
                .formatted(written),
            expressionRejection(sql)
        );
    }

    /**
     * Such a comparison types a parameter only where no clause, no cast, no
     * catalogue argument position, and no {@code HAVING} comparison typed any
     * occurrence of it, so a query that compiles without this rule keeps the
     * parameter and the written cast it has.
     */
    @Test
    void shouldDeferAnArrayComparedPlaceholderToEveryOtherRule() {
        QueryModel compared = expressionModel(
            "SELECT id FROM items WHERE name = :tag OR :tag = ANY(topics)"
        );

        assertEquals(
            List.of(new QueryParameter(1, "tag", ColumnType.VARCHAR)),
            compared.parameters()
        );

        assertEquals(
            "SELECT id FROM items WHERE name = ? OR ?::varchar = ANY(topics)",
            compared.executableSql(),
            "the clause-typed occurrence states the type sqlcj writes"
        );

        QueryModel quantifiedFirst = expressionModel(
            "SELECT id FROM items WHERE :tag <> ALL(tags) AND :tag = name"
        );

        assertEquals(
            List.of(new QueryParameter(1, "tag", ColumnType.VARCHAR)),
            quantifiedFirst.parameters()
        );

        assertEquals(
            "SELECT id FROM items WHERE ?::varchar <> ALL(tags) AND ? = name",
            quantifiedFirst.executableSql(),
            "the clause types the parameter wherever the quantified form stands"
        );

        QueryModel having = expressionModel(
            "SELECT id FROM items WHERE :n = ANY(ranks) GROUP BY id HAVING count(*) > :n"
        );

        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.BIGINT)),
            having.parameters()
        );

        assertEquals(
            "SELECT id FROM items WHERE ?::int8 = ANY(ranks) GROUP BY id HAVING count(*) > ?",
            having.executableSql(),
            "a HAVING comparison is read before this rule"
        );
    }

    /**
     * Two such comparisons of one parameter that state different element types
     * are rejected as conflicting, as two catalogue argument positions are.
     */
    @Test
    void shouldRejectConflictingArrayComparedElementTypes() {
        assertEquals(
            "Placeholder :p has conflicting types: String and Integer"
                + "; write the same cast at every use, such as :p::<type>,"
                + " or use two placeholders",
            expressionRejection("SELECT id FROM items WHERE :p = ANY(tags) AND :p = ANY(ranks)")
        );

        assertEquals(
            "Placeholder :p has conflicting types: String and Integer"
                + "; write the same cast at every use, such as :p::<type>,"
                + " or use two placeholders",
            expressionRejection("SELECT id FROM items WHERE :p = ANY(tags) AND :p <> ALL(ranks)")
        );
    }

    /** The result columns one read of the expression schema analyzes. */
    private List<QueryColumn> expressionColumns(String sql) {
        return expressionModel(sql).columns();
    }

    /**
     * The parameters one query of the expression schema analyzes, in logical
     * order, each written as its name, its type, and its nullness.
     */
    private String expressionParameters(String sql) {
        List<String> parameters = new ArrayList<>();

        for (QueryParameter parameter : expressionModel(sql).parameters()) {
            parameters.add(
                "%s %s %s".formatted(
                    parameter.name(),
                    parameter.type(),
                    parameter.nullable()
                        ? "nullable"
                        : "non-null"
                )
            );
        }

        return String.join(", ", parameters);
    }

    /**
     * A source's own name and a system column are names PostgreSQL resolves, so a
     * query that needs their type is told what to write rather than that the
     * column is missing.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT n FROM unnest(ARRAY[1, 2]::integer[]) AS n(v)"
                + "|'n' names a source and not a column; write its column n.v,"
                + " or count(*) to count its rows",
            "WITH i AS (SELECT note FROM items) SELECT count(i) AS total FROM i"
                + "|'i' names a source and not a column; write its column i.note,"
                + " or count(*) to count its rows",
            "WITH i AS (SELECT note, label FROM items) SELECT count(i) AS total FROM i"
                + "|'i' names a source and not a column; write one of its columns, such as i.label",
            "WITH i AS (SELECT note FROM items) SELECT count(i) AS total FROM items LEFT JOIN i ON true"
                + "|'i' names a source and not a column; write its column i.note",
            "SELECT id FROM items i WHERE EXISTS (SELECT i)"
                + "|'i' names a source and not a column; write one of its columns, such as i.id",
            "SELECT ctid FROM items"
                + "|'ctid' is a system column of PostgreSQL, whose type sqlcj does not know;"
                + " write it with a cast, such as ctid::text, and give it an alias in a SELECT list",
            "SELECT i.XMIN FROM items i"
                + "|'i.XMIN' is a system column of PostgreSQL, whose type sqlcj does not know;"
                + " write it with a cast, such as i.XMIN::text, and give it an alias in a SELECT list",
            "SELECT id FROM items WHERE ctid IN (SELECT ctid FROM items LIMIT 5)"
                + "|'ctid' is a system column of PostgreSQL, whose type sqlcj does not know;"
                + " write it with a cast, such as ctid::text, and give it an alias in a SELECT list"
        }
    )
    void shouldSayWhatToWriteForARowOrASystemColumn(String sql, String message) {
        assertEquals(
            message,
            assertThrows(IllegalArgumentException.class, () -> expressionModel(sql)).getMessage()
        );
    }

    /**
     * What a rejection says to write names what PostgreSQL would read, in
     * delimiters where it must, and a column sqlcj can read.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "SELECT d FROM docs d|write one of its columns, such as d.\"Doc Title\"|SELECT d.\"Doc Title\" FROM docs d",
            "SELECT \"D\" FROM docs \"D\"|write one of its columns, such as \"D\".\"Doc Title\""
                + "|SELECT \"D\".\"Doc Title\" FROM docs \"D\"",
            "SELECT e FROM docs, jsonb_array_elements(data) AS e(\"Item\")|write its column e.\"Item\""
                + "|SELECT e.\"Item\" FROM docs, jsonb_array_elements(data) AS e(\"Item\")",
            "SELECT p FROM places p|write one of its columns, such as p.id|SELECT p.id FROM places p",
            "SELECT id FROM docs \"D\" WHERE \"D\".ctid = :c"
                + "|write it with a cast, such as \"D\".ctid::text, and give it an alias in a SELECT list"
                + "|SELECT id FROM docs \"D\" WHERE \"D\".ctid::text = :c::text",
            "SELECT d.id FROM docs d JOIN docs e ON d.ctid::text = e.ctid::text"
                + "|join a subquery that selects it with a cast and an alias instead"
                + "|SELECT d.id FROM (SELECT id, ctid::text AS c FROM docs) d"
                + " JOIN (SELECT ctid::text AS c FROM docs) e ON d.c = e.c",
            "SELECT e.ctid FROM docs, jsonb_array_elements(data) AS e|Column not found in table e: ctid"
                + "|SELECT e.value FROM docs, jsonb_array_elements(data) AS e"
        }
    )
    void shouldAdviseWhatCompiles(String rejected, String advice, String advised) {
        Schema schema = new DdlSchemaParser().parse(new Schema("public"), """
            CREATE TABLE docs ("Doc Title" TEXT NOT NULL, id BIGINT NOT NULL, data JSONB NOT NULL);
            CREATE TABLE places (location POINT NOT NULL, id BIGINT NOT NULL);
            """);

        String message = assertThrows(
            RuntimeException.class,
            () -> analyzer.analyze(
                new Query("Read", QueryType.MANY, rejected),
                PARSER.parse(rejected),
                schema
            )
        )
            .getMessage();

        assertTrue(message.endsWith(advice), message);
        assertEquals(
            1,
            analyzer.analyze(new Query("Read", QueryType.MANY, advised), PARSER.parse(advised), schema)
                .columns()
                .size()
        );
    }

    /** Every form the rejections above ask for compiles. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT n.v FROM unnest(ARRAY[1, 2]::integer[]) AS n(v)",
            "SELECT i.id FROM items i",
            "SELECT ctid::text AS row_id FROM items",
            "SELECT i.xmin::text AS version FROM items i",
            "SELECT id FROM items WHERE ctid::text IN (SELECT ctid::text FROM items LIMIT 5)"
        }
    )
    void shouldReadARowOrASystemColumnAsTheRejectionSays(String sql) {
        assertEquals(1, expressionModel(sql).columns().size());
    }

    /**
     * A literal beside an occurrence sqlcj writes a type at is read as that type,
     * so one that is no value of it, which PostgreSQL would reject on every call,
     * rejects the query.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            ":s = '' OR status = :s::item_status|''|item_status",
            "'' = :s OR status = :s|''|item_status",
            ":s <> 'all' AND status = :s|'all'|item_status",
            ":s IN ('happy', 'all') OR status = :s|'all'|item_status",
            ":s NOT IN ('it''s') OR status = :s|'it''s'|item_status",
            ":s IS DISTINCT FROM '' AND status = :s|''|item_status",
            ":s BETWEEN '' AND 'sad' OR status = :s|''|item_status",
            "'' NOT BETWEEN :s AND 'sad' OR status = :s|''|item_status",
            "nullif(:s, '') IS NULL OR status = :s|''|item_status",
            "coalesce(:s, '') = 'happy' OR status = :s|''|item_status",
            "CASE :s WHEN '' THEN true ELSE status = :s::item_status END|''|item_status",
            "id IN (SELECT id FROM items WHERE :s = '') OR status = :s|''|item_status",
            ":s = '' OR states = :s|''|item_status[]",
            ":s = '' OR id = :s|''|int8"
        }
    )
    void shouldRejectALiteralThatIsNoValueOfAParametersType(
        String condition,
        String literal,
        String type
    ) {
        assertEquals(
            "Placeholder :s is compared with " + literal + ", which is no value of its type " + type
                + "; pass null and test :s IS NULL instead, or write :s::text at every use,"
                + " such as :s::text::" + type,
            expressionRejection("SELECT id FROM items WHERE " + condition)
        );
    }

    /**
     * A literal that is a value of the parameter's type, or that no written type
     * reaches, leaves the query as it is, and so do both remedies the rejection
     * names.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            ":s = 'happy' OR status = :s|ENUM",
            ":s = '0' OR id = :s|BIGINT",
            "'happy' BETWEEN 'a' AND :s OR status = :s|ENUM",
            "'happy' NOT BETWEEN SYMMETRIC :s AND 'x' OR status = :s|ENUM",
            ":s = '{}' OR states = :s|ENUM",
            ":s = '' OR label = :s|TEXT",
            ":s IS NULL OR status = :s|ENUM",
            ":s::text = '' OR status = :s::text::item_status|TEXT",
            "status = :s OR label = ''|ENUM"
        }
    )
    void shouldKeepALiteralThatMayBeAValueOfAParametersType(String condition, ColumnType type) {
        assertEquals(
            type,
            expressionModel("SELECT id FROM items WHERE " + condition).parameters().get(0).type()
        );
    }

    private static final Schema comparedSchema = new DdlSchemaParser()
        .parse(
            """
                CREATE TYPE mood AS ENUM ('happy', 'sad');
                CREATE TYPE color AS ENUM ('red', 'blue');
                CREATE TYPE span AS (period tsrange);
                CREATE TABLE docs (
                    id      BIGINT PRIMARY KEY,
                    addr    INET,
                    note    VARCHAR(100),
                    body    JSONB,
                    raw     JSON,
                    big     BIGINT,
                    created TIMESTAMP,
                    day     DATE,
                    feeling mood,
                    paint   color,
                    tags    TEXT[],
                    labels  VARCHAR[],
                    code    CHAR(5),
                    codes   CHAR(5)[],
                    data    BYTEA,
                    flag    BOOLEAN,
                    comp    span
                );
                """
        );

    /**
     * A comparison of a parameter's type from another use with a type PostgreSQL
     * does not compare it with is rejected. Both casts are named where one
     * parameter can bind both types.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "WHERE host(addr) = :v OR addr = :v|inet|host(addr)|text|true",
            "GROUP BY id, body HAVING max(note) = :v OR body = :v|varchar|body|jsonb|true",
            "WHERE note = :v OR body -> 'a' = :v|varchar|body -> 'a'|jsonb|true",
            "WHERE note = :v OR :v <> body #> '{a,b}' -> 0|varchar|body #> '{a,b}' -> 0|jsonb|true",
            "WHERE addr = :v OR lower(note) IN ('x', :v)|inet|lower(note)|text|true",
            "WHERE addr = :v OR :v NOT IN (addr, lower(note))|inet|lower(note)|text|true",
            "WHERE day = :v OR length(note) BETWEEN 1 AND :v|date|length(note)|int4|false",
            "WHERE day = :v OR :v NOT BETWEEN SYMMETRIC day AND length(note)|date|length(note)|int4|false",
            "WHERE big = :v OR lower(note) IS DISTINCT FROM :v|int8|lower(note)|text|false",
            "GROUP BY id HAVING id = :v::bigint OR max(note) IN (:v)|int8|max(note)|varchar|false",
            "WHERE feeling = :v OR coalesce(paint, paint) = :v|mood|coalesce(paint, paint)|color|false",
            "WHERE tags = :v OR coalesce(labels, labels) = :v|text[]|coalesce(labels, labels)|varchar[]|true",
            "WHERE tags = :v OR lower(note) = :v|text[]|lower(note)|text|false",
            "WHERE code = :v OR body -> 'a' = :v|bpchar|body -> 'a'|jsonb|false",
            "WHERE addr = :v OR nullif(code, '') = :v|inet|nullif(code, '')|bpchar|false",
            "WHERE tags = :v OR coalesce(codes, codes) = :v|text[]|coalesce(codes, codes)|bpchar[]|false",
            "WHERE codes = :v OR coalesce(tags, tags) = :v|bpchar[]|coalesce(tags, tags)|text[]|false",
            "WHERE addr = :v OR lower(host(addr)) = :v|inet|lower(host(addr))|text|true",
            "WHERE addr = :v OR lower('X') = :v|inet|lower('X')|text|true",
            "WHERE addr = :v OR coalesce(trim(host(addr)), 'x') = :v|inet|coalesce(trim(host(addr)), 'x')|text|true"
        }
    )
    void shouldRejectAComparisonThatTheTypeOfAnotherUseDoesNotFit(
        String clauses,
        String inherited,
        String compared,
        String type,
        boolean castable
    ) {
        assertEquals(
            "Placeholder :v has the type " + inherited + " from another use, but is compared with " + compared
                + ", which is " + type + "; "
                + (castable
                    ? "write both casts: :v::" + type + " here and :v::" + inherited + " at the other use"
                    : "use two placeholders"),
            assertThrows(
                UnsupportedOperationException.class,
                () -> comparedModel("SELECT id FROM docs " + clauses)
            ).getMessage()
        );
    }

    /**
     * A comparison PostgreSQL may accept keeps the type sqlcj writes. An
     * expression of no known type, such as one of a system column, and a
     * {@code json} reject nothing, and neither does a use outside a comparison.
     * {@code lower}, {@code upper}, and {@code trim} of such an expression may
     * return a bound of a range or a {@code bytea}, at any depth.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "network(addr) = :v OR addr = :v|network(addr) = ?::inet OR addr = ?",
            "lower(note) = :v OR note = :v|lower(note) = ?::varchar OR note = ?",
            "length(note) = :v OR big = :v|length(note) = ?::int8 OR big = ?",
            ":v IS NULL OR note = :v|?::varchar IS NULL OR note = ?",
            "raw -> 'a' = :v OR note = :v|raw -> 'a' = ?::varchar OR note = ?",
            "coalesce(ctid, ctid) = :v OR note = :v|coalesce(ctid, ctid) = ?::varchar OR note = ?",
            "lower(period(id)) = :v OR created = :v|lower(period(id)) = ?::timestamp OR created = ?",
            "host(addr) = coalesce(:v, 'x') OR addr = :v|host(addr) = coalesce(?::inet, 'x') OR addr = ?",
            "host(addr) = :v::text OR addr = :v::inet|host(addr) = ?::text OR addr = ?::inet",
            "created <= :v AND lower((comp).period) <= :v|created <= ? AND lower((comp).period) <= ?::timestamp",
            "created = :v OR lower(coalesce(per(id), 'empty')) = :v|created = ? OR lower(coalesce(per(id), 'empty')) = ?::timestamp",
            "created = :v OR lower(per(id) * per(id)) = :v|created = ? OR lower(per(id) * per(id)) = ?::timestamp",
            "created = :v OR lower(CASE WHEN flag THEN per(id) ELSE per(id) END) = :v|created = ? OR lower(CASE WHEN flag THEN per(id) ELSE per(id) END) = ?::timestamp",
            "created = :v OR lower((SELECT per(id))) = :v|created = ? OR lower((SELECT per(id))) = ?::timestamp",
            "created = :v OR coalesce(lower(per(id)), upper(per(id))) = :v|created = ? OR coalesce(lower(per(id)), upper(per(id))) = ?::timestamp",
            "created = :v OR greatest(lower(per(id)), '2020-01-01') >= :v|created = ? OR greatest(lower(per(id)), '2020-01-01') >= ?::timestamp",
            "created = :v OR nullif(lower(per(id)), '2020-01-01') = :v|created = ? OR nullif(lower(per(id)), '2020-01-01') = ?::timestamp",
            "data = :v OR trim('\\x00' from bin(id)) = :v|data = ? OR trim('\\x00' from bin(id)) = ?::bytea"
        }
    )
    void shouldKeepAComparisonThatTheTypeOfAnotherUseMayFit(String condition, String executable) {
        assertEquals(
            "SELECT id FROM docs WHERE " + executable,
            comparedModel("SELECT id FROM docs WHERE " + condition).executableSql()
        );
    }

    /** The model one read of the compared schema analyzes. */
    private QueryModel comparedModel(String sql) {
        return analyzer.analyze(new Query("ReadDocs", QueryType.MANY, sql), PARSER.parse(sql), comparedSchema);
    }

    /** The rejection one query of the expression schema reports. */
    private String expressionRejection(String sql) {
        return assertThrows(
            UnsupportedOperationException.class,
            () -> expressionModel(sql)
        )
            .getMessage();
    }

    /** The model one read of the expression schema analyzes. */
    private QueryModel expressionModel(String sql) {
        return analyzer.analyze(
            new Query("ReadItems", QueryType.MANY, sql),
            PARSER.parse(sql),
            expressionSchema
        );
    }

    /** The model one write of the expression schema analyzes. */
    private QueryModel expressionWrite(String sql) {
        return analyzer.analyze(
            new Query("ChangeItems", QueryType.EXEC, sql),
            PARSER.parse(sql),
            expressionSchema
        );
    }

    @Test
    void shouldResolveQueryParametersInsideInExpression() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            "SELECT * FROM users WHERE id IN ($1, $2, $3)"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(3, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("id", second.name());
        assertEquals(ColumnType.BIGINT, second.type());

        QueryParameter third = model.parameters().get(2);
        assertEquals(3, third.index());
        assertEquals("id", third.name());
        assertEquals(ColumnType.BIGINT, third.type());
    }

    @Test
    void shouldResolveQueryParametersInsideInExpressionInIndexOrder() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            "SELECT * FROM users WHERE id IN ($3, $1, $2)"
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(3, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("id", second.name());
        assertEquals(ColumnType.BIGINT, second.type());

        QueryParameter third = model.parameters().get(2);
        assertEquals(3, third.index());
        assertEquals("id", third.name());
        assertEquals(ColumnType.BIGINT, third.type());
    }

    @Test
    void shouldResolveQueryParametersFromCombinedExpressions() {
        Query query = new Query(
            "FindUsers",
            QueryType.MANY,
            """
                SELECT *
                FROM users
                WHERE id IN ($1, $2)
                  AND (active = $3 OR name = $4)
                """
        );

        ParsedSql parsedSql = PARSER.parse(query.sql());

        QueryModel model = analyzer.analyze(
            query,
            parsedSql,
            schema
        );

        assertEquals(4, model.parameters().size());

        QueryParameter first = model.parameters().get(0);
        assertEquals(1, first.index());
        assertEquals("id", first.name());
        assertEquals(ColumnType.BIGINT, first.type());

        QueryParameter second = model.parameters().get(1);
        assertEquals(2, second.index());
        assertEquals("id", second.name());
        assertEquals(ColumnType.BIGINT, second.type());

        QueryParameter third = model.parameters().get(2);
        assertEquals(3, third.index());
        assertEquals("active", third.name());
        assertEquals(ColumnType.BOOLEAN, third.type());

        QueryParameter fourth = model.parameters().get(3);
        assertEquals(4, fourth.index());
        assertEquals("name", fourth.name());
        assertEquals(ColumnType.VARCHAR, fourth.type());
    }

    @Test
    void shouldProduceExecutableSql() {
        String sql = """
            SELECT id, name
            FROM users
            WHERE id = $1
            """;

        Query query = new Query(
            "GetUser",
            QueryType.ONE,
            sql
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            """
                SELECT id, name
                FROM users
                WHERE id = ?
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(1),
            model.bindingParameterIndexes()
        );
    }

    @Test
    void shouldResolveBindingIndexesInTextualOrder() {
        String sql = """
            SELECT id, name
            FROM users
            WHERE active = $2
              AND id = $1
            """;

        Query query = new Query(
            "FindUser",
            QueryType.ONE,
            sql
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            """
                SELECT id, name
                FROM users
                WHERE active = ?
                  AND id = ?
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "active", ColumnType.BOOLEAN)
            ),
            model.parameters()
        );

        assertEquals(
            List.of(2, 1),
            model.bindingParameterIndexes()
        );
    }

    @Test
    void shouldResolveQuotedIdentifiersWithoutDelimiters() {
        Schema quotedSchema = new Schema(
            List.of(
                new Table(
                    "user data",
                    List.of(
                        new Column("user id", ColumnType.BIGINT, false),
                        new Column("select", ColumnType.VARCHAR, true)
                    ),
                    List.of()
                )
            )
        );

        String sql = """
            SELECT "user id", "select"
            FROM "user data"
            WHERE "select" = $1
            """;

        Query query = new Query(
            "ListUserData",
            QueryType.MANY,
            sql
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(sql),
            quotedSchema
        );

        assertEquals("user data", model.table());

        assertEquals(
            List.of(
                new QueryColumn("user id", ColumnType.BIGINT, false),
                new QueryColumn("select", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "select", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(
            """
                SELECT "user id", "select"
                FROM "user data"
                WHERE "select" = ?
                """,
            model.executableSql()
        );
    }

    @Test
    void shouldResolveEmptyBindingIndexesWithoutParameters() {
        String sql = """
            SELECT id, name
            FROM users
            """;

        Query query = new Query(
            "ListUsers",
            QueryType.MANY,
            sql
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(sql),
            schema
        );

        assertTrue(model.bindingParameterIndexes().isEmpty());
    }

    @Test
    void shouldAnalyzeAliasedSingleTableSelect() {
        String sql = """
            SELECT u.id, u.name
            FROM users u
            WHERE u.name = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("GetUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );
    }

    /**
     * An explicit projection alias names the result column, while its type and
     * nullability still come from the schema column.
     */
    @Test
    void shouldNameSelectedColumnAfterItsAlias() {
        String sql = """
            SELECT id AS user_id, name AS "user name"
            FROM users
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("user name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    @Test
    void shouldNameJoinedSelectedColumnsAfterTheirAliases() {
        String sql = """
            SELECT u.id AS user_id, p.id AS profile_id, p.nickname
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("profile_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    @Test
    void shouldRejectTableNameHiddenByAlias() {
        String sql = """
            SELECT users.id
            FROM users u
            """;

        Query query = new Query("GetUser", QueryType.ONE, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertTrue(exception.getMessage().contains("users"));
    }

    /**
     * A plain {@code SELECT} may omit {@code FROM}, which reads no source at
     * all, so it names no table and returns no table's complete row while its
     * projection states the result columns, as a sequence value is read.
     */
    @Test
    void shouldAnalyzeASelectWithoutFrom() {
        String sql = "SELECT nextval('order_number_seq')::bigint AS next";

        QueryModel model = analyzer.analyze(
            new Query("NextOrderNumber", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(new QueryColumn("next", ColumnType.BIGINT, true)),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
    }

    /**
     * A placeholder of a {@code SELECT} without {@code FROM} is typed by its
     * own cast, as it is in a query that reads a source, so an advisory lock
     * takes its key as a parameter.
     */
    @Test
    void shouldTypeAPlaceholderOfASelectWithoutFrom() {
        String sql = "SELECT pg_try_advisory_xact_lock(:key::bigint)::boolean AS locked";

        QueryModel model = analyzer.analyze(
            new Query("TryLockOrder", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(new QueryColumn("locked", ColumnType.BOOLEAN, true)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "key", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /** A {@code WITH} body may omit {@code FROM} and exposes its own columns. */
    @Test
    void shouldAnalyzeASelectWithoutFromAsAWithBody() {
        String sql = "WITH levels AS (SELECT CAST(1 AS integer) AS level) SELECT level FROM levels";

        QueryModel model = analyzer.analyze(
            new Query("ListLevels", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("levels", model.table());

        assertEquals(
            List.of(new QueryColumn("level", ColumnType.INTEGER, true)),
            model.columns()
        );
    }

    /** A subquery source may omit {@code FROM} and exposes its own columns. */
    @Test
    void shouldAnalyzeASelectWithoutFromAsASubquerySource() {
        String sql = "SELECT s.next FROM (SELECT nextval('order_number_seq')::bigint AS next) s";

        QueryModel model = analyzer.analyze(
            new Query("NextOrderNumber", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("s", model.table());

        assertEquals(
            List.of(new QueryColumn("next", ColumnType.BIGINT, true)),
            model.columns()
        );
    }

    /**
     * A branch of a set operation may omit {@code FROM}, and its column pairs
     * with the other branches' by position as every branch's does.
     */
    @Test
    void shouldAnalyzeASelectWithoutFromAsASetOperationBranch() {
        String sql = """
            SELECT CAST(0 AS bigint) AS id
            UNION ALL
            SELECT id
            FROM users
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
            model.columns()
        );
    }

    /**
     * A predicate subquery may omit {@code FROM}, which reads one row of its
     * written values, so an {@code EXISTS} of such a subquery is analyzed as
     * every predicate subquery is.
     */
    @Test
    void shouldAnalyzeASelectWithoutFromInsideExists() {
        String sql = """
            SELECT id
            FROM users
            WHERE EXISTS (SELECT 1)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
    }

    /**
     * A bare {@code *} in a {@code SELECT} without {@code FROM} has no source
     * to expand, so it is rejected wherever such a {@code SELECT} is analyzed,
     * naming the items that state its result.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT *",
            "SELECT id FROM users WHERE EXISTS (SELECT *)"
        }
    )
    void shouldRejectABareWildcardWithoutFrom(String sql) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "SELECT * without FROM selects no columns;"
                + " list each value with a cast and an alias,"
                + " such as SELECT now()::timestamptz AS now.",
            exception.getMessage()
        );
    }

    /**
     * An aliased {@code EXISTS} projection is one non-null {@code BOOLEAN}
     * result column, and its subquery is analyzed as the predicate's own
     * subquery is, so the placeholder inside it is typed by that subquery's
     * level while the projection reads no outer source.
     */
    @Test
    void shouldAnalyzeAnExistsProjectionWithoutFrom() {
        String sql = "SELECT EXISTS (SELECT 1 FROM users WHERE name = :name) AS present";

        QueryModel model = analyzer.analyze(
            new Query("UserExists", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(new QueryColumn("present", ColumnType.BOOLEAN, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );
    }

    /**
     * An {@code EXISTS} projection stands in its own position beside a direct
     * column, and its subquery resolves a correlated reference through the
     * level the projection stands in, so a placeholder inside it binds in the
     * textual order the query writes it in, before an outer {@code WHERE}
     * placeholder written after it.
     */
    @Test
    void shouldAnalyzeACorrelatedExistsProjectionBesideAColumn() {
        String sql = """
            SELECT u.id,
                   EXISTS (
                       SELECT 1
                       FROM orders o
                       WHERE o.user_id = u.id AND o.total = :total
                   ) AS ordered
            FROM users u
            WHERE u.name = :name
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserOrderFlags", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("ordered", ColumnType.BOOLEAN, false)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "total", ColumnType.DECIMAL),
                new QueryParameter(2, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );
    }

    /**
     * An {@code EXISTS} projection written without an alias needs none,
     * because it names its own result column {@code exists}, the name
     * PostgreSQL 16 gives the predicate's column, and stays the non-null
     * {@code BOOLEAN} its aliased form is.
     */
    @Test
    void shouldNameAnUnaliasedExistsProjectionExists() {
        assertEquals(
            List.of(new QueryColumn("exists", ColumnType.BOOLEAN, false)),
            existsColumns("SELECT EXISTS (SELECT 1 FROM users) FROM users")
        );
    }

    /**
     * The name PostgreSQL gives an unaliased {@code EXISTS} projection is the
     * name it stores for the column, so every position that reads the
     * projection reads it under that name: a derived source exposes it as a
     * column of its own and expands it through a wildcard as a delimited
     * identifier, a {@code WITH} body exposes it to the query that reads it,
     * and the leftmost branch of a set operation names the paired column.
     */
    @Test
    void shouldExposeAnUnaliasedExistsProjectionUnderItsStoredName() {
        assertEquals(
            List.of(new QueryColumn("exists", ColumnType.BOOLEAN, false)),
            existsColumns(
                "SELECT s.\"exists\" FROM (SELECT EXISTS (SELECT 1 FROM orders) FROM users) s"
            )
        );

        QueryModel expanded = existsModel(
            "SELECT * FROM (SELECT EXISTS (SELECT 1 FROM orders) FROM users) s"
        );

        assertEquals(
            List.of(new QueryColumn("exists", ColumnType.BOOLEAN, false)),
            expanded.columns()
        );

        assertTrue(
            expanded.executableSql().contains("SELECT \"s\".\"exists\""),
            expanded.executableSql()
        );

        assertEquals(
            List.of(new QueryColumn("exists", ColumnType.BOOLEAN, false)),
            existsColumns(
                "WITH flags AS (SELECT EXISTS (SELECT 1 FROM orders) FROM users)"
                    + " SELECT \"exists\" FROM flags"
            )
        );

        assertEquals(
            List.of(new QueryColumn("exists", ColumnType.BOOLEAN, false)),
            existsColumns(
                "SELECT EXISTS (SELECT 1 FROM orders) FROM users"
                    + " UNION ALL SELECT EXISTS (SELECT 1 FROM profiles) FROM users"
            )
        );
    }

    /**
     * An unaliased {@code EXISTS} projection takes the name PostgreSQL gives
     * its column, so a projection another of whose result columns already takes
     * that name, compared ignoring case and through the columns a wildcard
     * expands, is rejected naming the alias the item needs rather than the cast
     * the computed-projection rejection names.
     */
    @Test
    void shouldRejectAnUnaliasedExistsProjectionWhoseNameAnotherColumnTakes() {
        String rejection = "An EXISTS projection requires a result alias,"
            + " such as EXISTS (SELECT 1 FROM ...) AS present.";

        assertEquals(
            rejection,
            existsRejection(
                "SELECT EXISTS (SELECT 1 FROM orders), EXISTS (SELECT 1 FROM profiles) FROM users"
            )
        );

        assertEquals(
            rejection,
            existsRejection(
                "SELECT id AS \"exists\", EXISTS (SELECT 1 FROM orders) FROM users"
            )
        );

        assertEquals(
            rejection,
            existsRejection(
                "SELECT EXISTS (SELECT 1 FROM orders), id AS \"exists\" FROM users"
            )
        );

        assertEquals(
            rejection,
            existsRejection(
                "SELECT id AS \"Exists\", EXISTS (SELECT 1 FROM orders) FROM users"
            )
        );

        assertEquals(
            rejection,
            existsRejection(
                "SELECT s.\"exists\", EXISTS (SELECT 1 FROM orders) FROM"
                    + " (SELECT EXISTS (SELECT 1 FROM orders) FROM users) s"
            )
        );

        assertEquals(
            rejection,
            existsRejection(
                "SELECT s.*, EXISTS (SELECT 1 FROM orders) FROM"
                    + " (SELECT EXISTS (SELECT 1 FROM orders) FROM users) s"
            )
        );

        assertEquals(
            rejection,
            existsRejection(
                "SELECT EXISTS (SELECT 1 FROM orders), s.* FROM"
                    + " (SELECT EXISTS (SELECT 1 FROM orders) FROM users) s"
            )
        );
    }

    /** The columns one read of the join schema selects, in projection order. */
    private List<QueryColumn> existsColumns(String sql) {
        return existsModel(sql).columns();
    }

    /** The rejection one read of the join schema reports. */
    private String existsRejection(String sql) {
        return assertThrows(
            UnsupportedOperationException.class,
            () -> existsModel(sql)
        )
            .getMessage();
    }

    /** One analyzed read of the join schema, whose rows an EXISTS flags. */
    private QueryModel existsModel(String sql) {
        return analyzer.analyze(
            new Query("ListUserFlags", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );
    }

    /**
     * A branch of a set operation other than the leftmost names no result
     * column, so an {@code EXISTS} projection there may omit its alias, as an
     * unaliased cast and aggregate may, and the leftmost branch names the
     * paired column.
     */
    @Test
    void shouldAcceptAnUnaliasedExistsProjectionOutsideTheLeftmostBranch() {
        String sql = """
            SELECT EXISTS (SELECT 1 FROM users) AS present
            FROM users
            UNION ALL
            SELECT EXISTS (SELECT 1 FROM orders)
            FROM users
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserFlags", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("present", ColumnType.BOOLEAN, false)),
            model.columns()
        );
    }

    @Test
    void shouldAnalyzeSingleInnerJoin() {
        String sql = """
            SELECT u.id, p.id, p.nickname
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            WHERE u.id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("GetUserProfile", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    @Test
    void shouldAnalyzeExplicitInnerJoinWithMultipleSources() {
        String sql = """
            SELECT u.name, p.nickname, o.total
            FROM users u
            INNER JOIN profiles p ON p.user_id = u.id
            INNER JOIN orders o ON o.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("nickname", ColumnType.VARCHAR, true),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /**
     * A left-joined source contributes no row when the join finds no match, so
     * every column projected from it is nullable even when its schema
     * declaration is not. Both accepted spellings are analyzed identically.
     */
    @ParameterizedTest
    @ValueSource(strings = { "LEFT JOIN", "LEFT OUTER JOIN" })
    void shouldAnalyzeLeftJoinWithNullableJoinedColumns(String joinKeywords) {
        String sql = """
            SELECT u.id, p.id AS profile_id, p.nickname
            FROM users u
            %s profiles p ON p.user_id = u.id
            """.formatted(joinKeywords);

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("profile_id", ColumnType.BIGINT, true),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A bare wildcard embeds the row of every table source, each in its written
     * position, and the row of a left-joined source is one nullable component
     * whose own columns keep their declared nullability.
     */
    @Test
    void shouldEmbedTheRowOfALeftJoinedSourceAsNullable() {
        String sql = """
            SELECT *
            FROM users u
            LEFT JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                QueryColumn.row(
                    "u",
                    "users",
                    List.of(
                        new QueryColumn("id", ColumnType.BIGINT, false),
                        new QueryColumn("name", ColumnType.VARCHAR, true)
                    )
                ),
                QueryColumn.row(
                    "p",
                    true,
                    "profiles",
                    List.of(
                        new QueryColumn("id", ColumnType.BIGINT, false),
                        new QueryColumn("user_id", ColumnType.BIGINT, false),
                        new QueryColumn("nickname", ColumnType.VARCHAR, true)
                    )
                )
            ),
            model.columns()
        );
    }

    @Test
    void shouldEmbedTheRowOfAQualifiedLeftJoinedWildcardAsNullable() {
        String sql = """
            SELECT p.*, u.name
            FROM users u
            LEFT JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                QueryColumn.row(
                    "p",
                    true,
                    "profiles",
                    List.of(
                        new QueryColumn("id", ColumnType.BIGINT, false),
                        new QueryColumn("user_id", ColumnType.BIGINT, false),
                        new QueryColumn("nickname", ColumnType.VARCHAR, true)
                    )
                ),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * Inner and left joins may be chained in either order, and only the
     * left-joined sources become nullable.
     */
    @Test
    void shouldAnalyzeLeftJoinAfterInnerJoin() {
        String sql = """
            SELECT p.id, p.nickname, o.id, o.total
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            LEFT JOIN orders o ON o.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true),
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    @Test
    void shouldAnalyzeInnerJoinAfterLeftJoin() {
        String sql = """
            SELECT p.id, o.id, o.total
            FROM users u
            LEFT JOIN profiles p ON p.user_id = u.id
            JOIN orders o ON o.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /** A left join changes no parameter and no binding order. */
    @Test
    void shouldResolveLeftJoinedParametersInTextualBindingOrder() {
        String sql = """
            SELECT u.id, p.nickname
            FROM users u
            LEFT JOIN profiles p ON p.user_id = u.id
            WHERE u.id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("GetUserProfile", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A {@code RIGHT JOIN} null-extends every source of its join group written
     * before it, so every column read from them is nullable even when the
     * schema declares it {@code NOT NULL}, while its own joined source keeps
     * its schema nullability. Both accepted spellings are analyzed identically.
     */
    @ParameterizedTest
    @ValueSource(strings = { "RIGHT JOIN", "RIGHT OUTER JOIN" })
    void shouldAnalyzeRightJoinWithNullableEarlierColumns(String joinKeywords) {
        String sql = """
            SELECT u.id, u.name, p.id AS profile_id, p.nickname
            FROM users u
            %s profiles p ON p.user_id = u.id
            """.formatted(joinKeywords);

        QueryModel model = analyzer.analyze(
            new Query("ListProfileUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("profile_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A {@code RIGHT JOIN} null-extends every earlier source of its group, not
     * only the first, so both sources joined before it read as nullable.
     */
    @Test
    void shouldNullExtendEveryEarlierSourceOfARightJoinedGroup() {
        String sql = """
            SELECT u.id, o.id AS order_id, p.id AS profile_id
            FROM users u
            JOIN orders o ON o.user_id = u.id
            RIGHT JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListProfileOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("order_id", ColumnType.BIGINT, true),
                new QueryColumn("profile_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A {@code FULL JOIN} null-extends the earlier sources of its group and its
     * own joined source, so every column of both sides is nullable. Both
     * accepted spellings are analyzed identically.
     */
    @ParameterizedTest
    @ValueSource(strings = { "FULL JOIN", "FULL OUTER JOIN" })
    void shouldAnalyzeFullJoinWithNullableColumnsOnBothSides(String joinKeywords) {
        String sql = """
            SELECT u.id, p.id AS profile_id, p.nickname
            FROM users u
            %s profiles p ON p.user_id = u.id
            """.formatted(joinKeywords);

        QueryModel model = analyzer.analyze(
            new Query("ListUsersAndProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("profile_id", ColumnType.BIGINT, true),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * Each wildcard of a {@code FULL JOIN} embeds the row of its own source as
     * a nullable component, because either side may read no row, while the
     * embedded rows keep their declared column nullability.
     */
    @Test
    void shouldEmbedTheRowOfEachFullJoinedSourceAsNullable() {
        String sql = """
            SELECT u.*, p.*
            FROM users u
            FULL JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUsersAndProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(nullableUsersRow("u"), nullableProfilesRow("p")),
            model.columns()
        );
    }

    /**
     * A {@code RIGHT JOIN} leaves its own joined source complete, so a lone
     * wildcard of it returns that table's shared row, while a lone wildcard of
     * the null-extended source it was joined onto returns a result of its own
     * holding that row as one nullable component.
     */
    @Test
    void shouldResolveRowTableOfALoneRightJoinedWildcard() {
        String joinedSql = "SELECT p.* FROM users u RIGHT JOIN profiles p ON p.user_id = u.id";

        QueryModel joined = analyzer.analyze(
            new Query("ListProfiles", QueryType.MANY, joinedSql),
            PARSER.parse(joinedSql),
            joinSchema
        );

        assertEquals("profiles", joined.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            joined.columns()
        );

        String nullExtendedSql = "SELECT u.* FROM users u RIGHT JOIN profiles p ON p.user_id = u.id";

        QueryModel nullExtended = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, nullExtendedSql),
            PARSER.parse(nullExtendedSql),
            joinSchema
        );

        assertNull(nullExtended.rowTable());

        assertEquals(List.of(nullableUsersRow("u")), nullExtended.columns());
    }

    /**
     * A {@code FULL JOIN} null-extends a derived source as it does a table
     * source, so the wildcard of its own columns exposes every one of them as
     * nullable, and the source it was joined onto reads as nullable too.
     */
    @Test
    void shouldExposeEveryColumnOfAFullJoinedDerivedSourceAsNullable() {
        String sql = """
            WITH recent AS (SELECT * FROM orders)
            SELECT recent.*, u.name
            FROM users u
            FULL JOIN recent ON recent.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListRecentOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("user_id", ColumnType.BIGINT, true),
                new QueryColumn("total", ColumnType.DECIMAL, true),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A comma-separated {@code FROM} list is a join group of its own, so a
     * {@code RIGHT JOIN} of a later group null-extends that group's own
     * sources alone and leaves an earlier group's source complete.
     */
    @Test
    void shouldNullExtendOnlyTheGroupOfARightJoinedCommaItem() {
        String sql = """
            SELECT u.id, o.id AS order_id, p.id AS profile_id
            FROM users u, orders o
            RIGHT JOIN profiles p ON p.user_id = o.user_id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListProfileOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("order_id", ColumnType.BIGINT, true),
                new QueryColumn("profile_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A comma-separated {@code FROM} list reads every group in one level, so
     * the projection and the {@code WHERE} predicate see each of them and a
     * placeholder compared with a column of either is typed from that column.
     */
    @Test
    void shouldAnalyzeCommaSeparatedReadSources() {
        String sql = """
            SELECT u.id, o.total
            FROM users u, orders o
            WHERE o.user_id = u.id
              AND o.total = :total
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A {@code CROSS JOIN} joins the group it is written onto rather than
     * starting one, so a later join condition still reads the source the group
     * started with, and no source of a cross join is null-extended.
     */
    @Test
    void shouldAnalyzeCrossJoinInsideItsOwnGroup() {
        String sql = """
            SELECT u.id, p.id AS profile_id, o.id AS order_id
            FROM users u
            CROSS JOIN profiles p
            JOIN orders o ON o.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfileOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("profile_id", ColumnType.BIGINT, false),
                new QueryColumn("order_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A comma starts a join group, so a join condition written after one sees
     * that group alone and a reference to an earlier group is an unknown
     * qualifier, as PostgreSQL rejects it.
     */
    @Test
    void shouldRejectAReadJoinConditionOutsideItsJoinGroup() {
        String sql = """
            SELECT u.id
            FROM users u, profiles p
            JOIN orders o ON o.user_id = u.id
            """;

        Query query = new Query("ListIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Unknown source qualifier in query: u; the sources are p, o",
            exception.getMessage()
        );
    }

    /**
     * A comma-separated list inside a predicate subquery reads the levels
     * enclosing it as one correlated source, so a condition of its own group
     * and its {@code WHERE} may name a column of the outer query.
     */
    @Test
    void shouldAnalyzeACorrelatedCommaSeparatedListInsideExists() {
        String sql = """
            SELECT u.id
            FROM users u
            WHERE EXISTS (SELECT p.id
                          FROM profiles p, orders o
                          JOIN users x ON x.id = o.user_id
                          WHERE p.user_id = u.id
                            AND o.total = :total)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderingUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A join condition of every supported kind types its placeholders from the
     * columns of its own group, across a comma-separated list, and every
     * occurrence binds in the textual order of the query.
     */
    @Test
    void shouldTypeJoinConditionPlaceholdersOfEveryJoinKindInTextualBindingOrder() {
        String sql = """
            SELECT u.id
            FROM users u
                     LEFT JOIN profiles p ON p.user_id = u.id AND p.nickname = $2,
                 orders o
                     RIGHT JOIN users x ON x.id = o.user_id AND o.total = $3
                     FULL JOIN profiles q ON q.user_id = x.id AND q.nickname = $4
            WHERE u.id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR),
                new QueryParameter(3, "total", ColumnType.DECIMAL),
                new QueryParameter(4, "nickname", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 3, 4, 1), model.bindingParameterIndexes());
    }

    /**
     * A bare wildcard over joined sources embeds one row of each source's
     * table, in source order, named after the name each source exposes.
     */
    @Test
    void shouldExpandAllColumnsAcrossJoinedSourcesInOrder() {
        String sql = """
            SELECT *
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(usersRow("u"), profilesRow("p")),
            model.columns()
        );
    }

    /**
     * Each qualified wildcard of a joined read embeds the row of its own
     * source's table, in its written position.
     */
    @Test
    void shouldEmbedTheRowOfEachQualifiedWildcardOfAJoinedRead() {
        String sql = """
            SELECT u.*, p.*
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(usersRow("u"), profilesRow("p")),
            model.columns()
        );
    }

    /**
     * One table read under two aliases embeds that one table's row twice, each
     * component named after its own alias.
     */
    @Test
    void shouldEmbedOneTableRowUnderEachOfItsAliases() {
        String sql = """
            SELECT u.*, parent.*
            FROM users u
            JOIN users parent ON parent.id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserParents", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(usersRow("u"), usersRow("parent")),
            model.columns()
        );
    }

    /**
     * A wildcard embeds its source's row in its written position while every
     * other item stays a flat component of the selected order, a column and an
     * aliased count included.
     */
    @Test
    void shouldExpandQualifiedAllColumnsForOneSource() {
        String sql = """
            SELECT p.*, u.name
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                profilesRow("p"),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    @Test
    void shouldEmbedTheRowOfAWildcardBesideAScalarCount() {
        String sql = """
            SELECT u.*, COUNT(*) AS profiles
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            GROUP BY u.id, u.name
            """;

        QueryModel model = analyzer.analyze(
            new Query("CountUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                usersRow("u"),
                new QueryColumn("profiles", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A derived source has no row record, so its wildcard stays its own
     * columns, and the wildcard of its body expands there as it does in any
     * analyzed {@code SELECT}.
     */
    @Test
    void shouldExpandTheWildcardOfADerivedSourceAsItsOwnColumns() {
        String sql = """
            WITH recent AS (SELECT * FROM orders)
            SELECT recent.*, u.name
            FROM users u
            JOIN recent ON recent.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListRecentOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /** The embedded row of the {@code users} table under one exposed name. */
    private QueryColumn usersRow(String name) {
        return QueryColumn.row(
            name,
            "users",
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            )
        );
    }

    /** The embedded row of the {@code profiles} table under one exposed name. */
    private QueryColumn profilesRow(String name) {
        return QueryColumn.row(
            name,
            "profiles",
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            )
        );
    }

    /** The same {@code users} row, nullable because its source may be absent. */
    private QueryColumn nullableUsersRow(String name) {
        return QueryColumn.row(
            name,
            true,
            "users",
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            )
        );
    }

    /** The same {@code profiles} row, nullable because its source may be absent. */
    private QueryColumn nullableProfilesRow(String name) {
        return QueryColumn.row(
            name,
            true,
            "profiles",
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            )
        );
    }

    /**
     * A query whose result is one complete table row carries the schema's own
     * spelling of that table, so every such query shares one row identity
     * regardless of the alias or spelling it used.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT * FROM users",
            "SELECT * FROM Users",
            "SELECT u.* FROM users u",
            "SELECT u.* FROM USERS u"
        }
    )
    void shouldResolveRowTableForFullRowSelect(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals("users", model.rowTable());
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id) VALUES ($1) RETURNING *",
            "UPDATE Users SET name = $2 WHERE id = $1 RETURNING *",
            "DELETE FROM users WHERE id = $1 RETURNING *"
        }
    )
    void shouldResolveRowTableForReturningAllColumns(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("WriteUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals("users", model.rowTable());
    }

    /**
     * Every other result shape stays specific to its query, including an
     * explicit list of every column and a wildcard combined with another item.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id, name, active FROM users",
            "SELECT *, id FROM users",
            "SELECT id, * FROM users",
            "INSERT INTO users (id) VALUES ($1) RETURNING id, name, active",
            "INSERT INTO users (id) VALUES ($1) RETURNING id AS a, name AS b, active AS c",
            "DELETE FROM users WHERE id = $1 RETURNING id"
        }
    )
    void shouldNotResolveRowTableForQuerySpecificResult(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ReadUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertNull(model.rowTable());
    }

    /**
     * A bare wildcard of a joined read covers every source, so it returns a
     * result of its own rather than one table's shared row.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT * FROM users u JOIN profiles p ON p.user_id = u.id",
            "SELECT * FROM users u LEFT JOIN profiles p ON p.user_id = u.id"
        }
    )
    void shouldNotResolveRowTableForJoinedWildcard(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());
    }

    /**
     * A lone wildcard of one joined source covers exactly that source, so it
     * returns that table's shared row, in the schema's own spelling and with
     * the row's own columns.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT u.* FROM users u JOIN profiles p ON p.user_id = u.id",
            "SELECT users.* FROM users JOIN profiles p ON p.user_id = users.id"
        }
    )
    void shouldResolveRowTableForALoneJoinedWildcard(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A lone wildcard of a left-joined source may read no row, so it returns a
     * result of its own holding that row as one nullable component rather than
     * the row record itself.
     */
    @Test
    void shouldNotResolveRowTableForALoneLeftJoinedWildcard() {
        String sql = "SELECT p.* FROM users u LEFT JOIN profiles p ON p.user_id = u.id";

        QueryModel model = analyzer.analyze(
            new Query("ListProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                QueryColumn.row(
                    "p",
                    true,
                    "profiles",
                    List.of(
                        new QueryColumn("id", ColumnType.BIGINT, false),
                        new QueryColumn("user_id", ColumnType.BIGINT, false),
                        new QueryColumn("nickname", ColumnType.VARCHAR, true)
                    )
                )
            ),
            model.columns()
        );
    }

    /**
     * A single-source wildcard written beside another item embeds that table's
     * row in its own position instead of returning the row itself.
     */
    @Test
    void shouldEmbedTheRowOfASingleSourceWildcardBesideAnotherItem() {
        String sql = "SELECT *, id FROM users";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                QueryColumn.row(
                    "users",
                    "users",
                    List.of(
                        new QueryColumn("id", ColumnType.BIGINT, false),
                        new QueryColumn("name", ColumnType.VARCHAR, true),
                        new QueryColumn("active", ColumnType.BOOLEAN, true)
                    )
                ),
                new QueryColumn("id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    @Test
    void shouldNotResolveRowTableForExecWrite() {
        String sql = "DELETE FROM users WHERE id = $1";

        QueryModel model = analyzer.analyze(
            new Query("DeleteUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            schema
        );

        assertNull(model.rowTable());
    }

    /**
     * The executed statement lists the columns a wildcard was analyzed as,
     * each under the name PostgreSQL stores for it, so a column the database
     * gains after generation shifts no value the generated mapper reads.
     */
    @Test
    void shouldWriteTheColumnsOfASingleSourceWildcard() {
        String sql = "SELECT * FROM users";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            "SELECT \"users\".\"id\", \"users\".\"name\", \"users\".\"active\" FROM users",
            model.executableSql()
        );
    }

    /**
     * A wildcard of a joined read lists its columns under the name each source
     * exposes: {@code qualifier.*} the columns of that one source, and a bare
     * {@code *} the columns of every source of the level, in the order
     * PostgreSQL expands them.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT u.* FROM users u JOIN profiles p ON p.user_id = u.id"
                + "|SELECT \"u\".\"id\", \"u\".\"name\""
                + " FROM users u JOIN profiles p ON p.user_id = u.id",
            "SELECT u.*, p.* FROM users u JOIN profiles p ON p.user_id = u.id"
                + "|SELECT \"u\".\"id\", \"u\".\"name\","
                + " \"p\".\"id\", \"p\".\"user_id\", \"p\".\"nickname\""
                + " FROM users u JOIN profiles p ON p.user_id = u.id",
            "SELECT * FROM users u JOIN profiles p ON p.user_id = u.id"
                + "|SELECT \"u\".\"id\", \"u\".\"name\","
                + " \"p\".\"id\", \"p\".\"user_id\", \"p\".\"nickname\""
                + " FROM users u JOIN profiles p ON p.user_id = u.id",
            "SELECT users.* FROM users JOIN profiles p ON p.user_id = users.id"
                + "|SELECT \"users\".\"id\", \"users\".\"name\""
                + " FROM users JOIN profiles p ON p.user_id = users.id"
        }
    )
    void shouldWriteTheColumnsOfAJoinedWildcard(String sql, String executableSql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(executableSql, model.executableSql());
    }

    /**
     * The query a column added to a joined table would otherwise shift: the
     * wildcard of the joined source lists that source's own columns, so the
     * item written after it keeps its own position in the result.
     */
    @Test
    void shouldWriteTheColumnsOfAWildcardBesideAColumnOfAnotherSource() {
        String sql = "SELECT o.*, c.email FROM orders o JOIN customers c ON c.id = o.customer_id";

        QueryModel model = analyzer.analyze(
            new Query("ListOrderCustomerEmails", QueryType.MANY, sql),
            PARSER.parse(sql),
            probeSchema
        );

        assertEquals(
            "SELECT \"o\".\"id\", \"o\".\"customer_id\", \"o\".\"total\", c.email"
                + " FROM orders o JOIN customers c ON c.id = o.customer_id",
            model.executableSql()
        );

        assertEquals(
            List.of(
                QueryColumn.row(
                    "o",
                    "orders",
                    List.of(
                        new QueryColumn("id", ColumnType.BIGINT, false),
                        new QueryColumn("customer_id", ColumnType.BIGINT, false),
                        new QueryColumn("total", ColumnType.DECIMAL, true)
                    )
                ),
                new QueryColumn("email", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A bare {@code *} over a join group that merges columns writes each merged
     * column unqualified, as PostgreSQL exposes it, and every other column
     * under the name its own source exposes, while
     * {@code qualifier.*} of a member of such a group lists that source's own
     * columns, the merged name included.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT * FROM tasks t JOIN counters c USING (project_id)"
                + "|SELECT \"project_id\","
                + " \"t\".\"id\", \"t\".\"owner_id\", \"t\".\"sprint_id\", \"t\".\"title\","
                + " \"c\".\"owner_id\", \"c\".\"sprint_id\", \"c\".\"total\""
                + " FROM tasks t JOIN counters c USING (project_id)",
            "SELECT * FROM tasks t FULL JOIN counters c USING (project_id)"
                + "|SELECT \"project_id\","
                + " \"t\".\"id\", \"t\".\"owner_id\", \"t\".\"sprint_id\", \"t\".\"title\","
                + " \"c\".\"owner_id\", \"c\".\"sprint_id\", \"c\".\"total\""
                + " FROM tasks t FULL JOIN counters c USING (project_id)",
            "SELECT * FROM tasks t NATURAL JOIN counters c"
                + "|SELECT \"project_id\", \"owner_id\", \"sprint_id\","
                + " \"t\".\"id\", \"t\".\"title\", \"c\".\"total\""
                + " FROM tasks t NATURAL JOIN counters c",
            "SELECT t.* FROM tasks t JOIN counters c USING (project_id)"
                + "|SELECT \"t\".\"id\", \"t\".\"project_id\", \"t\".\"owner_id\","
                + " \"t\".\"sprint_id\", \"t\".\"title\""
                + " FROM tasks t JOIN counters c USING (project_id)"
        }
    )
    void shouldWriteTheColumnsOfAWildcardOverAMergingGroup(String sql, String executableSql) {
        QueryModel model = analyzer.analyze(
            new Query("ListTaskCounters", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(executableSql, model.executableSql());
    }

    /**
     * A bare {@code *} whose merged column another source of the same
     * {@code FROM} clause also has is rejected, because the executed statement
     * can only write that column unqualified, which PostgreSQL would read as
     * an ambiguous reference. A source that is joined into the group with the
     * same name merges its own column away instead, so it is accepted.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT * FROM tasks t JOIN counters c USING (project_id)"
                + " JOIN sprints s ON s.project_id = t.project_id",
            "SELECT * FROM tasks t JOIN counters c USING (project_id), sprints s"
        }
    )
    void shouldRejectABareWildcardWhoseMergedColumnIsAmbiguous(String sql) {
        Query query = new Query("ListTaskCounters", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, mergeSchema)
        );

        assertEquals(
            "A bare * cannot list the merged column 'project_id' of a USING or NATURAL join,"
                + " because another source of the same FROM clause also has a column"
                + " 'project_id'; list the columns the query needs instead.",
            exception.getMessage()
        );
    }

    @Test
    void shouldWriteTheColumnsOfABareWildcardOverTwoMergingJoinsOfOneName() {
        String sql = "SELECT * FROM tasks t JOIN counters c USING (project_id)"
            + " JOIN sprints s USING (project_id)";

        QueryModel model = analyzer.analyze(
            new Query("ListTaskCounters", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            "SELECT \"project_id\","
                + " \"t\".\"id\", \"t\".\"owner_id\", \"t\".\"sprint_id\", \"t\".\"title\","
                + " \"c\".\"owner_id\", \"c\".\"sprint_id\", \"c\".\"total\","
                + " \"s\".\"sprint_name\""
                + " FROM tasks t JOIN counters c USING (project_id)"
                + " JOIN sprints s USING (project_id)",
            model.executableSql()
        );
    }

    /**
     * A wildcard of a derived source lists the columns that source exposes
     * under the name it is read through: the name a {@code WITH} clause
     * declares, the alias a source of it writes, and the alias a subquery
     * source requires. The body of such a source expands its own wildcard
     * where it is written.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "WITH recent AS (SELECT * FROM orders) SELECT * FROM recent"
                + "|WITH recent AS"
                + " (SELECT \"orders\".\"id\", \"orders\".\"user_id\", \"orders\".\"total\""
                + " FROM orders)"
                + " SELECT \"recent\".\"id\", \"recent\".\"user_id\", \"recent\".\"total\""
                + " FROM recent",
            "WITH recent AS (SELECT * FROM orders) SELECT r.* FROM recent r"
                + "|WITH recent AS"
                + " (SELECT \"orders\".\"id\", \"orders\".\"user_id\", \"orders\".\"total\""
                + " FROM orders)"
                + " SELECT \"r\".\"id\", \"r\".\"user_id\", \"r\".\"total\""
                + " FROM recent r",
            "SELECT * FROM (SELECT id, name FROM users) s"
                + "|SELECT \"s\".\"id\", \"s\".\"name\" FROM (SELECT id, name FROM users) s",
            "SELECT s.* FROM (SELECT * FROM users) s"
                + "|SELECT \"s\".\"id\", \"s\".\"name\""
                + " FROM (SELECT \"users\".\"id\", \"users\".\"name\" FROM users) s"
        }
    )
    void shouldWriteTheColumnsOfAWildcardOfADerivedSource(String sql, String executableSql) {
        QueryModel model = analyzer.analyze(
            new Query("ListRecentOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(executableSql, model.executableSql());
    }

    /** Each branch of a set operation expands its own wildcard. */
    @Test
    void shouldWriteTheColumnsOfEachSetOperationBranchWildcard() {
        String sql = "SELECT * FROM users WHERE id = $1 UNION ALL SELECT * FROM users";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            "SELECT \"users\".\"id\", \"users\".\"name\", \"users\".\"active\""
                + " FROM users WHERE id = ?"
                + " UNION ALL"
                + " SELECT \"users\".\"id\", \"users\".\"name\", \"users\".\"active\" FROM users",
            model.executableSql()
        );
    }

    /**
     * A wildcard of a predicate subquery is analyzed by no projection rule, so
     * it reaches the database as the query writes it, as every other item
     * there does.
     */
    @Test
    void shouldLeaveTheWildcardOfAPredicateSubqueryAsWritten() {
        String sql = "SELECT u.id FROM users u WHERE EXISTS (SELECT * FROM profiles p"
            + " WHERE p.user_id = u.id)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(sql, model.executableSql());
    }

    /**
     * A returned wildcard lists the target's columns under the name the write
     * exposes it as, which is its alias where it writes one, and an item
     * written beside it reaches the database as written.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "INSERT INTO users (id, name) VALUES ($1, $2) RETURNING *"
                + "|INSERT INTO users (id, name) VALUES (?, ?)"
                + " RETURNING \"users\".\"id\", \"users\".\"name\", \"users\".\"active\"",
            "INSERT INTO users AS u (id, name) VALUES ($1, $2) RETURNING *"
                + "|INSERT INTO users AS u (id, name) VALUES (?, ?)"
                + " RETURNING \"u\".\"id\", \"u\".\"name\", \"u\".\"active\"",
            "INSERT INTO users AS u (id, name) VALUES ($1, $2) RETURNING u.*"
                + "|INSERT INTO users AS u (id, name) VALUES (?, ?)"
                + " RETURNING \"u\".\"id\", \"u\".\"name\", \"u\".\"active\"",
            "UPDATE users SET name = $2 WHERE id = $1 RETURNING *"
                + "|UPDATE users SET name = ? WHERE id = ?"
                + " RETURNING \"users\".\"id\", \"users\".\"name\", \"users\".\"active\"",
            "UPDATE users u SET name = $2 WHERE u.id = $1 RETURNING u.*"
                + "|UPDATE users u SET name = ? WHERE u.id = ?"
                + " RETURNING \"u\".\"id\", \"u\".\"name\", \"u\".\"active\"",
            "DELETE FROM users WHERE id = $1 RETURNING *"
                + "|DELETE FROM users WHERE id = ?"
                + " RETURNING \"users\".\"id\", \"users\".\"name\", \"users\".\"active\"",
            "DELETE FROM users u WHERE u.id = $1 RETURNING u.*"
                + "|DELETE FROM users u WHERE u.id = ?"
                + " RETURNING \"u\".\"id\", \"u\".\"name\", \"u\".\"active\""
        }
    )
    void shouldWriteTheColumnsOfAReturnedWildcard(String sql, String executableSql) {
        QueryModel model = analyzer.analyze(
            new Query("WriteUser", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(executableSql, model.executableSql());
    }

    @Test
    void shouldWriteTheColumnsOfAReturnedWildcardBesideAnotherItem() {
        String sql = "UPDATE users u SET bio = $2 WHERE u.id = $1 RETURNING u.*, nickname";

        QueryModel model = analyzer.analyze(
            new Query("UpdateUserBio", QueryType.MANY, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            "UPDATE users u SET bio = ? WHERE u.id = ?"
                + " RETURNING \"u\".\"id\", \"u\".\"name\", \"u\".\"nickname\", \"u\".\"bio\","
                + " \"u\".\"active\", \"u\".\"version\", \"u\".\"updated_at\", nickname",
            model.executableSql()
        );
    }

    /**
     * Expanding a wildcard moves every character written after it, so the type
     * hints the query writes itself stay where they are written, the hints
     * sqlcj writes at an occurrence typed from another occurrence stay at their
     * own {@code ?}, and the binding order is the order the query writes its
     * placeholders.
     */
    @Test
    void shouldWriteTypeHintsAroundAnExpandedWildcard() {
        String sql = """
            SELECT $1::text AS label, *, $2::text AS note
            FROM users
            WHERE ($3 IS NULL OR name = $3)
              AND id = $4
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(List.of(1, 2, 3, 3, 4), model.bindingParameterIndexes());

        assertEquals(
            """
                SELECT ?::text AS label, "users"."id", "users"."name", "users"."active", ?::text AS note
                FROM users
                WHERE (?::varchar IS NULL OR name = ?)
                  AND id = ?
                """,
            model.executableSql()
        );
    }

    /**
     * Every name of an expanded wildcard is the name PostgreSQL stores, so an
     * undelimited name is written folded, a delimited name as it was declared,
     * and a name holding a space or a keyword reads the column it names.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT * FROM Items"
                + "|SELECT \"items\".\"mixed\", \"items\".\"Delimited\","
                + " \"items\".\"two words\", \"items\".\"select\" FROM Items",
            "SELECT * FROM \"items\""
                + "|SELECT \"items\".\"mixed\", \"items\".\"Delimited\","
                + " \"items\".\"two words\", \"items\".\"select\" FROM \"items\"",
            "SELECT I.* FROM Items I"
                + "|SELECT \"i\".\"mixed\", \"i\".\"Delimited\","
                + " \"i\".\"two words\", \"i\".\"select\" FROM Items I",
            "SELECT \"I\".* FROM Items AS \"I\""
                + "|SELECT \"I\".\"mixed\", \"I\".\"Delimited\","
                + " \"I\".\"two words\", \"I\".\"select\" FROM Items AS \"I\""
        }
    )
    void shouldWriteTheStoredNameOfEachExpandedColumn(String sql, String executableSql) {
        QueryModel model = analyzer.analyze(
            new Query("ListItems", QueryType.MANY, sql),
            PARSER.parse(sql),
            foldingSchema
        );

        assertEquals(executableSql, model.executableSql());
    }

    @Test
    void shouldResolveUniqueUnqualifiedColumnInJoinedQuery() {
        String sql = """
            SELECT nickname, name
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            WHERE nickname = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListNicknames", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("nickname", ColumnType.VARCHAR, true),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "nickname", ColumnType.VARCHAR)),
            model.parameters()
        );
    }

    @Test
    void shouldResolveJoinedParametersInTextualBindingOrder() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            WHERE p.nickname = $2
              AND u.id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindUser", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());
    }

    @Test
    void shouldRejectAmbiguousUnqualifiedColumn() {
        String sql = """
            SELECT id
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            """;

        Query query = new Query("ListIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertTrue(exception.getMessage().contains("id"));
    }

    @Test
    void shouldRejectUnknownColumnQualifier() {
        String sql = """
            SELECT o.id
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            """;

        Query query = new Query("ListIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertTrue(exception.getMessage().contains("o"));
    }

    @Test
    void shouldRejectDuplicateExposedSourceName() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles U ON U.user_id = u.id
            """;

        Query query = new Query("ListIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertTrue(exception.getMessage().contains("U"));
    }

    /**
     * An {@code ON} condition may be any boolean expression, including a
     * composite key, a comparison other than equality, a condition over one
     * source alone, an unqualified column reference, and {@code ON TRUE}.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ON p.user_id = u.id AND p.nickname = u.name",
            "ON p.user_id > u.id",
            "ON p.user_id = p.id",
            "ON user_id = u.id",
            "ON TRUE"
        }
    )
    void shouldAnalyzeJoinConditionOfAnyBooleanExpression(String onClause) {
        String sql = """
            SELECT u.id, p.nickname
            FROM users u
            JOIN profiles p %s
            """.formatted(onClause);

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());
    }

    /**
     * The join kind alone decides nullability, so a filtered left join still
     * reads every column of its joined source as nullable, even one the schema
     * declares {@code NOT NULL}, while the base source keeps its schema
     * nullability.
     */
    @Test
    void shouldReadFilteredLeftJoinedColumnsAsNullable() {
        String sql = """
            SELECT u.id, p.id AS profile_id, p.nickname
            FROM users u
            LEFT JOIN profiles p ON p.user_id = u.id AND p.nickname IS NOT NULL
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("profile_id", ColumnType.BIGINT, true),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A join condition types its placeholders by the {@code WHERE} rules over
     * its own scope, and every occurrence binds in textual order, so a join
     * placeholder binds before a {@code WHERE} one.
     */
    @Test
    void shouldResolveJoinConditionParameterInTextualBindingOrder() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p ON p.user_id = u.id AND p.nickname = $2
            WHERE u.id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindUser", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());
    }

    @Test
    void shouldResolveNamedJoinConditionParameter() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p ON p.user_id = u.id AND p.nickname = :nickname
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindUser", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "nickname", ColumnType.VARCHAR)),
            model.parameters()
        );
    }

    /**
     * A cast placeholder in a join condition states its own type and keeps the
     * compared column's name, as it does in a {@code WHERE} comparison.
     */
    @Test
    void shouldTypeCastJoinConditionPlaceholderFromItsCast() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p ON p.user_id = u.id AND p.nickname = $1::text
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindUser", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "nickname", ColumnType.TEXT)),
            model.parameters()
        );
    }

    /**
     * An {@code ON} condition sees the sources introduced up to and including
     * its own joined source, so a reference to a source joined later is an
     * unknown qualifier.
     */
    @Test
    void shouldRejectJoinConditionReferenceToLaterSource() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p ON p.user_id = o.user_id
            JOIN orders o ON o.user_id = u.id
            """;

        Query query = new Query("ListIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Unknown source qualifier in query: o; the sources are u, p",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectUnknownJoinConditionColumn() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p ON p.missing = u.id
            """;

        Query query = new Query("ListIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Column not found in table profiles: missing",
            exception.getMessage()
        );
    }

    /**
     * A join written as the right side of another join states a source kind
     * this subset does not model, which PostgreSQL reads the doubled
     * {@code JOIN ... JOIN ... ON ... ON ...} spelling as, so it keeps the
     * rejection every other unmodeled join source states. A join written
     * without a condition at all is rejected by PostgreSQL's own grammar.
     */
    @Test
    void shouldRejectARightNestedJoin() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p JOIN orders o ON o.user_id = p.user_id ON p.user_id = u.id
            """;

        Query query = new Query("ListIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Only table join sources are supported.",
            exception.getMessage()
        );
    }

    /**
     * {@code NATURAL INNER JOIN} is the {@code NATURAL JOIN} PostgreSQL states
     * it identically to, so it merges the columns its two sides share exactly as
     * the bare spelling does.
     */
    @ParameterizedTest
    @ValueSource(strings = { "NATURAL JOIN", "NATURAL INNER JOIN" })
    void shouldMergeTheJoinColumnsOfEveryNaturalJoinSpelling(String joinClause) {
        String sql = """
            SELECT *
            FROM users u
            %s profiles p
            """.formatted(joinClause);

        QueryModel model = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            analyzer.analyze(
                new Query("ListIds", QueryType.MANY, sql.replace(joinClause, "NATURAL JOIN")),
                PARSER.parse(sql.replace(joinClause, "NATURAL JOIN")),
                joinSchema
            )
                .columns(),
            model.columns()
        );
    }

    /**
     * The spellings PostgreSQL states identically to a form this subset already
     * supports analyze to that form's own model: parentheses around a join
     * group, around a subquery source, around a cast operand, and around a JSON
     * path state nothing of their own; {@code SOME} is the operator {@code ANY}
     * is; {@code FETCH FIRST ... ROWS ONLY} is {@code LIMIT}; and
     * {@code = ANY (SELECT ...)} is the subquery predicate {@code IN (SELECT ...)}
     * is.
     *
     * <p>A typed literal is the cast of its own string, which PostgreSQL states
     * it as, so it takes that cast's result type.
     *
     * <p>Each of these was rejected while the compiler read its own parse tree,
     * which kept a distinction PostgreSQL's grammar does not.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT s.id FROM ((SELECT id FROM users)) s"
                + "|SELECT s.id FROM (SELECT id FROM users) s",
            "SELECT id FROM users WHERE id = SOME($1)"
                + "|SELECT id FROM users WHERE id = ANY($1)",
            "SELECT id FROM users ORDER BY id FETCH FIRST $1 ROWS ONLY"
                + "|SELECT id FROM users ORDER BY id LIMIT $1",
            "SELECT (document ->> 'k') AS k FROM users"
                + "|SELECT document ->> 'k' AS k FROM users",
            "SELECT id FROM users ORDER BY (:sort)::int"
                + "|SELECT id FROM users ORDER BY :sort::int",
            "SELECT id FROM users WHERE id = ANY (SELECT parent_id FROM users p WHERE p.name = :n)"
                + "|SELECT id FROM users WHERE id IN (SELECT parent_id FROM users p"
                + " WHERE p.name = :n)",
            "SELECT interval '1 day' AS v FROM users|SELECT '1 day'::interval AS v FROM users",
            "SELECT date '2026-12-19' AS v FROM users|SELECT '2026-12-19'::date AS v FROM users",
            "SELECT timestamp '2026-12-19 10:00' AS v FROM users"
                + "|SELECT '2026-12-19 10:00'::timestamp AS v FROM users",
            "SELECT boolean 'true' AS v FROM users|SELECT 'true'::boolean AS v FROM users"
        }
    )
    void shouldAnalyzeASpellingPostgresStatesAsASupportedFormAlike(
        String written,
        String equivalent
    ) {
        QueryModel model = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, written),
            PARSER.parse(written),
            anyListSchema
        );

        QueryModel expected = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, equivalent),
            PARSER.parse(equivalent),
            anyListSchema
        );

        assertEquals(expected.columns(), model.columns());
        assertEquals(expected.parameters(), model.parameters());
    }

    /**
     * The {@code TABLE t} command is no supported read, although PostgreSQL
     * states it identically to the {@code SELECT * FROM t} it is short for: it
     * writes no wildcard token, so the executed statement would keep
     * {@code TABLE t} and read the columns a later migration adds in place of
     * the ones analyzed. It is rejected wherever the query writes it, because
     * the {@code TABLE} keyword PostgreSQL reserves opens nothing else in a read
     * or a write.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "TABLE users",
            "table users",
            "(TABLE users)",
            "((TABLE users))",
            "TABLE ONLY users",
            "WITH a AS (TABLE users) SELECT id FROM a",
            "SELECT id FROM (TABLE users) u",
            "SELECT id FROM users UNION TABLE users",
            "SELECT id FROM users WHERE id IN (TABLE users)",
            "INSERT INTO users TABLE users",
            "UPDATE users SET name = 'x' FROM (TABLE users) u WHERE u.id = users.id",
            "DELETE FROM users WHERE id IN (TABLE users)"
        }
    )
    void shouldRejectTheTableCommand(String sql) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, anyListSchema)
        );

        assertEquals(
            "Only SELECT, INSERT, UPDATE, and DELETE statements are supported.",
            exception.getMessage()
        );
    }

    /**
     * A result alias is the one position the grammar takes a reserved keyword
     * in, written with or without {@code AS}, so an item aliased {@code table}
     * selects its column under that name and is no {@code TABLE} command. A
     * quoted {@code "table"} is no keyword at all.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id AS table FROM users",
            "SELECT id table FROM users",
            "SELECT id AS \"table\" FROM users"
        }
    )
    void shouldReadATableAliasAsTheResultColumnName(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            anyListSchema
        );

        assertEquals(
            List.of(new QueryColumn("table", ColumnType.BIGINT, false)),
            model.columns()
        );
    }

    /**
     * Parentheses around a join group written beside another source state
     * nothing of their own, so the group reads the same sources in the same
     * order as the unparenthesized spelling.
     */
    @Test
    void shouldAnalyzeAParenthesizedJoinGroupAsTheUnparenthesizedOne() {
        String written = "SELECT u.id FROM users u, (users b JOIN active_users a ON a.id = b.id)";
        String equivalent = "SELECT u.id FROM users u, users b JOIN active_users a ON a.id = b.id";

        assertEquals(
            analyzer.analyze(
                new Query("ListIds", QueryType.MANY, equivalent),
                PARSER.parse(equivalent),
                viewSchema
            )
                .columns(),
            analyzer.analyze(
                new Query("ListIds", QueryType.MANY, written),
                PARSER.parse(written),
                viewSchema
            )
                .columns()
        );
    }

    /**
     * A merged column takes the type the set operation rules resolve both
     * sides to, so a narrower left column widens to the type PostgreSQL gives
     * the merged column.
     */
    @Test
    void shouldWidenTheTypeOfAMergedJoinColumn() {
        String sql = """
            SELECT project_id
            FROM counters c
            JOIN tasks t USING (project_id)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListProjectCounters", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(new QueryColumn("project_id", ColumnType.BIGINT, false)),
            model.columns()
        );
    }

    /**
     * A merged column takes no cast of its own, so a pair of types those rules
     * resolve to none is rejected naming both types and the clause that can
     * state a cast.
     */
    @Test
    void shouldRejectMergedJoinColumnOfTypesThatResolveToNoType() {
        String sql = """
            SELECT label
            FROM counters c
            JOIN labels l USING (project_id)
            """;

        Query query = new Query("ListCounterLabels", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, mergeSchema)
        );

        assertEquals(
            "Join column project_id has types integer and text; "
                + "write the join condition with ON and a cast.",
            exception.getMessage()
        );
    }

    /**
     * A merged column's nullability comes from the nullability both sides
     * expose before the join null-extends either of them: an inner join reads
     * it as nullable only when both sides are, a full join when either side is,
     * a left join reads the left column, and a right join the right column.
     * {@code project_id} is
     * nullable on the left alone, {@code owner_id} on the right alone, and
     * {@code sprint_id} on both.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "JOIN counters c USING (project_id, owner_id, sprint_id)|false|false|true",
            "INNER JOIN counters c USING (project_id, owner_id, sprint_id)|false|false|true",
            "NATURAL JOIN counters c|false|false|true",
            "LEFT JOIN counters c USING (project_id, owner_id, sprint_id)|true|false|true",
            "NATURAL LEFT OUTER JOIN counters c|true|false|true",
            "RIGHT JOIN counters c USING (project_id, owner_id, sprint_id)|false|true|true",
            "NATURAL RIGHT JOIN counters c|false|true|true",
            "FULL JOIN counters c USING (project_id, owner_id, sprint_id)|true|true|true",
            "NATURAL FULL OUTER JOIN counters c|true|true|true"
        }
    )
    void shouldResolveMergedJoinColumnNullabilityOfEachJoinKind(
        String joinClause,
        boolean projectId,
        boolean ownerId,
        boolean sprintId
    ) {
        String sql = """
            SELECT project_id, owner_id, sprint_id
            FROM tasks t
            %s
            """.formatted(joinClause);

        QueryModel model = analyzer.analyze(
            new Query("ListTaskCounters", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, projectId),
                new QueryColumn("owner_id", ColumnType.BIGINT, ownerId),
                new QueryColumn("sprint_id", ColumnType.BIGINT, sprintId)
            ),
            model.columns()
        );
    }

    /**
     * No join null-extends the columns it merges itself, while a later
     * {@code RIGHT} or {@code FULL} join of the same group null-extends them
     * with every other source written before it.
     */
    @ParameterizedTest
    @ValueSource(strings = { "RIGHT", "FULL" })
    void shouldNullExtendMergedColumnsOfALaterOuterJoin(String joinSide) {
        String sql = """
            SELECT project_id, t.title, p.id AS project_row_id
            FROM tasks t
            JOIN counters c USING (project_id)
            %s JOIN projects p ON p.id = t.id
            """.formatted(joinSide);

        QueryModel model = analyzer.analyze(
            new Query("ListTaskProjects", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, true),
                new QueryColumn("title", ColumnType.VARCHAR, true),
                new QueryColumn("project_row_id", ColumnType.BIGINT, "FULL".equals(joinSide))
            ),
            model.columns()
        );
    }

    /**
     * An unqualified reference to a merged column reads the merged column
     * itself, in a later join condition of its group, which would be ambiguous
     * if both sources still exposed the name.
     */
    @Test
    void shouldResolveUnqualifiedMergedColumnInALaterJoinCondition() {
        String sql = """
            SELECT project_id, p.name
            FROM counters c
            JOIN tasks t USING (project_id)
            JOIN projects p ON p.id = project_id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListCounterProjects", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A {@code WHERE} placeholder compared with a merged column is typed by
     * the merged column, whose type is wider than the left source's own.
     */
    @Test
    void shouldTypeAPlaceholderFromAMergedColumn() {
        String sql = """
            SELECT title
            FROM counters c
            JOIN tasks t USING (project_id)
            WHERE project_id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListProjectTitles", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(new QueryColumn("title", ColumnType.VARCHAR, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "project_id", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /** An aggregate of a merged column reads the merged column's own type. */
    @Test
    void shouldResolveAMergedColumnInsideAnAggregate() {
        String sql = """
            SELECT MAX(project_id) AS newest_project_id
            FROM counters c
            JOIN tasks t USING (project_id)
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindNewestProject", QueryType.ONE, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(new QueryColumn("newest_project_id", ColumnType.BIGINT, true)),
            model.columns()
        );
    }

    /**
     * A qualified reference to a merged name reads its own source's column,
     * with that source's own type and the nullability its null extension
     * states, while the unqualified reference reads the merged column.
     */
    @Test
    void shouldReadQualifiedJoinColumnsThroughTheirOwnSources() {
        String sql = """
            SELECT project_id, c.project_id AS counter_project_id, t.project_id AS task_project_id
            FROM counters c
            LEFT JOIN tasks t USING (project_id)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListCounterTasks", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                new QueryColumn("counter_project_id", ColumnType.INTEGER, false),
                new QueryColumn("task_project_id", ColumnType.BIGINT, true)
            ),
            model.columns()
        );
    }

    /**
     * A merged column is one column of its level, so a reference another group
     * of that level also exposes is ambiguous, and the diagnostic names the
     * merged column by its group's joined sources.
     */
    @Test
    void shouldRejectAmbiguousReferenceBetweenAMergedColumnAndAnotherGroup() {
        String sql = """
            SELECT project_id
            FROM sprints s, counters c
            JOIN tasks t USING (project_id)
            """;

        Query query = new Query("ListProjectIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, mergeSchema)
        );

        assertEquals(
            "Ambiguous column reference 'project_id' in sources: s, c JOIN t",
            exception.getMessage()
        );
    }

    /**
     * A chained {@code USING} list merges over the group's output so far, so
     * its own merged columns stand first and the columns it does not merge
     * again keep their order after them, and a bare {@code *} lists the group
     * flat in that order.
     */
    @Test
    void shouldMergeChainedUsingLists() {
        String sql = """
            SELECT *
            FROM tasks t
            JOIN counters c USING (project_id, owner_id, sprint_id)
            JOIN projects p USING (id)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTaskCounterProjects", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                new QueryColumn("owner_id", ColumnType.BIGINT, false),
                new QueryColumn("sprint_id", ColumnType.BIGINT, true),
                new QueryColumn("title", ColumnType.VARCHAR, false),
                new QueryColumn("total", ColumnType.INTEGER, true),
                new QueryColumn("organization_id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A later join that merges a name the group already merged merges the
     * merged column itself, so the group keeps one column of that name.
     */
    @Test
    void shouldKeepOneMergedColumnWhenALaterJoinMergesItAgain() {
        String sql = """
            SELECT *
            FROM counters c
            JOIN tasks t USING (project_id, owner_id, sprint_id)
            JOIN sprints s USING (project_id)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListCounterSprints", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                new QueryColumn("owner_id", ColumnType.BIGINT, false),
                new QueryColumn("sprint_id", ColumnType.BIGINT, true),
                new QueryColumn("total", ColumnType.INTEGER, true),
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("title", ColumnType.VARCHAR, false),
                new QueryColumn("sprint_name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A {@code NATURAL JOIN} merges the names its two sides share, in the left
     * side's order, and a bare {@code *} lists them before the columns each
     * source still exposes.
     */
    @Test
    void shouldMergeTheCommonColumnsOfANaturalJoin() {
        String sql = """
            SELECT *
            FROM tasks t
            NATURAL JOIN counters c
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListNaturalTaskCounters", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(mergedTaskCounterColumns(), model.columns());
    }

    /**
     * A {@code NATURAL JOIN} of two sources that share no name merges nothing
     * and joins them as a cross join, so a bare {@code *} keeps one embedded
     * row per source.
     */
    @Test
    void shouldJoinANaturalJoinOfNoCommonColumnAsACrossJoin() {
        String sql = """
            SELECT *
            FROM labels l
            NATURAL JOIN memberships m
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListLabelMemberships", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(List.of(labelsRow("l"), membershipsRow("m")), model.columns());
    }

    /**
     * A bare {@code *} expands each join group in the order the query writes
     * it: a group that merges columns flat, and a group that merges none as
     * one embedded row per source.
     */
    @Test
    void shouldExpandAMergingGroupFlatBesideANonMergingGroup() {
        String sql = """
            SELECT *
            FROM tasks t
            NATURAL JOIN counters c, memberships m
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTaskCounterMemberships", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        List<QueryColumn> expected = new ArrayList<>(mergedTaskCounterColumns());

        expected.add(membershipsRow("m"));

        assertEquals(expected, model.columns());
    }

    /**
     * A source an {@code ON} join adds to a merging group after its latest
     * merge is one more member of that group, so a bare {@code *} lists its
     * columns flat after the group's merged columns instead of embedding its
     * row.
     */
    @Test
    void shouldExpandASourceJoinedAfterAMergingJoinFlat() {
        String sql = """
            SELECT *
            FROM tasks t
            JOIN counters c USING (project_id, owner_id, sprint_id)
            JOIN memberships m ON m.user_id = t.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTaskCounterMembers", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        List<QueryColumn> expected = new ArrayList<>(mergedTaskCounterColumns());

        expected.addAll(
            List.of(
                new QueryColumn("organization_id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("role", ColumnType.VARCHAR, true)
            )
        );

        assertEquals(expected, model.columns());
    }

    /**
     * A {@code LEFT JOIN} that adds a source to a merging group after its
     * latest merge null-extends that source alone, so a bare {@code *} lists
     * each of its columns flat and nullable, while the group's merged columns
     * keep the nullability their own joins resolved.
     */
    @Test
    void shouldExpandANullExtendedSourceJoinedAfterAMergingJoinFlat() {
        String sql = """
            SELECT *
            FROM tasks t
            JOIN counters c USING (project_id, owner_id, sprint_id)
            LEFT JOIN memberships m ON m.user_id = t.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTaskCounterMembers", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        List<QueryColumn> expected = new ArrayList<>(mergedTaskCounterColumns());

        expected.addAll(
            List.of(
                new QueryColumn("organization_id", ColumnType.BIGINT, true),
                new QueryColumn("user_id", ColumnType.BIGINT, true),
                new QueryColumn("role", ColumnType.VARCHAR, true)
            )
        );

        assertEquals(expected, model.columns());
    }

    /**
     * A {@code source.*} of a merging group's source embeds that source's own
     * complete row, the columns a join merged away included, as PostgreSQL
     * returns them.
     */
    @Test
    void shouldEmbedTheRowOfAQualifiedWildcardOfAMergingGroupSource() {
        String sql = """
            SELECT project_id, t.*
            FROM tasks t
            NATURAL JOIN counters c
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTaskRows", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                tasksRow("t")
            ),
            model.columns()
        );
    }

    /**
     * A derived source whose body writes a bare {@code *} over a merging group
     * exposes the merged columns once, so the body keeps the distinct-name
     * rule every derived source follows.
     */
    @Test
    void shouldExposeTheMergedColumnsOfADerivedSourceOverAMergingWildcard() {
        String sql = """
            SELECT d.project_id, d.total
            FROM (SELECT * FROM tasks t NATURAL JOIN counters c) d
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListDerivedTaskCounters", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.INTEGER, true)
            ),
            model.columns()
        );
    }

    /**
     * An insert's {@code SELECT *} writes one item per column the wildcard
     * expands to, so a merging group's merged columns count once and the
     * column list must name exactly those columns.
     */
    @Test
    void shouldCountTheMergedColumnsOfAnInsertSelectWildcard() {
        String sql = """
            INSERT INTO task_snapshots (project_id, owner_id, sprint_id, id, title, total)
            SELECT * FROM tasks t NATURAL JOIN counters c
            """;

        QueryModel model = analyzer.analyze(
            new Query("CreateTaskSnapshots", QueryType.EXEC, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals("task_snapshots", model.table());
        assertTrue(model.columns().isEmpty());
    }

    /**
     * The same insert whose column list names one column fewer than the
     * wildcard expands to is rejected, so the merged columns are counted once
     * rather than twice.
     */
    @Test
    void shouldRejectAnInsertSelectWildcardCountOverAMergingGroup() {
        String sql = """
            INSERT INTO task_snapshots (project_id, owner_id, sprint_id, id, title)
            SELECT * FROM tasks t NATURAL JOIN counters c
            """;

        Query query = new Query("CreateTaskSnapshots", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, mergeSchema)
        );

        assertEquals("INSERT column and value counts must match.", exception.getMessage());
    }

    /**
     * An {@code UPDATE ... FROM} clause merges its join columns as a read
     * does, so its {@code WHERE} and its {@code RETURNING} clause read the
     * merged column, while the target, which is in no join group, keeps its
     * own columns.
     */
    @Test
    void shouldReadAMergedColumnOfAnUpdateFromClause() {
        String sql = """
            UPDATE projects p
            SET name = $1
            FROM tasks t
            JOIN counters c USING (project_id)
            WHERE p.id = project_id
            RETURNING p.id, project_id
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameCountedProjects", QueryType.MANY, sql),
            PARSER.parse(sql),
            mergeSchema
        );

        assertEquals("projects", model.table());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("project_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable()),
            model.parameters()
        );
    }

    /**
     * A {@code USING} column either side of its join does not expose names no
     * column to merge, and the diagnostic names the side that lacks it. The
     * left side is the group's output before the join, so a column of the
     * joined source alone is missing from it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "missing|USING column missing does not exist in the left side of the join.",
            "total|USING column total does not exist in the left side of the join.",
            "title|USING column title does not exist in the right side of the join."
        }
    )
    void shouldRejectAUsingColumnMissingFromOneSide(String column, String message) {
        String sql = """
            SELECT t.id
            FROM tasks t
            JOIN counters c USING (%s)
            """.formatted(column);

        Query query = new Query("ListTaskIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, mergeSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A join column the left side exposes more than once names no single
     * column to merge, under a {@code USING} list and a {@code NATURAL} join
     * alike, as PostgreSQL rejects it.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "JOIN counters c USING (project_id)",
            "NATURAL JOIN counters c"
        }
    )
    void shouldRejectAJoinColumnRepeatedInTheLeftSide(String joinClause) {
        String sql = """
            SELECT t.id
            FROM tasks t
            JOIN sprints s ON s.project_id = t.project_id
            %s
            """.formatted(joinClause);

        Query query = new Query("ListTaskIds", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, mergeSchema)
        );

        assertEquals(
            "Join column project_id appears more than once in the left side of the join.",
            exception.getMessage()
        );
    }

    /**
     * The columns a bare {@code *} selects over {@code tasks NATURAL JOIN
     * counters}: the merged columns in the left side's order, then the columns
     * each source still exposes, in the order the group joins them.
     */
    private List<QueryColumn> mergedTaskCounterColumns() {
        return List.of(
            new QueryColumn("project_id", ColumnType.BIGINT, false),
            new QueryColumn("owner_id", ColumnType.BIGINT, false),
            new QueryColumn("sprint_id", ColumnType.BIGINT, true),
            new QueryColumn("id", ColumnType.BIGINT, false),
            new QueryColumn("title", ColumnType.VARCHAR, false),
            new QueryColumn("total", ColumnType.INTEGER, true)
        );
    }

    /** The embedded row of the {@code tasks} table under one exposed name. */
    private QueryColumn tasksRow(String name) {
        return QueryColumn.row(
            name,
            "tasks",
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("project_id", ColumnType.BIGINT, true),
                new QueryColumn("owner_id", ColumnType.BIGINT, false),
                new QueryColumn("sprint_id", ColumnType.BIGINT, true),
                new QueryColumn("title", ColumnType.VARCHAR, false)
            )
        );
    }

    /** The embedded row of the {@code labels} table under one exposed name. */
    private QueryColumn labelsRow(String name) {
        return QueryColumn.row(
            name,
            "labels",
            List.of(
                new QueryColumn("project_id", ColumnType.TEXT, false),
                new QueryColumn("label", ColumnType.TEXT, true)
            )
        );
    }

    /** The embedded row of the {@code memberships} table under one exposed name. */
    private QueryColumn membershipsRow(String name) {
        return QueryColumn.row(
            name,
            "memberships",
            List.of(
                new QueryColumn("organization_id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("role", ColumnType.VARCHAR, true)
            )
        );
    }

    /**
     * An inner {@code LATERAL} joined source is a derived source whose body
     * reads the sources written before it as the level enclosing it, so a
     * correlated column of its projection keeps the type and the nullability
     * that outer column states.
     */
    @Test
    void shouldAnalyzeAnInnerLateralBodyCorrelatedToAnEarlierSource() {
        String sql = """
            SELECT u.id, latest.user_name, latest.total
            FROM users u
                     JOIN LATERAL (SELECT u.name AS user_name, o.total
                                   FROM orders o
                                   WHERE o.user_id = u.id
                                   ORDER BY o.id DESC
                                   LIMIT 1) latest ON TRUE
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListLatestOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_name", ColumnType.VARCHAR, true),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /**
     * A {@code LATERAL} source written after a comma reads the earlier join
     * groups, and one joined onto its group reads those groups and the earlier
     * sources of its own group, the derived source a comma item states
     * included.
     */
    @Test
    void shouldReadAnEarlierGroupAndItsOwnGroupInsideALateralBody() {
        String sql = """
            SELECT u.id, lone.total, pair.lone_total, pair.user_name
            FROM users u,
                 LATERAL (SELECT o.total
                          FROM orders o
                          WHERE o.user_id = u.id) lone
                     JOIN LATERAL (SELECT lone.total AS lone_total,
                                          u.name     AS user_name
                                   FROM profiles p
                                   WHERE p.user_id = u.id) pair ON TRUE
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserTotals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true),
                new QueryColumn("lone_total", ColumnType.DECIMAL, true),
                new QueryColumn("user_name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A {@code RIGHT} or a {@code FULL} join reads its own joined source before
     * the sources on its left, as PostgreSQL does, so a {@code LATERAL} body
     * joined that way sees none of them and a reference to one is an unknown
     * qualifier.
     */
    @ParameterizedTest
    @ValueSource(strings = { "RIGHT", "FULL" })
    void shouldRejectALeftSideReferenceInsideARightOrFullJoinedLateralBody(String joinSide) {
        String sql = """
            SELECT u.id, pair.user_name
            FROM users u
                     %s JOIN LATERAL (SELECT u.name AS user_name
                                      FROM profiles p) pair ON TRUE
            """.formatted(joinSide);

        Query query = new Query("ListUserNames", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals("Unknown source qualifier in query: u; the sources are p", exception.getMessage());
    }

    /**
     * An uncorrelated {@code LATERAL} source joined with a {@code RIGHT} or a
     * {@code FULL} join is accepted and takes that kind's own nullability: the
     * earlier source of its group is null-extended either way, and its own
     * columns only in a {@code FULL} join.
     */
    @ParameterizedTest
    @CsvSource({ "RIGHT,false", "FULL,true" })
    void shouldAnalyzeAnUncorrelatedRightOrFullJoinedLateralSource(
        String joinSide,
        boolean joinedNullable
    ) {
        String sql = """
            SELECT u.id, pair.profile_id
            FROM users u
                     %s JOIN LATERAL (SELECT p.id AS profile_id
                                      FROM profiles p) pair ON TRUE
            """.formatted(joinSide);

        QueryModel model = analyzer.analyze(
            new Query("ListProfileIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("profile_id", ColumnType.BIGINT, joinedNullable)
            ),
            model.columns()
        );
    }

    /**
     * A {@code LATERAL} source written as the first {@code FROM} item of a
     * predicate subquery reads the levels enclosing that subquery, because its
     * own level holds no source written before it.
     */
    @Test
    void shouldAnalyzeAFirstItemLateralSourceInsideExists() {
        String sql = """
            SELECT u.id
            FROM users u
            WHERE EXISTS (SELECT latest.total
                          FROM LATERAL (SELECT o.total
                                        FROM orders o
                                        WHERE o.user_id = u.id) latest
                          WHERE latest.total = :minTotal)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderingUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "minTotal", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A {@code LATERAL} source of an {@code UPDATE ... FROM} clause reads the
     * sources of that clause written before it, and its columns are in scope of
     * the update's {@code WHERE} and {@code RETURNING} as any derived source's
     * are.
     */
    @Test
    void shouldAnalyzeALateralSourceOfAnUpdateFromClause() {
        String sql = """
            UPDATE users u
            SET name = $1
            FROM profiles p,
                 LATERAL (SELECT o.total
                          FROM orders o
                          WHERE o.user_id = p.user_id
                            AND p.nickname = $2) lone
            WHERE u.id = p.user_id
              AND lone.total = $3
            RETURNING u.id, lone.total
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameOrderingUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR),
                new QueryParameter(3, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * A {@code LATERAL} source of a {@code DELETE ... USING} clause reads the
     * sources of that clause written before it, as an update's does.
     */
    @Test
    void shouldAnalyzeALateralSourceOfADeleteUsingClause() {
        String sql = """
            DELETE FROM users u
            USING profiles p,
                  LATERAL (SELECT o.total
                           FROM orders o
                           WHERE o.user_id = p.user_id
                             AND p.nickname = $1) lone
            WHERE u.id = p.user_id
              AND lone.total = $2
            """;

        QueryModel model = analyzer.analyze(
            new Query("DeleteOrderingUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "nickname", ColumnType.VARCHAR),
                new QueryParameter(2, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A write's target is in no join group, so a {@code LATERAL} source of an
     * {@code UPDATE ... FROM} or a {@code DELETE ... USING} clause never sees
     * it, as PostgreSQL scopes it, and a reference to it is an unknown
     * qualifier.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "EXEC|UPDATE users u SET name = $1"
                + " FROM LATERAL (SELECT u.name AS n FROM profiles p) lone"
                + " WHERE lone.n = $2",
            "EXEC|DELETE FROM users u"
                + " USING LATERAL (SELECT u.name AS n FROM profiles p) lone"
                + " WHERE lone.n = $1"
        }
    )
    void shouldRejectAWriteTargetReferenceInsideALateralSource(QueryType type, String sql) {
        Query query = new Query("TouchUsers", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals("Unknown source qualifier in query: u; the sources are p", exception.getMessage());
    }

    /**
     * A placeholder of a {@code LATERAL} body is typed and named from the
     * column it compares, an outer level's column included, exactly as a
     * predicate subquery's placeholder is.
     */
    @Test
    void shouldTypeALateralBodyPlaceholderFromAnOuterColumn() {
        String sql = """
            SELECT u.id, lone.total
            FROM users u
                     JOIN LATERAL (SELECT o.total
                                   FROM orders o
                                   WHERE o.user_id = u.id
                                     AND u.name = :owner) lone ON TRUE
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOwnerTotals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "owner", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * Every occurrence binds in the textual order of the query across an outer
     * join condition, the body of a {@code LATERAL} source, the condition of
     * its own join, and the outer {@code WHERE}, whatever order the analysis
     * resolves them in.
     */
    @Test
    void shouldBindLateralBodyParametersInTextualOrder() {
        String sql = """
            SELECT u.id, lone.total
            FROM users u
                     JOIN profiles p ON p.user_id = u.id AND p.nickname = $2
                     JOIN LATERAL (SELECT o.total
                                   FROM orders o
                                   WHERE o.user_id = u.id
                                     AND o.total = $3) lone ON lone.total > $4
            WHERE u.name = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderedTotals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR),
                new QueryParameter(3, "total", ColumnType.DECIMAL),
                new QueryParameter(4, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 3, 4, 1), model.bindingParameterIndexes());
    }

    /**
     * A {@code LEFT JOIN LATERAL} reads its own body as a row that may be
     * absent, so every column the body exposes is nullable, the correlated
     * ones included.
     */
    @Test
    void shouldReadColumnsOfALeftJoinedLateralBodyAsNullable() {
        String sql = """
            SELECT u.id, lone.profile_id, lone.user_name
            FROM users u
                     LEFT JOIN LATERAL (SELECT p.id AS profile_id, u.name AS user_name
                                        FROM profiles p
                                        WHERE p.user_id = u.id) lone ON TRUE
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("profile_id", ColumnType.BIGINT, true),
                new QueryColumn("user_name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * The level a {@code LATERAL} body reads is the sources as they stand where
     * the source is written, so an outer column read from a source an earlier
     * {@code RIGHT} join null-extended is nullable, while one read from a
     * source that join leaves alone is not.
     */
    @Test
    void shouldReadANullExtendedOuterColumnOfALateralBodyAsNullable() {
        String sql = """
            SELECT lone.user_id, lone.profile_id
            FROM users u
                     RIGHT JOIN profiles p ON p.user_id = u.id
                     JOIN LATERAL (SELECT u.id AS user_id, p.id AS profile_id
                                   FROM orders o) lone ON TRUE
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfileIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, true),
                new QueryColumn("profile_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A set operation is the body of a {@code LATERAL} source as it is of any
     * derived source, and every branch reads the level enclosing the source, so
     * each of them may type a placeholder from an outer column.
     */
    @Test
    void shouldAnalyzeACorrelatedSetOperationLateralBody() {
        String sql = """
            SELECT u.id, lone.total
            FROM users u
                     JOIN LATERAL (SELECT o.total
                                   FROM orders o
                                   WHERE o.user_id = u.id
                                     AND u.name = :owner
                                   UNION ALL
                                   SELECT q.total
                                   FROM orders q
                                   WHERE q.id = u.id
                                     AND u.name = :owner) lone ON TRUE
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOwnerTotals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "owner", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    @Test
    void shouldRetainOneParameterForRepeatedIndex() {
        String sql = """
            SELECT *
            FROM users
            WHERE name = $2
              AND (id = $1 OR id = $1)
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1, 1), model.bindingParameterIndexes());

        assertEquals(
            """
                SELECT "users"."id", "users"."name", "users"."active"
                FROM users
                WHERE name = ?
                  AND (id = ? OR id = ?)
                """,
            model.executableSql()
        );
    }

    @Test
    void shouldRetainFirstOccurrenceOfRepeatedIndexWithSameJavaType() {
        Schema textSchema = new Schema(
            List.of(
                new Table(
                    "users",
                    List.of(
                        new Column("name", ColumnType.VARCHAR, true),
                        new Column("note", ColumnType.TEXT, true)
                    ),
                    List.of()
                )
            )
        );

        String sql = "SELECT name FROM users WHERE name = $1 AND note = $1";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            textSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    @Test
    void shouldRejectRepeatedIndexWithConflictingType() {
        String sql = "UPDATE users SET name = $1 WHERE id = $1";

        Query query = new Query("UpdateUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder $1 has conflicting types: String from 'name' and Long from 'id'"
                + "; write the same cast at every use, such as $1::<type>,"
                + " or use two placeholders",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectGappedParameterIndexes() {
        String sql = "SELECT * FROM users WHERE id = $1 AND name = $3";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder indexes must start at $1 without gaps, but were [1, 3]",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectZeroParameterIndex() {
        String sql = "SELECT * FROM users WHERE id = $0";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder indexes must start at $1 without gaps, but were [0]",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectPlaceholderInUnsupportedLocation() {
        String sql = "SELECT * FROM users WHERE id = $1 LIMIT $2 + 1";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Cannot infer the type of $2 in $2 + 1;"
                + " state it with a cast, such as $2::<type>",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectAnonymousParameter() {
        String sql = "SELECT * FROM users WHERE id = ?";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Anonymous '?' parameters are not supported; use an indexed placeholder such as $1",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectAnonymousParameterInUnsupportedLocation() {
        String sql = "SELECT id, name FROM users WHERE NOT (id = ?) AND name = $1";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Anonymous '?' parameters are not supported; use an indexed placeholder such as $1",
            exception.getMessage()
        );
    }

    /**
     * The JSONB key-existence operators reach the database doubled, which is
     * the escape the JDBC driver reads as the operator, and the placeholders
     * written after one bind at their own positions.
     */
    @Test
    void shouldWriteJsonKeyExistenceOperatorsDoubled() {
        assertEquals(
            "SELECT id FROM users WHERE metadata ?? 'vip'",
            analyzeUntyped("SELECT id FROM users WHERE metadata ? 'vip'").executableSql()
        );

        assertEquals(
            "SELECT id FROM users WHERE metadata ??| array['a','b']",
            analyzeUntyped("SELECT id FROM users WHERE metadata ?| array['a','b']")
                .executableSql()
        );

        QueryModel model = analyzeUntyped(
            "SELECT id FROM users WHERE metadata ?& array['a'] AND id = :id"
        );

        assertEquals(
            "SELECT id FROM users WHERE metadata ??& array['a'] AND id = ?",
            model.executableSql()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /**
     * PostgreSQL fixes the key type of each operator, so an uncast placeholder
     * written as the right operand binds {@code text} for {@code ?} and a
     * {@code text[]} list for {@code ?|} and {@code ?&}, keeping its own name
     * when it is named.
     */
    @Test
    void shouldResolveJsonKeyExistenceParameterFromTheOperator() {
        QueryModel key = analyzeUntyped("SELECT id FROM users WHERE metadata ? :key");

        assertEquals(
            List.of(new QueryParameter(1, "key", ColumnType.TEXT)),
            key.parameters()
        );

        assertEquals("SELECT id FROM users WHERE metadata ?? ?", key.executableSql());

        assertEquals(
            List.of(new QueryParameter(1, "param1", ColumnType.TEXT, null, true)),
            analyzeUntyped("SELECT id FROM users WHERE metadata ?| $1").parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "keys", ColumnType.TEXT, null, true)),
            analyzeUntyped("SELECT id FROM users WHERE metadata ?& :keys").parameters()
        );
    }

    /** An operand of the operator names a column of the query's sources. */
    @Test
    void shouldRejectUnknownColumnInJsonKeyExistencePredicate() {
        String sql = "SELECT id FROM users WHERE missing ? 'a'";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        );

        assertEquals(
            "Column not found in sources users: missing",
            exception.getMessage()
        );
    }

    /**
     * The {@code ?} of the JSON path operator is no anonymous placeholder, so
     * the rejection names the operator and the call to write instead.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE metadata @? '$.name'",
            "SELECT id FROM users WHERE NOT (metadata @? :path::jsonpath) AND id = :id",
            "SELECT id FROM users WHERE id IN (SELECT id FROM users WHERE metadata @? '$.name')"
        }
    )
    void shouldRejectTheJsonPathOperatorAsAnOperator(String sql) {
        assertEquals(
            "The operator @? is not supported; call jsonb_path_exists instead,"
                + " such as jsonb_path_exists(data, '$.name')",
            jsonOperatorRejection(sql)
        );
    }

    /** An anonymous placeholder beside the JSON path operator is still reported. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE metadata @? ?",
            "SELECT id FROM users WHERE metadata @? '$.name' AND id = ?",
            "SELECT id FROM users WHERE id = @?"
        }
    )
    void shouldRejectAnonymousParameterBesideTheJsonPathOperator(String sql) {
        assertEquals(
            "Anonymous '?' parameters are not supported; use an indexed placeholder such as $1",
            jsonOperatorRejection(sql)
        );
    }

    /** The rejection of one query over the table with a JSONB column. */
    private String jsonOperatorRejection(String sql) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        return assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        )
            .getMessage();
    }

    /**
     * Two uses of one placeholder may have different database types that one
     * Java type holds. The executable SQL writes the type of a use that does not
     * read the value as the first use binds it, and nothing else, so a query
     * whose uses read it keeps its SQL.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id FROM items WHERE note = :v OR document = :v"
                + "|SELECT id FROM items WHERE note = ? OR document = ?::jsonb|TEXT, JSONB",
            "SELECT id FROM items WHERE document = :v OR note = :v"
                + "|SELECT id FROM items WHERE document = ? OR note = ?|JSONB, TEXT",
            "SELECT id FROM items WHERE name = :v OR payload = :v OR document = :v"
                + "|SELECT id FROM items WHERE name = ? OR payload = ?::json OR document = ?::jsonb"
                + "|VARCHAR, JSON, JSONB",
            "SELECT id FROM items WHERE :v::text = '' OR document = :v::jsonb"
                + "|SELECT id FROM items WHERE ?::text = '' OR document = ?::jsonb|TEXT, JSONB",
            "SELECT id FROM items WHERE note = :v OR handle = :v OR name = :v"
                + "|SELECT id FROM items WHERE note = ? OR handle = ? OR name = ?|TEXT, CITEXT, VARCHAR"
        }
    )
    void shouldWriteTheTypeOfAUseThatDoesNotReadTheBoundText(String sql, String executableSql, String types) {
        QueryModel model = expressionModel(sql);

        assertEquals(executableSql, model.executableSql());
        assertEquals(1, model.parameters().size());
        assertEquals(
            List.of(types.split(", ")),
            model.positionParameters().stream().map(parameter -> parameter.type().name()).toList()
        );
    }

    /** The advice for a column of the row before a write delimits a name that needs it. */
    @Test
    void shouldDelimitTheNamesOfTheRowBeforeAWrite() {
        Schema delimited = new Schema(
            List.of(
                new Table(
                    "users",
                    List.of(
                        new Column("id", ColumnType.BIGINT, false),
                        new Column("userName", ColumnType.TEXT, false)
                    ),
                    List.of()
                )
            )
        );
        String sql = "UPDATE users SET \"userName\" = $1 WHERE id = $2 RETURNING old.\"userName\"";

        assertEquals(
            "RETURNING old.\"userName\" needs a cast and an alias,"
                + " such as (old.\"userName\")::<type> AS \"old_userName\"",
            assertThrows(
                UnsupportedOperationException.class,
                () -> analyzer.analyze(new Query("Rename", QueryType.MANY, sql), PARSER.parse(sql), delimited)
            ).getMessage()
        );
    }

    /** The cast that the rejection of two conflicting types names resolves them. */
    @Test
    void shouldAcceptOneCastAtEveryUseOfAConflictingPlaceholder() {
        String sql = "SELECT id FROM users WHERE :id::integer IS NULL OR id = :id::integer";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(ColumnType.INTEGER),
            model.parameters().stream().map(QueryParameter::type).toList()
        );
    }

    /**
     * A real anonymous placeholder written beside the operator is still
     * rejected, on either side of it.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE metadata ? ?",
            "SELECT id FROM users WHERE ? ? 'a'"
        }
    )
    void shouldRejectAnonymousParameterBesideJsonKeyExistenceOperator(String sql) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        );

        assertEquals(
            "Anonymous '?' parameters are not supported; use an indexed placeholder such as $1",
            exception.getMessage()
        );
    }

    /**
     * A placeholder written as an operand of {@code IS [NOT] DISTINCT FROM} or
     * of one of the regular-expression matches {@code ~}, {@code ~*},
     * {@code !~}, and {@code !~*} takes the type of the direct column written
     * as the other operand, in either order, as a comparison's operand does, so
     * it needs no cast. A named placeholder keeps its own name. Both operands
     * of {@code IS [NOT] DISTINCT FROM} are tested for null, so a placeholder
     * typed there is nullable, while a match only reads its pattern.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "n IS DISTINCT FROM :n|n|INTEGER|true",
            ":n IS DISTINCT FROM n|n|INTEGER|true",
            "n IS NOT DISTINCT FROM :n|n|INTEGER|true",
            ":n IS NOT DISTINCT FROM n|n|INTEGER|true",
            "name ~ :pattern|pattern|TEXT|false",
            ":pattern ~ name|pattern|TEXT|false",
            "name ~* :pattern|pattern|TEXT|false",
            ":pattern ~* name|pattern|TEXT|false",
            "name !~ :pattern|pattern|TEXT|false",
            ":pattern !~ name|pattern|TEXT|false",
            "name !~* :pattern|pattern|TEXT|false",
            ":pattern !~* name|pattern|TEXT|false"
        }
    )
    void shouldTypeADistinctOrMatchParameterFromTheComparedColumn(
        String predicate,
        String name,
        ColumnType type,
        boolean nullable
    ) {
        assertEquals(
            List.of(new QueryParameter(1, name, type, null, false, false, nullable)),
            analyzeOperators("SELECT id FROM probes WHERE " + predicate).parameters()
        );
    }

    /**
     * An indexed placeholder of either operator is named after the column that
     * types it, as an indexed comparison operand is, and a cast one keeps that
     * name while stating its own type.
     */
    @Test
    void shouldNameAnIndexedDistinctOrMatchParameterAfterTheColumn() {
        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.INTEGER, null, false, false, true)),
            analyzeOperators("SELECT id FROM probes WHERE n IS DISTINCT FROM $1").parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.TEXT)),
            analyzeOperators("SELECT id FROM probes WHERE name !~* $1").parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            analyzeOperators("SELECT id FROM probes WHERE name ~ $1::varchar").parameters()
        );
    }

    /**
     * The operands of either operator read a column of the query's sources and
     * a predicate subquery of the level inside the one the operator stands in,
     * as a comparison's operands do.
     */
    @Test
    void shouldResolveDistinctAndMatchOperandsAsAComparisonDoes() {
        String sql = "SELECT id FROM probes WHERE missing ~ :pattern";

        Query query = new Query("ListProbes", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, operatorSchema)
        );

        assertEquals("Column not found in sources probes: missing", exception.getMessage());

        assertEquals(
            List.of(new QueryParameter(1, "n", ColumnType.INTEGER)),
            analyzeOperators(
                "SELECT id FROM probes"
                    + " WHERE name IS DISTINCT FROM (SELECT name FROM probes WHERE n = :n)"
            )
                .parameters()
        );
    }

    /**
     * {@code ->>} and {@code #>>} always return {@code text}, so an uncast
     * placeholder compared with one, on either side, binds {@code text} without
     * a cast, named after itself when it is named and {@code param<N>}
     * otherwise. The last step of a chained path decides, so a path that ends
     * in {@code ->>} types its placeholder whatever its earlier steps are.
     */
    @Test
    void shouldTypeAPlaceholderComparedWithAJsonTextResultAsText() {
        QueryModel key = analyzeUntyped("SELECT id FROM users WHERE metadata ->> 'k' = :v");

        assertEquals(List.of(new QueryParameter(1, "v", ColumnType.TEXT)), key.parameters());

        assertEquals("SELECT id FROM users WHERE metadata ->> 'k' = ?", key.executableSql());

        assertEquals(
            List.of(new QueryParameter(1, "param1", ColumnType.TEXT)),
            analyzeUntyped("SELECT id FROM users WHERE $1 = metadata #>> '{a,b}'").parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "v", ColumnType.TEXT, null, false, false, true)),
            analyzeUntyped(
                "SELECT id FROM users WHERE metadata -> 'a' ->> 'b' IS DISTINCT FROM :v"
            )
                .parameters()
        );

        assertEquals(
            List.of(new QueryParameter(1, "v", ColumnType.TEXT)),
            analyzeUntyped("SELECT id FROM users WHERE metadata ->> 'k' ~ :v").parameters()
        );
    }

    /**
     * Only the two text operators type such a placeholder: a path that ends in
     * {@code ->} or {@code #>} returns {@code jsonb}, which sqlcj infers no
     * parameter type from, so the placeholder keeps needing a cast.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE metadata -> 'k' = :v",
            "SELECT id FROM users WHERE metadata #> '{a,b}' = :v",
            "SELECT id FROM users WHERE metadata ->> 'a' -> 'b' = :v"
        }
    )
    void shouldRejectAPlaceholderComparedWithAJsonResult(String sql) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        );

        assertTrue(
            exception.getMessage().endsWith("state it with a cast, such as :v::<type>"),
            exception.getMessage()
        );
    }

    /**
     * A cast placeholder compared with a text path states its own type, as a
     * cast placeholder does anywhere else, and is named after itself.
     */
    @Test
    void shouldKeepACastPlaceholderComparedWithAJsonTextResult() {
        assertEquals(
            List.of(new QueryParameter(1, "param1", ColumnType.INTEGER)),
            analyzeUntyped("SELECT id FROM users WHERE metadata ->> 'k' = $1::int").parameters()
        );
    }

    /** One analyzed read of the schema whose columns the five operators type. */
    private QueryModel analyzeOperators(String sql) {
        return analyzer.analyze(
            new Query("ListProbes", QueryType.MANY, sql),
            PARSER.parse(sql),
            operatorSchema
        );
    }

    /** One analyzed read of the schema whose {@code metadata} is {@code JSONB}. */
    private QueryModel analyzeUntyped(String sql) {
        return analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            untypedSchema
        );
    }

    /** The rejection one read of that same schema reports. */
    private String untypedRejection(String sql) {
        return assertThrows(
            UnsupportedOperationException.class,
            () -> analyzeUntyped(sql)
        )
            .getMessage();
    }

    @Test
    void shouldResolveNamedParameter() {
        String sql = "SELECT * FROM users WHERE id = :userId";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "userId", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT \"users\".\"id\", \"users\".\"name\", \"users\".\"active\" FROM users WHERE id = ?",
            model.executableSql()
        );
    }

    /**
     * Each distinct name is one parameter numbered by its first textual
     * occurrence, while every occurrence binds at its own textual position.
     */
    @Test
    void shouldNumberNamedParametersByFirstOccurrence() {
        String sql = """
            SELECT id FROM users
            WHERE (name = :term OR bio = :term)
              AND id > :minId
            ORDER BY id OFFSET :skip LIMIT :pageSize""";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            predicateSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "term", ColumnType.VARCHAR),
                new QueryParameter(2, "minId", ColumnType.BIGINT),
                rowCount(3, "skip"),
                rowCount(4, "pageSize")
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 1, 2, 3, 4), model.bindingParameterIndexes());
    }

    /**
     * An update names its parameters after its placeholders, and keeps binding
     * its assignments before its predicate.
     */
    @Test
    void shouldResolveNamedParametersOfUpdate() {
        String sql = "UPDATE users SET name = :newName WHERE id = :id";

        QueryModel model = analyzer.analyze(
            new Query("UpdateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "newName", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "UPDATE users SET name = ? WHERE id = ?",
            model.executableSql()
        );
    }

    @Test
    void shouldResolveNamedParametersOfInsert() {
        String sql = "INSERT INTO users (id, name) VALUES (:id, :name)";

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(
            "INSERT INTO users (id, name) VALUES (?, ?)",
            model.executableSql()
        );
    }

    @Test
    void shouldResolveNamedParametersInInList() {
        String sql = "SELECT id FROM users WHERE id IN (:first, :second)";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "first", ColumnType.BIGINT),
                new QueryParameter(2, "second", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(
            "SELECT id FROM users WHERE id IN (?, ?)",
            model.executableSql()
        );
    }

    @Test
    void shouldResolveNamedLikePatternParameter() {
        String sql = "SELECT id FROM users WHERE name LIKE :pattern";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "pattern", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(
            "SELECT id FROM users WHERE name LIKE ?",
            model.executableSql()
        );
    }

    /**
     * One parameter of several clauses counts rows when any of them is a
     * {@code LIMIT} or an {@code OFFSET}, whichever clause types it first.
     */
    @Test
    void shouldKeepTheRowCountOfAParameterAnotherClauseAlsoBinds() {
        for (
            String sql : List.of(
                "SELECT active FROM users WHERE visits = $1 LIMIT $1",
                "SELECT active FROM users WHERE visits = $1 OFFSET $1"
            )
        ) {
            assertEquals(List.of(rowCount(1, "visits")), analyzeAggregates(sql).parameters());
        }

        assertEquals(
            List.of(
                new QueryParameter(1, "n", ColumnType.INTEGER, null, false, false, true).asRowCount()
            ),
            analyzeAggregates(
                "SELECT active FROM users WHERE (:n::int IS NULL OR visits = :n) LIMIT :n"
            ).parameters()
        );
    }

    /**
     * A placeholder name is the word written after the colon, whatever the SQL
     * parser makes of that word elsewhere, so a name spelled like a keyword is
     * a parameter of its own.
     */
    @Test
    void shouldResolveNamedParametersSpelledLikeKeywords() {
        String sql = "SELECT id FROM users WHERE id = :limit AND name = :user ORDER BY id LIMIT :year";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "limit", ColumnType.BIGINT),
                new QueryParameter(2, "user", ColumnType.VARCHAR),
                rowCount(3, "year")
            ),
            model.parameters()
        );

        assertEquals(
            "SELECT id FROM users WHERE id = ? AND name = ? ORDER BY id LIMIT ?",
            model.executableSql()
        );
    }

    /**
     * A {@code :<group>.<field>} placeholder is one parameter named after its
     * field and carrying its group, typed and null-marked exactly as the plain
     * placeholder of the same use is, and a repeated one is one parameter, a
     * cast occurrence included.
     */
    @Test
    void shouldResolveParameterGroupPlaceholders() {
        String sql = """
            SELECT id
            FROM users
            WHERE (:criteria.name::text IS NULL OR name = :criteria.name)
              AND id = :criteria.id
            LIMIT :page.size""";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.TEXT, null, false, false, true, "criteria"),
                new QueryParameter(2, "id", ColumnType.BIGINT, null, false, false, false, "criteria"),
                new QueryParameter(3, "size", ColumnType.INTEGER, null, false, false, false, "page").asRowCount()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 1, 2, 3), model.bindingParameterIndexes());

        assertEquals(
            """
                SELECT id
                FROM users
                WHERE (?::text IS NULL OR name = ?)
                  AND id = ?
                LIMIT ?""",
            model.executableSql()
        );
    }

    /**
     * A group field and a plain placeholder of the same name are two
     * parameters, because a group placeholder names the group and the field
     * together.
     */
    @Test
    void shouldResolveAGroupFieldAndAPlainNameAsDistinctParameters() {
        String sql = "SELECT id FROM users WHERE name = :criteria.name AND name = :name";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(
                    1,
                    "name",
                    ColumnType.VARCHAR,
                    null,
                    false,
                    false,
                    false,
                    "criteria"
                ),
                new QueryParameter(2, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );
    }

    /**
     * A {@code :batchexec} query already takes one generated record per row, so
     * a group placeholder in it is rejected naming the plain placeholder to
     * write instead.
     */
    @Test
    void shouldRejectAParameterGroupInABatchQuery() {
        String sql = "UPDATE users SET name = :name WHERE id = :page.size";

        Query query = new Query("UpdateUsers", QueryType.BATCH_EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "A :batchexec query cannot use the parameter group placeholder :page.size, because a "
                + "batch already takes one record per row; write a plain named placeholder, "
                + "such as :size",
            exception.getMessage()
        );
    }

    /** A plain named placeholder of a {@code :batchexec} query is accepted. */
    @Test
    void shouldAcceptPlainNamedPlaceholdersInABatchQuery() {
        String sql = "UPDATE users SET name = :name WHERE id = :id";

        QueryModel model = analyzer.analyze(
            new Query("UpdateUsers", QueryType.BATCH_EXEC, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR, null, false, false, true),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    /**
     * A query with the {@code params} option passes its parameters as one
     * record, so a group placeholder in it is rejected naming the plain
     * placeholder to write instead.
     */
    @Test
    void shouldRejectAParameterGroupInAQueryWithTheParameterRecordOption() {
        String sql = "SELECT * FROM users WHERE name = :name LIMIT :page.size";

        Query query = parameterRecordQuery("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "A query with the option 'params' cannot use the parameter group placeholder "
                + ":page.size, because its parameters are already one record; write a plain "
                + "named placeholder, such as :size",
            exception.getMessage()
        );
    }

    /** The option is rejected on a query that binds no parameter. */
    @Test
    void shouldRejectTheParameterRecordOptionOnAQueryWithoutParameters() {
        String sql = "SELECT * FROM users";

        Query query = parameterRecordQuery("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "The query option 'params' has no effect on a query that binds no parameter; "
                + "remove it",
            exception.getMessage()
        );
    }

    /**
     * The analyzed model of a query with the option carries the option, beside
     * the parameters it analyzes exactly as it analyzes them without it.
     */
    @Test
    void shouldCarryTheParameterRecordOptionOfTheQuery() {
        String sql = "UPDATE users SET name = :name WHERE id = :id";

        QueryModel model = analyzer.analyze(
            parameterRecordQuery("UpdateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            schema
        );

        assertTrue(model.parameterRecord());
        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR, null, false, false, true),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertFalse(
            analyzer
                .analyze(new Query("UpdateUser", QueryType.EXEC, sql), PARSER.parse(sql), schema)
                .parameterRecord()
        );
    }

    /** One query whose header carries the {@code params} option. */
    private Query parameterRecordQuery(String name, QueryType type, String sql) {
        return new Query(name, type, sql, 0, List.of(), sql, true);
    }

    @Test
    void shouldRejectMixedPlaceholderForms() {
        String sql = "SELECT * FROM users WHERE id IN ($1, :other)";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Indexed '$N' and named ':name' placeholders must not be mixed in one query",
            exception.getMessage()
        );
    }

    /**
     * A qualified, quoted, or {@code &name} placeholder is rejected wherever it
     * appears, including a clause this analyzer does not traverse and the
     * operand of a cast, because the executable SQL would otherwise keep it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "SELECT * FROM users WHERE id = :a.b.c|:a.b.c",
            "SELECT * FROM users WHERE id = : a . b|:a.b",
            "SELECT * FROM users WHERE id = :\"a\".b|:\"a\".b",
            "SELECT * FROM users WHERE id = :\"x\"|:\"x\"",
            "SELECT * FROM users WHERE id = &x|&x",
            "SELECT id FROM users WHERE id = :id ORDER BY :\"x\"|:\"x\"",
            "SELECT id FROM users WHERE id = :id ORDER BY &x|&x",
            "SELECT id FROM users WHERE id = abs(:\"x\")|:\"x\"",
            "SELECT id FROM users WHERE id = abs(&x)|&x",
            "SELECT id FROM users WHERE id = abs(:a.b.c)|:a.b.c",
            "SELECT id FROM users WHERE id = :\"x\"::bigint|:\"x\"",
            "SELECT id FROM users WHERE id = &x::bigint|&x",
            "SELECT id FROM users WHERE id = :a.b.c::bigint|:a.b.c",
            "SELECT id FROM users WHERE id = :\"x\"::int::bigint|:\"x\"",
            "SELECT id FROM users WHERE id = :id ORDER BY &x::int|&x"
        }
    )
    void shouldRejectUnsupportedNamedPlaceholderForm(String sql, String placeholder) {
        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Named placeholder '%s' is not supported; write an unquoted name of letters, digits, "
                .formatted(placeholder)
                + "and underscores directly after ':', such as :userId",
            exception.getMessage()
        );
    }

    /**
     * A named placeholder in a location this analyzer does not visit is
     * rejected as an untyped placeholder, which writes the placeholder and the
     * expression it stands in as the query does.
     */
    @Test
    void shouldRejectNamedPlaceholderInUnanalyzedLocation() {
        String sql = "SELECT id FROM users WHERE lower(name) = :name";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Cannot infer the type of :name in lower(name) = :name;"
                + " state it with a cast, such as :name::<type>",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectNamedPlaceholderWithConflictingTypes() {
        String sql = "SELECT id FROM users WHERE id = :value AND name = :value";

        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder :value has conflicting types: Long and String"
                + "; write the same cast at every use, such as :value::<type>,"
                + " or use two placeholders",
            exception.getMessage()
        );
    }

    /**
     * A cast types the placeholder it casts wherever that placeholder appears
     * inside an analyzed clause, so the optional filter idiom is one parameter
     * of the cast's type: the occurrence under the cast and the compared
     * occurrence are one named placeholder.
     */
    @Test
    void shouldResolveNamedCastParameterOfOptionalFilter() {
        String sql = "SELECT id FROM users WHERE (:name::text IS NULL OR name = :name)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.TEXT).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE (?::text IS NULL OR name = ?)",
            model.executableSql()
        );
    }

    /**
     * An occurrence a cast types types the other occurrences of its parameter,
     * so a computed search pattern needs no cast of its own, and the executable
     * SQL states the parameter's type at that occurrence.
     */
    @Test
    void shouldTypeTheUncastOccurrenceOfAComputedSearchPattern() {
        String sql = "SELECT id FROM users"
            + " WHERE (:q::text IS NULL OR name ILIKE '%' || :q || '%')";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "q", ColumnType.TEXT).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users"
                + " WHERE (?::text IS NULL OR name ILIKE '%' || ?::text || '%')",
            model.executableSql()
        );
    }

    /**
     * A parameter is nullable exactly where the query gives a {@code null}
     * bound at it a meaning: an occurrence the query tests for null, and a
     * value written into a nullable column. Every other position is non-null.
     */
    @Test
    void shouldMakeANullTestedParameterNullable() {
        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE (:name::text IS NULL OR name = :name)", schema)
        );

        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE :name::text IS NOT NULL", schema)
        );

        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE :name::text ISNULL", schema)
        );

        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE :name::text NOTNULL", schema)
        );

        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE name IS NOT DISTINCT FROM :name::text", schema)
        );

        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE :name::text IS DISTINCT FROM name", schema)
        );

        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE COALESCE(:name::text, name) = name", schema)
        );

        assertEquals(
            List.of(true),
            nullness("SELECT id FROM users WHERE NULLIF(:name::text, name) IS NULL", schema)
        );
    }

    /**
     * An occurrence inside another expression is not the tested value, so a
     * computed null test leaves its parameter non-null, and so does every
     * clause that only reads the value: a comparison, {@code IN},
     * {@code BETWEEN}, {@code LIKE}, {@code = ANY}, a {@code CASE} comparison,
     * and the pagination clauses.
     */
    @Test
    void shouldKeepAParameterThatIsOnlyReadNonNull() {
        assertEquals(
            List.of(false),
            nullness("SELECT id FROM users WHERE lower(:name::text) IS NULL", schema)
        );

        assertEquals(List.of(false), nullness("SELECT id FROM users WHERE name = :name", schema));
        assertEquals(List.of(false), nullness("SELECT id FROM users WHERE name <> :name", schema));
        assertEquals(List.of(false), nullness("SELECT id FROM users WHERE id < :id", schema));
        assertEquals(List.of(false), nullness("SELECT id FROM users WHERE id IN (:id)", schema));
        assertEquals(
            List.of(false),
            nullness("SELECT id FROM users WHERE name LIKE :name", schema)
        );
        assertEquals(
            List.of(false, false),
            nullness("SELECT id FROM users WHERE id BETWEEN :first AND :last", schema)
        );
        assertEquals(
            List.of(false),
            nullness("SELECT id FROM users WHERE id = ANY(:ids)", anyListSchema)
        );
        assertEquals(
            List.of(false),
            nullness(
                "SELECT id FROM users ORDER BY CASE WHEN :sort::text = 'name' THEN name END, id",
                schema
            )
        );
        assertEquals(
            List.of(false, false),
            nullness("SELECT id FROM users LIMIT :pageSize OFFSET :skip", schema)
        );
    }

    /**
     * A value written into a nullable column stores SQL {@code NULL} for a
     * {@code null} argument, so it is nullable in {@code INSERT ... VALUES}, in
     * {@code UPDATE ... SET}, and in {@code ON CONFLICT DO UPDATE SET}, while a
     * {@code NOT NULL} target keeps its parameter non-null.
     */
    @Test
    void shouldMakeAValueOfANullableTargetColumnNullable() {
        assertEquals(
            List.of(false, true),
            nullness("INSERT INTO users (id, name) VALUES ($1, $2)", writeSchema)
        );

        assertEquals(
            List.of(false, true),
            nullness("UPDATE users SET name = $2 WHERE id = $1", writeSchema)
        );

        assertEquals(
            List.of(false, true),
            nullness(
                "INSERT INTO users (id, version) VALUES ($1, 1)"
                    + " ON CONFLICT (id) DO UPDATE SET name = $2",
                writeSchema
            )
        );

        assertEquals(
            List.of(false, true),
            nullness("INSERT INTO users (version, name) VALUES ($1, $2)", writeSchema)
        );

        assertEquals(
            List.of(true),
            nullness("UPDATE users SET name = $1::text WHERE version = 1", writeSchema)
        );
    }

    /**
     * An item of an insert's {@code SELECT} is non-null whatever its target
     * column, and so is a placeholder a subscripted target writes into one
     * element of its array column.
     */
    @Test
    void shouldKeepAnInsertSelectItemNonNull() {
        assertEquals(
            List.of(false),
            nullness(
                "INSERT INTO memberships (project_id, user_id, role)"
                    + " SELECT invitations.project_id, invitations.user_id, $1::text"
                    + " FROM invitations",
                insertSourceSchema
            )
        );
    }

    /**
     * One parameter is nullable when any of its occurrences is, wherever its
     * name and its type come from, so the guard of a criteria query is
     * nullable at the occurrence a comparison types as well.
     */
    @Test
    void shouldMakeARepeatedParameterNullableWhenAnyOccurrenceIs() {
        String sql = "UPDATE users SET bio = :bio WHERE (:bio IS NULL OR nickname = :bio)";

        QueryModel model = analyzer.analyze(
            new Query("ClearBio", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "bio", ColumnType.TEXT).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1, 1), model.bindingParameterIndexes());

        String nonNull = "UPDATE users SET version = :version WHERE version = :version";

        assertEquals(
            List.of(new QueryParameter(1, "version", ColumnType.INTEGER)),
            analyzer.analyze(
                new Query("TouchUser", QueryType.EXEC, nonNull),
                PARSER.parse(nonNull),
                writeSchema
            )
                .parameters()
        );
    }

    /** Whether each logical parameter of one query is nullable, in logical order. */
    private List<Boolean> nullness(String sql, Schema analyzedSchema) {
        QueryType type = sql.startsWith("SELECT")
            ? QueryType.MANY
            : QueryType.EXEC;

        return analyzer.analyze(
            new Query("Analyzed", type, sql),
            PARSER.parse(sql),
            analyzedSchema
        )
            .parameters()
            .stream()
            .map(QueryParameter::nullable)
            .toList();
    }

    /**
     * An uncast {@code IS NULL} test takes the type of the compared occurrence
     * written after it, which is the optional filter written without a cast.
     */
    @Test
    void shouldTypeAnUncastNullTestFromTheOccurrenceAfterIt() {
        String sql = "SELECT id FROM users WHERE (:name IS NULL OR name = :name)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE (?::varchar IS NULL OR name = ?)",
            model.executableSql()
        );
    }

    /**
     * The typing occurrence may stand before the occurrence it types, so the
     * same filter written the other way round is one parameter as well.
     */
    @Test
    void shouldTypeAnUncastNullTestFromTheOccurrenceBeforeIt() {
        String sql = "SELECT id FROM users WHERE (name = :name OR :name IS NULL)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE (name = ? OR ?::varchar IS NULL)",
            model.executableSql()
        );
    }

    /**
     * The rule is by logical parameter, so a repeated {@code $N} follows it as
     * a repeated name does, and the parameter keeps the name of its typing
     * column at both occurrences.
     */
    @Test
    void shouldTypeARepeatedIndexFromTheOccurrenceItsColumnTypes() {
        String sql = "SELECT id FROM users WHERE ($1 IS NULL OR email = $1)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            untypedSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "email", ColumnType.TEXT).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE (?::text IS NULL OR email = ?)",
            model.executableSql()
        );
    }

    /** An enum parameter states the declared name of its type. */
    @Test
    void shouldTypeAnUncastEnumOccurrenceFromItsComparedColumn() {
        String sql = "SELECT id FROM stages WHERE (:setting IS NULL OR setting = :setting)";

        QueryModel model = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "setting", ColumnType.ENUM, "stage_setting").asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM stages WHERE (?::stage_setting IS NULL OR setting = ?)",
            model.executableSql()
        );
    }

    /**
     * An enum type PostgreSQL does not read under its declared name states the
     * delimited name it stores, and every other one its declared name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = {
            "\"Kind\"      | \"Kind\"",
            "\"User Role\" | \"User Role\"",
            "\"order\"     | \"order\"",
            "\"time\"      | \"time\"",
            "\"a[]\"       | \"a[]\"",
            "\"mood\"      | mood",
            "Mood          | Mood"
        }
    )
    void shouldWriteAnEnumTypeNamePostgresReads(String declared, String written) {
        Schema schema = new DdlSchemaParser().parse("""
            CREATE TYPE %1$s AS ENUM ('first', 'second');
            CREATE TABLE labels (id BIGINT NOT NULL, value %1$s NOT NULL);
            """.formatted(declared));

        String sql = "SELECT id FROM labels WHERE (:value IS NULL OR value = :value)"
            + " AND (:values IS NULL OR value = ANY(:values))";

        assertEquals(
            "SELECT id FROM labels WHERE (?::%1$s IS NULL OR value = ?)".formatted(written)
                + " AND (?::%1$s[] IS NULL OR value = ANY(?))".formatted(written),
            analyzer.analyze(new Query("ListLabels", QueryType.MANY, sql), PARSER.parse(sql), schema).executableSql()
        );
    }

    /** An array parameter states its element type followed by {@code []}. */
    @Test
    void shouldTypeAnUncastListOccurrenceFromItsComparedColumn() {
        String sql = "SELECT id FROM users WHERE (:ids IS NULL OR id = ANY(:ids))";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            anyListSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "ids", ColumnType.BIGINT, null, true).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE (?::int8[] IS NULL OR id = ANY(?))",
            model.executableSql()
        );
    }

    /**
     * One query may state the type of one parameter with a cast and of another
     * through a clause, whichever occurrence of each the type comes from.
     */
    @Test
    void shouldTypeUncastOccurrencesOfACastTypedAndAClauseTypedParameter() {
        String sql = """
            SELECT id
            FROM users
            WHERE (:q::text IS NULL OR name ILIKE '%' || :q || '%')
              AND (:name IS NULL OR name = :name)
            """;

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "q", ColumnType.TEXT).asNullable(),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 1, 2, 2), model.bindingParameterIndexes());

        assertEquals(
            """
                SELECT id
                FROM users
                WHERE (?::text IS NULL OR name ILIKE '%' || ?::text || '%')
                  AND (?::varchar IS NULL OR name = ?)
                """,
            model.executableSql()
        );
    }

    /**
     * The typing occurrence and the occurrence it types may stand at different
     * nesting depths, so an occurrence of a nested query is typed from the
     * occurrence of the query around it.
     */
    @Test
    void shouldTypeAnUncastOccurrenceOfANestedQueryFromAnOuterOccurrence() {
        String sql = "SELECT id FROM users"
            + " WHERE name = :name"
            + " AND EXISTS (SELECT 1 FROM users u WHERE lower(u.name) = :name)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users"
                + " WHERE name = ?"
                + " AND EXISTS (SELECT 1 FROM users u WHERE lower(u.name) = ?::varchar)",
            model.executableSql()
        );
    }

    /**
     * A clause- or cast-typed occurrence states no type of its own, so a query
     * whose every occurrence one of them types executes the compiled SQL
     * unchanged.
     */
    @Test
    void shouldKeepTheCompiledSqlOfAQueryWhoseEveryOccurrenceIsTyped() {
        String sql = "SELECT id FROM users"
            + " WHERE (:name::text IS NULL OR name = :name) AND id = :id";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.TEXT).asNullable(),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 1, 2), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE (?::text IS NULL OR name = ?) AND id = ?",
            model.executableSql()
        );
    }

    /**
     * A logical parameter no occurrence types has no type to write, so the
     * query is rejected at the first occurrence of that parameter, while a
     * parameter another occurrence types is not rejected at all.
     */
    @Test
    void shouldRejectTheFirstOccurrenceOfAParameterNoOccurrenceTypes() {
        String sql = "SELECT id FROM users"
            + " WHERE (:email IS NULL OR email = :email)"
            + " AND lower(name) = :q"
            + " AND lower(email) = :q";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        );

        assertEquals(
            "Cannot infer the type of :q in lower(name) = :q;"
                + " state it with a cast, such as :q::<type>",
            exception.getMessage()
        );
    }

    /**
     * A projection states a result column, which a placeholder states with a
     * cast and an alias of its own, so a projected placeholder stays rejected
     * even where another occurrence of its parameter is typed.
     */
    @Test
    void shouldRejectAProjectedPlaceholderTypedByAnotherOccurrence() {
        String sql = "SELECT :name AS searched FROM users WHERE name = :name";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Cannot infer the type of :name in SELECT;"
                + " state it with a cast, such as :name::<type>",
            exception.getMessage()
        );
    }

    /**
     * A computed {@code LIKE} pattern is not analyzed as a pattern, but the
     * cast placeholder inside it is typed by its cast and named after itself.
     */
    @Test
    void shouldResolveNamedCastParameterInsideComputedLikePattern() {
        String sql = "SELECT id FROM users WHERE name LIKE '%' || :term::text || '%'";

        QueryModel model = analyzer.analyze(
            new Query("SearchUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "term", ColumnType.TEXT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE name LIKE '%' || ?::text || '%'",
            model.executableSql()
        );
    }

    /**
     * A cast placeholder inside a computed assignment is typed by its cast, and
     * the parameters stay in first-occurrence order with the assignment bound
     * before the predicate.
     */
    @Test
    void shouldResolveNamedCastParameterInsideUpdateAssignment() {
        String sql = "UPDATE users SET bio = COALESCE(:bio::text, bio) WHERE id = :id";

        QueryModel model = analyzer.analyze(
            new Query("UpdateUserBio", QueryType.EXEC, sql),
            PARSER.parse(sql),
            predicateSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "bio", ColumnType.TEXT).asNullable(),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "UPDATE users SET bio = COALESCE(?::text, bio) WHERE id = ?",
            model.executableSql()
        );
    }

    /**
     * The {@code CAST} spelling types a placeholder like {@code ::} does, and a
     * cast placeholder compared with a column keeps that column's name.
     */
    @Test
    void shouldResolveCastKeywordParameterNamedAfterItsComparedColumn() {
        String sql = "SELECT id FROM users WHERE id = CAST($1 AS bigint)";

        QueryModel model = analyzer.analyze(
            new Query("FindUser", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(
            "SELECT id FROM users WHERE id = CAST(? AS bigint)",
            model.executableSql()
        );
    }

    /**
     * A cast placeholder that is the direct value of a location that names an
     * uncast placeholder after its column keeps that column's name and takes
     * the cast's type.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE name = $1::text",
            "SELECT id FROM users WHERE $1::text = name",
            "SELECT id FROM users WHERE name <> $1::text",
            "SELECT id FROM users WHERE name IN ($1::text, 'a')",
            "SELECT id FROM users WHERE name BETWEEN $1::text AND 'z'",
            "SELECT id FROM users WHERE name LIKE $1::text"
        }
    )
    void shouldNameCastParameterAfterItsColumn(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.TEXT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A cast pattern is accepted in a pattern shape that rejects an uncast
     * pattern placeholder, but no column names it there, so it is named after
     * its own index while keeping the cast's type and its binding position.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE name SIMILAR TO $1::text",
            "SELECT id FROM users WHERE name NOT LIKE $1::text",
            "SELECT id FROM users WHERE name NOT ILIKE $1::text",
            "SELECT id FROM users WHERE name LIKE $1::text ESCAPE '!'"
        }
    )
    void shouldNameCastPatternAfterItsPlaceholderInAnUntypedPatternShape(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "param1", ColumnType.TEXT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /** A named cast pattern keeps its own name in every pattern shape. */
    @Test
    void shouldNameNamedCastPatternAfterItsPlaceholder() {
        String sql = "SELECT id FROM users WHERE name NOT LIKE :p::text";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "p", ColumnType.TEXT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());

        assertEquals(
            "SELECT id FROM users WHERE name NOT LIKE ?::text",
            model.executableSql()
        );
    }

    /** A cast may name a declared enum type, which types its placeholder. */
    @Test
    void shouldResolveEnumCastParameter() {
        String sql = "SELECT id FROM stages WHERE setting = $1::stage_setting";

        QueryModel model = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "setting", ColumnType.ENUM, "stage_setting")
            ),
            model.parameters()
        );
    }

    /**
     * A cast of a one-dimensional array types its placeholder as a list of the
     * element type. The array overlap operator is not one of the supported
     * comparisons, so its placeholder is named after itself rather than after
     * the column.
     */
    @Test
    void shouldResolveArrayCastParameterNamedAfterItsPlaceholder() {
        String sql = "SELECT id FROM stages WHERE tags && $1::varchar[]";

        QueryModel model = analyzer.analyze(
            new Query("ListStagesByTags", QueryType.MANY, sql),
            PARSER.parse(sql),
            arraySchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "param1", ColumnType.VARCHAR, null, true)
            ),
            model.parameters()
        );

        assertEquals(
            "SELECT id FROM stages WHERE tags && ?::varchar[]",
            model.executableSql()
        );
    }

    /** A blank-padded character cast keeps PostgreSQL's own name of the type. */
    @Test
    void shouldResolveBlankPaddedCastParameter() {
        String sql = "SELECT id FROM users WHERE bio = $1::char (3)";

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            predicateSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "bio", ColumnType.VARCHAR, null, false, true)
            ),
            model.parameters()
        );
    }

    /**
     * An indexed cast placeholder in a location that names no column is named
     * after its own index, and a later occurrence of the index keeps that name
     * and type.
     */
    @Test
    void shouldNameIndexedCastParameterAfterItsIndex() {
        String sql = "SELECT id FROM users WHERE ($1::text IS NULL OR name = $1)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "param1", ColumnType.TEXT).asNullable()),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    /**
     * An inserted value that is a cast placeholder keeps its column's name,
     * while a cast placeholder inside a computed value is named after itself.
     */
    @Test
    void shouldResolveCastParametersOfInsertValues() {
        String sql = "INSERT INTO users (id, bio) VALUES ($1::bigint, COALESCE($2::text, ''))";

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "param2", ColumnType.TEXT).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A cast type sqlcj does not map, including an array of more than one
     * dimension, is rejected naming the placeholder it would have typed and the
     * declared type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id FROM users WHERE id = $1::money|$1|MONEY",
            "SELECT id FROM users WHERE id = $1::int[][]|$1|INT[][]",
            "SELECT id FROM users WHERE id = :value::money|:value|MONEY"
        }
    )
    void shouldRejectUnsupportedCastType(String sql, String placeholder, String type) {
        Query query = new Query("FindUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder %s has unsupported cast type %s".formatted(placeholder, type),
            exception.getMessage()
        );
    }

    /**
     * One placeholder whose cast occurrence and column occurrence resolve to
     * different Java types is rejected like any other conflicting placeholder.
     */
    @Test
    void shouldRejectCastOccurrenceWithConflictingType() {
        String sql = "SELECT id FROM users WHERE (:value::text IS NULL OR id = :value)";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder :value has conflicting types: String and Long"
                + "; write the same cast at every use, such as :value::<type>,"
                + " or use two placeholders",
            exception.getMessage()
        );
    }

    /**
     * A cast types a placeholder in a clause this analyzer does not otherwise
     * traverse, which is how a dynamic sort states its type. The sort
     * placeholder is repeated, so it is one logical parameter bound at both of
     * its positions, after the predicate parameter.
     */
    @Test
    void shouldResolveCastPlaceholdersOfOrderBy() {
        String sql = """
            SELECT id, name
            FROM users
            WHERE id = :projectId
            ORDER BY
              CASE WHEN :sort::text = 'name' THEN name END,
              CASE WHEN :sort::text = 'id' THEN id END""";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "projectId", ColumnType.BIGINT),
                new QueryParameter(2, "sort", ColumnType.TEXT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 2), model.bindingParameterIndexes());

        assertEquals(
            """
                SELECT id, name
                FROM users
                WHERE id = ?
                ORDER BY
                  CASE WHEN ?::text = 'name' THEN name END,
                  CASE WHEN ?::text = 'id' THEN id END""",
            model.executableSql()
        );
    }

    /**
     * An indexed cast placeholder outside the clauses that name a parameter is
     * named after its own index, in the {@code ::} and the {@code CAST} form
     * alike.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE id = $1 ORDER BY $2::int",
            "SELECT id FROM users WHERE id = $1 ORDER BY CAST($2 AS int)"
        }
    )
    void shouldNameIndexedCastPlaceholderOfOrderByAfterItsIndex(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "param2", ColumnType.INTEGER)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A cast types a placeholder in every other clause of a read: the grouping
     * list, the group predicate, and a computed pagination value, which is not
     * the whole row count and is therefore named after its own placeholder.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT name FROM users GROUP BY name, :sort::text|sort|TEXT",
            "SELECT name FROM users GROUP BY name HAVING COUNT(*) > :minimum::bigint"
                + "|minimum|BIGINT",
            "SELECT id FROM users ORDER BY id LIMIT LEAST(:pageSize::int, 100)"
                + "|pageSize|INTEGER",
            "SELECT id FROM users ORDER BY id FETCH FIRST (:pageSize::int) ROWS ONLY"
                + "|pageSize|INTEGER",
            "SELECT id FROM users ORDER BY id LIMIT LEAST($1::int, 100)|param1|INTEGER",
            "SELECT id FROM users ORDER BY id FETCH FIRST ($1::int) ROWS ONLY|limit|INTEGER"
        }
    )
    void shouldResolveCastPlaceholderOfEveryReadClause(String sql, String name, ColumnType type) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, name, type)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * An indexed cast placeholder of a clause that names no parameter is named
     * after its own index wherever it stands.
     */
    @Test
    void shouldNameIndexedCastPlaceholderOfGroupPredicateAfterItsIndex() {
        String sql = "SELECT name, COUNT(*) AS total FROM users GROUP BY name HAVING COUNT(*) > $1::bigint";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "param1", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A cast types a placeholder inside a predicate subquery at any depth, in a
     * read and in a write, instead of the column its clause compares it with.
     * Such a placeholder keeps its own name, as a named cast placeholder does
     * in every clause.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users"
                + " WHERE EXISTS (SELECT 1 FROM orders WHERE orders.total = :amount::numeric)"
                + "|amount",
            "SELECT id FROM users"
                + " WHERE id IN (SELECT user_id FROM orders WHERE orders.total = :amount::numeric)"
                + "|amount",
            "SELECT id FROM users WHERE id ="
                + " (SELECT MAX(user_id) FROM orders WHERE orders.total = :amount::numeric)"
                + "|amount",
            "SELECT id FROM users WHERE EXISTS ("
                + "SELECT 1 FROM orders"
                + " WHERE EXISTS (SELECT 1 FROM profiles WHERE profiles.nickname = :amount::text))"
                + "|amount",
            "DELETE FROM users"
                + " WHERE id IN (SELECT user_id FROM orders WHERE orders.total = :amount::numeric)"
                + "|amount"
        }
    )
    void shouldResolveCastPlaceholderOfSubquery(String sql, String name) {
        QueryType type = sql.startsWith("DELETE")
            ? QueryType.EXEC
            : QueryType.MANY;

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", type, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(1, model.parameters().size());
        assertEquals(name, model.parameters().get(0).name());
        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A {@code WITH} body is analyzed by its own clause rules, so its cast
     * placeholder is typed by that cast, named after the column it is compared
     * with, and binds before the clauses that follow it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "WITH recent AS (SELECT id FROM orders WHERE orders.total = $1::numeric)"
                + " SELECT id FROM users WHERE id = $2|MANY",
            "WITH recent AS (SELECT id FROM orders WHERE orders.total = $1::numeric)"
                + " DELETE FROM users WHERE id = $2|EXEC"
        }
    )
    void shouldResolveCastPlaceholderOfWithBody(String sql, QueryType type) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", type, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "total", ColumnType.DECIMAL),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * Two occurrences of one placeholder whose casts agree are one logical
     * parameter, even in different clauses.
     */
    @Test
    void shouldShareOneParameterBetweenAgreeingCastsOfDifferentClauses() {
        String sql = "SELECT id FROM users WHERE name = :term::text"
            + " ORDER BY CASE WHEN :term::text = 'name' THEN name END";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryParameter(1, "term", ColumnType.TEXT)),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    /**
     * Two occurrences of one placeholder whose casts state different Java types
     * are rejected like any other conflicting placeholder.
     */
    @Test
    void shouldRejectConflictingCastsOfDifferentClauses() {
        String sql = "SELECT id FROM users WHERE name = :term::text"
            + " ORDER BY CASE WHEN :term::int = 1 THEN name END";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder :term has conflicting types: String and Integer"
                + "; write the same cast at every use, such as :term::<type>,"
                + " or use two placeholders",
            exception.getMessage()
        );
    }

    /**
     * Only a placeholder a cast states the type of is typed outside the clauses
     * that name a parameter, so an uncast placeholder, and a placeholder a cast
     * does not cast directly, are rejected as untyped, each named with the
     * expression or clause it stands in. A subquery this subset does not
     * analyze, such as the query of an {@code = ANY}, types no placeholder of
     * its own clauses either.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users ORDER BY $1|$1|ORDER BY",
            "SELECT id FROM users ORDER BY CASE WHEN :sort = 'name' THEN name END"
                + "|:sort|:sort = 'name'"
        }
    )
    void shouldRejectUncastPlaceholderOutsideTheAnalyzedClauses(
        String sql,
        String placeholder,
        String enclosing
    ) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Cannot infer the type of %s in %s; state it with a cast, such as %s::<type>"
                .formatted(placeholder, enclosing, placeholder),
            exception.getMessage()
        );
    }

    /**
     * A cast type sqlcj does not map is rejected naming the placeholder also
     * where the placeholder stands outside the clauses that name a parameter.
     */
    @Test
    void shouldRejectUnsupportedCastTypeOutsideTheAnalyzedClauses() {
        String sql = "SELECT id FROM users ORDER BY $1::money";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Placeholder $1 has unsupported cast type MONEY",
            exception.getMessage()
        );
    }

    /**
     * A placeholder no clause types and no cast states the type of is rejected
     * naming it as the query spells it, naming where the query writes it, and
     * stating the cast that types it, in either placeholder form. Where it
     * stands is the smallest expression written around it, and the keyword of
     * its clause where the query writes no expression around it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users WHERE email = initcap(:email)|:email|initcap(:email)",
            "SELECT id FROM users WHERE email = initcap($1)|$1|initcap($1)",
            "SELECT id FROM users WHERE metadata->'k' = :v|:v|metadata->'k' = :v",
            "SELECT id FROM users ORDER BY :sort|:sort|ORDER BY",
            "SELECT id FROM users ORDER BY name, $1|$1|ORDER BY",
            "SELECT id FROM users LIMIT :n + 1|:n|:n + 1",
            "SELECT id FROM users WHERE EXISTS (SELECT 1 FROM users u WHERE lower(u.email) = :x)"
                + "|:x|lower(u.email) = :x",
            "SELECT $1 AS x FROM users|$1|SELECT"
        }
    )
    void shouldRejectAnUntypedPlaceholder(String sql, String placeholder, String enclosing) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        );

        assertEquals(
            "Cannot infer the type of %s in %s; state it with a cast, such as %s::<type>"
                .formatted(placeholder, enclosing, placeholder),
            exception.getMessage()
        );
    }

    /**
     * A placeholder of a concatenated pattern stands in the whole {@code LIKE}
     * predicate, which is the smallest expression the query writes around it.
     */
    @Test
    void shouldRejectAnUntypedPlaceholderOfAConcatenatedPattern() {
        String sql = "SELECT id FROM users WHERE name LIKE '%' || :q || '%'";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        );

        assertEquals(
            "Cannot infer the type of :q in '%' || :q;"
                + " state it with a cast, such as :q::<type>",
            exception.getMessage()
        );
    }

    /** One query reports each untyped placeholder once, in textual order. */
    @Test
    void shouldRejectEveryUntypedPlaceholderOfAQuery() {
        String sql = "SELECT id FROM users WHERE lower(name) = :a AND lower(email) = :b OR lower(email) = :a";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        MissingTypesException exception = assertThrows(
            MissingTypesException.class,
            () -> analyzer.analyze(query, parsedSql, untypedSchema)
        );

        assertEquals(
            List.of(
                "Cannot infer the type of :a in lower(name) = :a; state it with a cast, such as :a::<type>",
                "Cannot infer the type of :b in lower(email) = :b; state it with a cast, such as :b::<type>"
            ),
            exception.messages()
        );
    }

    /**
     * One query reports every item and every placeholder that needs a cast, and
     * nothing that only follows from one of them.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT initcap(label) AS a, score ^ 2 AS b, id, note FROM items;initcap(label), score ^ 2",
            "SELECT daterange(:from, :to) AS a FROM items;daterange(:from, :to), :from, :to",
            "SELECT initcap(label) AS a FROM items WHERE lower(label) = :l;initcap(label), :l",
            "SELECT initcap(label) AS a, d.b ^ 2 AS c FROM items, (SELECT score AS b FROM items) d"
                + ";initcap(label), d.b ^ 2",
            "SELECT d.a || 'x' AS b FROM (SELECT initcap(label) AS a FROM items) d;initcap(label)",
            "SELECT initcap(label) AS a, (SELECT score ^ 2 FROM items) AS b FROM items;initcap(label), score ^ 2",
            "SELECT :p AS a, :p AS b FROM items;:p",
            "SELECT initcap(label) AS a, count(*), count(id) FROM items;initcap(label)",
            "SELECT CASE WHEN score > :p THEN -score ELSE score END AS v FROM items"
                + ";CASE WHEN score > :p THEN -score ELSE score END",
            "SELECT coalesce(sum(CASE WHEN at_day >= :from AND at_day < :to THEN -score ELSE 0 END), 0) AS v FROM items"
                + ";coalesce(sum(CASE WHEN at_day >= :from AND at_day < :to THEN -score ELSE 0 END), 0)",
            "SELECT initcap(label) || CASE WHEN score > :p THEN 'a' ELSE 'b' END AS v FROM items"
                + ";initcap(label) || CASE WHEN score > :p THEN 'a' ELSE 'b' END",
            "SELECT sum(score) FILTER (WHERE at_day >= :from) AS v FROM items"
                + ";sum(score) FILTER (WHERE at_day >= :from), :from",
            "SELECT coalesce(sum(score) FILTER (WHERE at_day >= :from), 0) AS v FROM items"
                + ";coalesce(sum(score) FILTER (WHERE at_day >= :from), 0), :from",
            "SELECT -score * :p AS v FROM items;-score * :p, :p",
            "SELECT initcap(label) || :p AS v FROM items;initcap(label) || :p, :p",
            "SELECT coalesce(ctid = '(0,1)', false) AS v FROM items;coalesce(ctid = '(0,1)', false)",
            "SELECT coalesce(i IS NULL, false) AS v FROM items i;coalesce(i IS NULL, false)"
        }
    )
    void shouldReportEveryMissingCastOfAQuery(String sql, String expected) {
        assertEquals(expected, missingCasts(sql));
    }

    /** Where the cast of a placeholder may be all an item needs, only that cast is reported. */
    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        quoteCharacter = '"',
        value = {
            "SELECT name || :p AS v FROM items;:p",
            "SELECT :p || name AS v FROM items;:p",
            "SELECT score * :p AS v FROM items;:p",
            "SELECT sum(score * :p) AS v FROM items;:p",
            "SELECT coalesce(:p, note) AS v FROM items;:p",
            "SELECT nullif(:p, 'y') AS v FROM items;:p",
            "SELECT to_char(:p, '9') AS v FROM items;:p",
            "SELECT string_agg(label, :p) AS v FROM items;:p",
            "SELECT CASE WHEN active THEN label ELSE :p END AS v FROM items;:p",
            "SELECT :p -> 'k' AS v FROM items;:p",
            "SELECT initcap(:p) AS v FROM items;initcap(:p), :p",
            "SELECT score * :p AS v, docs FROM items;:p",
            "SELECT upper(left(label, 1)) || :p AS v FROM items;:p",
            "SELECT extract(year FROM age(at_zoned)) + :p AS v FROM items;:p",
            "SELECT coalesce(length(initcap(label)), :p) AS v FROM items;:p",
            "SELECT score * :p AS v, score * 2 FROM items;:p",
            "SELECT round(score * :p, 2) AS v, count(*), count(id) FROM items;:p",
            "SELECT d.v FROM (SELECT round(score * :p, 2) AS v FROM items) d;:p",
            "SELECT (SELECT score * :p FROM items) AS v FROM items;:p",
            "SELECT score * :p AS v, docs FROM items WHERE id = :p;score * :p",
            "SELECT score * :p AS v, docs FROM items WHERE id = :q;:p",
            "SELECT name || :p AS v FROM items WHERE id = :p;name || :p"
        }
    )
    void shouldAskOnlyForTheCastOfAPlaceholderThatTypesItsItem(String sql, String expected) {
        assertEquals(expected, missingCasts(sql));
    }

    /** A mistake inside an argument is reported, not hidden behind a missing cast. */
    @Test
    void shouldKeepTheRejectionOfASourceInsideAnArgument() {
        String subquery = "(SELECT sum(x.q) FROM other.g x)";

        for (String item : List.of(subquery, "coalesce(" + subquery + ", 0)")) {
            String message = assertThrows(
                IllegalArgumentException.class,
                () -> expressionModel("SELECT " + item + " AS v FROM items")
            )
                .getMessage();

            assertTrue(message.contains("belongs to schema other"), message);
        }
    }

    /** The expressions one read of the expression schema asks a cast for. */
    private String missingCasts(String sql) {
        return assertThrows(MissingTypesException.class, () -> expressionModel(sql))
            .messages()
            .stream()
            .map(message -> message.substring("Cannot infer the type of ".length(), message.lastIndexOf(" in ")))
            .collect(Collectors.joining(", "));
    }

    @Test
    void shouldAnalyzeSelectDeclaredAsOptional() {
        String sql = "SELECT id, name FROM users WHERE id = $1";

        QueryModel model = analyzer.analyze(
            new Query("FindUser", QueryType.OPTIONAL, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals("FindUser", model.name());
        assertEquals(QueryType.OPTIONAL, model.type());
        assertEquals("users", model.table());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    @Test
    void shouldRejectSelectWithoutResultQueryType() {
        String sql = "SELECT id FROM users WHERE id = $1";

        Query query = new Query("GetUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "SELECT queries must be declared as :one, :optional, or :many",
            exception.getMessage()
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id) VALUES ($1) RETURNING id",
            "UPDATE users SET name = $2 WHERE id = $1 RETURNING id",
            "DELETE FROM users WHERE id = $1 RETURNING id"
        }
    )
    void shouldRejectReturningWriteDeclaredAsExec(String sql) {
        Query query = new Query("WriteUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Write queries with RETURNING must be declared as :one, :optional, or :many",
            exception.getMessage()
        );
    }

    /**
     * Every write without {@code RETURNING} that {@code :exec} accepts is
     * accepted as {@code :batchexec} too, and analyzes to the model
     * {@code :exec} gives apart from its declared type: the same executable
     * SQL, the same parameters in logical order, and the same binding order.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id, name) VALUES ($1, $2)",
            "INSERT INTO users (id, name) VALUES ($1, $2), ($3, $2)",
            "INSERT INTO users (id, name) SELECT p.user_id, p.nickname FROM profiles p"
                + " WHERE p.id = $1",
            "INSERT INTO users (id, name) VALUES ($1, $2)"
                + " ON CONFLICT (id) DO UPDATE SET name = $3",
            "UPDATE users SET name = $2 WHERE id = $1",
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id AND p.id = $2",
            "DELETE FROM users WHERE id = $1",
            "DELETE FROM users u USING profiles p WHERE p.user_id = u.id AND p.id = $1"
        }
    )
    void shouldAnalyzeWriteWithoutReturningDeclaredAsBatchExec(String sql) {
        QueryModel exec = analyzer.analyze(
            new Query("WriteUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        QueryModel batch = analyzer.analyze(
            new Query("WriteUsers", QueryType.BATCH_EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(QueryType.BATCH_EXEC, batch.type());
        assertTrue(batch.columns().isEmpty());

        assertEquals(
            new QueryModel(
                exec.name(),
                QueryType.BATCH_EXEC,
                exec.table(),
                exec.executableSql(),
                exec.bindingParameterIndexes(),
                exec.columns(),
                exec.parameters(),
                exec.rowTable(),
                exec.comment(),
                exec.writtenSql(),
                exec.line()
            ),
            batch
        );
    }

    /**
     * A batch returns no row, so {@code :batchexec} cannot carry
     * {@code RETURNING} at all.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id) VALUES ($1) RETURNING id",
            "UPDATE users SET name = $2 WHERE id = $1 RETURNING id",
            "DELETE FROM users WHERE id = $1 RETURNING id"
        }
    )
    void shouldRejectReturningWriteDeclaredAsBatchExec(String sql) {
        Query query = new Query("WriteUser", QueryType.BATCH_EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Write queries declared as :batchexec cannot use RETURNING, because a batch returns"
                + " no rows; remove RETURNING or declare the query as :one, :optional, or :many",
            exception.getMessage()
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id) VALUES ($1) RETURNING id",
            "UPDATE users SET name = $2 WHERE id = $1 RETURNING id",
            "DELETE FROM users WHERE id = $1 RETURNING id"
        }
    )
    void shouldAnalyzeReturningWriteForEveryResultQueryType(String sql) {
        for (QueryType type : List.of(QueryType.ONE, QueryType.OPTIONAL, QueryType.MANY)) {
            QueryModel model = analyzer.analyze(
                new Query("WriteUser", type, sql),
                PARSER.parse(sql),
                schema
            );

            assertEquals(type, model.type());
            assertEquals("users", model.table());

            assertEquals(
                List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
                model.columns()
            );
        }
    }

    @Test
    void shouldAnalyzeInsertReturningColumnsInDeclaredOrder() {
        Query query = new Query(
            "InsertUser",
            QueryType.ONE,
            """
                INSERT INTO users (id, name)
                VALUES ($1, $2)
                RETURNING name, id
                """
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals(QueryType.ONE, model.type());
        assertEquals("users", model.table());

        assertEquals(
            List.of(
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertEquals(
            """
                INSERT INTO users (id, name)
                VALUES (?, ?)
                RETURNING name, id
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    @Test
    void shouldExpandInsertReturningAllColumnsInSchemaOrder() {
        Query query = new Query(
            "InsertUser",
            QueryType.ONE,
            "INSERT INTO users (id) VALUES ($1) RETURNING *"
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("active", ColumnType.BOOLEAN, true)
            ),
            model.columns()
        );
    }

    @Test
    void shouldAnalyzeUpdateReturningWithRepeatedAndOutOfOrderParameters() {
        Query query = new Query(
            "UpdateUser",
            QueryType.ONE,
            """
                UPDATE users
                SET name = $2,
                    active = $3
                WHERE id = $1
                  AND name = $2
                RETURNING active, id, name
                """
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("active", ColumnType.BOOLEAN, true),
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "active", ColumnType.BOOLEAN).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 3, 1, 2), model.bindingParameterIndexes());
    }

    @Test
    void shouldAnalyzeDeleteReturningAllColumns() {
        Query query = new Query(
            "DeleteUsers",
            QueryType.MANY,
            "DELETE FROM users WHERE active = $1 RETURNING *"
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals(QueryType.MANY, model.type());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("active", ColumnType.BOOLEAN, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "active", ColumnType.BOOLEAN)),
            model.parameters()
        );
    }

    /**
     * An alias on a returned column names its result component, as on a
     * projected column, while its type and nullability stay the schema
     * column's and the executed SQL keeps the alias.
     */
    @Test
    void shouldNameInsertReturningColumnsFromTheirAliases() {
        Query query = new Query(
            "InsertUser",
            QueryType.ONE,
            """
                INSERT INTO users (id, name)
                VALUES ($1, $2)
                RETURNING id AS user_id, name
                """
        );

        QueryModel model = analyzer.analyze(
            query,
            PARSER.parse(query.sql()),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertNull(model.rowTable());

        assertEquals(
            """
                INSERT INTO users (id, name)
                VALUES (?, ?)
                RETURNING id AS user_id, name
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    @Test
    void shouldNameUpdateReturningColumnFromABareAlias() {
        String sql = "UPDATE users SET name = $2 WHERE id = $1 RETURNING id new_id";

        QueryModel model = analyzer.analyze(
            new Query("UpdateUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("new_id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());
    }

    @Test
    void shouldNameDeleteReturningColumnQualifiedThroughTheTargetAlias() {
        String sql = "DELETE FROM users u WHERE u.id = $1 RETURNING u.id AS uid";

        QueryModel model = analyzer.analyze(
            new Query("DeleteUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("uid", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertNull(model.rowTable());
    }

    @Test
    void shouldNameReturningColumnFromAQuotedAlias() {
        String sql = """
            INSERT INTO users (id) VALUES ($1) RETURNING id AS "User Id"
            """;

        QueryModel model = analyzer.analyze(
            new Query("InsertUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("User Id", ColumnType.BIGINT, false)),
            model.columns()
        );
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "INSERT INTO users (id) VALUES ($1) RETURNING id + 1"
                + "|Cannot infer the type of id + 1 in RETURNING;"
                + " state it with a cast and an alias, such as (id + 1)::<type> AS <alias>",
            "INSERT INTO users (id) VALUES ($1) RETURNING id + 1 AS x"
                + "|Cannot infer the type of id + 1 in RETURNING;"
                + " state it with a cast and an alias, such as (id + 1)::<type> AS x",
            "INSERT INTO users (id) VALUES ($1) RETURNING users.* AS x"
                + "|RETURNING users.* must not be aliased.",
            "DELETE FROM users WHERE id = $1 RETURNING count(id)"
                + "|Cannot infer the type of count(id) in RETURNING;"
                + " state it with a cast and an alias, such as count(id)::<type> AS <alias>",
            "DELETE FROM users WHERE id = $1 RETURNING count(id) AS c"
                + "|Cannot infer the type of count(id) in RETURNING;"
                + " state it with a cast and an alias, such as count(id)::<type> AS c",
            "DELETE FROM users WHERE id = $1 RETURNING lower(name)"
                + "|Cannot infer the type of lower(name) in RETURNING;"
                + " state it with a cast and an alias, such as lower(name)::<type> AS <alias>",
            "DELETE FROM users WHERE id = $1 RETURNING lower(name) AS l"
                + "|Cannot infer the type of lower(name) in RETURNING;"
                + " state it with a cast and an alias, such as lower(name)::<type> AS l"
        }
    )
    void shouldRejectUnsupportedReturningItem(String sql, String message) {
        Query query = new Query("WriteUser", QueryType.ONE, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * The six words a date unit may be written with — {@code year},
     * {@code month}, {@code day}, {@code hour}, {@code minute}, and
     * {@code second} — are ordinary names wherever a name was written, so an
     * item that writes one and an alias after it selects that column under that
     * alias. PostgreSQL reserves none of them in this position; a word the
     * schema has no column of keeps the unknown-column rejection every other
     * name does.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "MANY|SELECT day d FROM events|d",
            "MANY|SELECT Day d FROM events|d",
            "ONE|INSERT INTO events (id, day) VALUES ($1, $2) RETURNING day d|d",
            "ONE|INSERT INTO events (id, day) VALUES ($1, $2) RETURNING Day d|d"
        }
    )
    void shouldReadADateUnitWordWrittenWhereANameWasAsThatColumn(
        QueryType type,
        String sql,
        String column
    ) {
        QueryModel model = analyzer.analyze(
            new Query("ReadEvents", type, sql),
            PARSER.parse(sql),
            keywordNameSchema
        );

        assertEquals(
            List.of(column),
            model.columns().stream()
                .map(QueryColumn::name)
                .toList()
        );
    }

    /**
     * Both fixes the rejection of an unreadable name names analyze: the word
     * quoted, in every position it stands in, and a column reference qualified
     * by its table.
     */
    @Test
    void shouldAnalyzeTheQuotedAndQualifiedFormsOfAnUnreadableName() {
        assertEquals(
            List.of(new QueryColumn("d", ColumnType.DATE, false)),
            keywordNameColumns("SELECT \"day\" d FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("d", ColumnType.DATE, false)),
            keywordNameColumns("SELECT e.day d FROM events e")
        );

        assertEquals(
            List.of(new QueryColumn("d", ColumnType.DATE, false)),
            keywordNameColumns(
                "INSERT INTO events (id, day) VALUES ($1, $2) RETURNING \"day\" d"
            )
        );

        assertEquals(
            List.of(new QueryColumn("settings", ColumnType.BIGINT, false)),
            keywordNameColumns("SELECT id \"settings\" FROM events")
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            keywordNameColumns("SELECT id FROM (SELECT id FROM events) \"settings\"")
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            keywordNameColumns(
                "WITH \"settings\" AS (SELECT id FROM events) SELECT id FROM settings"
            )
        );
    }

    /**
     * A JSONB column named with a word the SQL parser reserves is read as a
     * name on either side of the key-existence operators, so the test analyzes,
     * reaches the database with the operator doubled, and types the key the
     * operator itself fixes.
     */
    @Test
    void shouldAnalyzeAJsonKeyExistenceTestOverAKeywordNamedColumn() {
        QueryModel literal = keywordNameModel("SELECT id FROM events WHERE prior ? 'k'");

        assertEquals("SELECT id FROM events WHERE prior ?? 'k'", literal.executableSql());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            literal.columns()
        );

        QueryModel key = keywordNameModel("SELECT id FROM events WHERE prior ? :key");

        assertEquals("SELECT id FROM events WHERE prior ?? ?", key.executableSql());

        assertEquals(
            List.of(new QueryParameter(1, "key", ColumnType.TEXT)),
            key.parameters()
        );

        QueryModel keys = keywordNameModel("SELECT id FROM events WHERE prior ?| :keys");

        assertEquals("SELECT id FROM events WHERE prior ??| ?", keys.executableSql());

        assertEquals(
            List.of(new QueryParameter(1, "keys", ColumnType.TEXT, null, true)),
            keys.parameters()
        );

        assertEquals(
            "SELECT id FROM events WHERE prior ??& array['a']",
            keywordNameModel("SELECT id FROM events WHERE prior ?& array['a']").executableSql()
        );
    }

    /**
     * A {@code ?} PostgreSQL's grammar reads a value at, such as one written
     * where no operand follows it or one that states a row count or a window
     * frame's bound, is the anonymous placeholder and no key-existence
     * operator, so the words around it keep their keyword meaning and the
     * placeholder is rejected as it is today.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM events WHERE day > now() - interval ?",
            "SELECT id FROM events WHERE id = prior ?",
            "SELECT id FROM events ORDER BY id OFFSET ? ROWS",
            "SELECT id FROM events ORDER BY id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
            "SELECT (count(*) OVER (ORDER BY id DESC ROWS ? PRECEDING))::bigint AS r FROM events",
            "SELECT (count(*) OVER (ORDER BY id ROWS BETWEEN ? PRECEDING AND CURRENT ROW))"
                + "::bigint AS r FROM events"
        }
    )
    void shouldRejectAnAnonymousPlaceholderWrittenAfterAKeyword(String sql) {
        Query query = new Query("ReadEvents", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, keywordNameSchema)
        );

        assertEquals(
            "Anonymous '?' parameters are not supported; use an indexed placeholder such as $1",
            exception.getMessage()
        );
    }

    /** The result columns one query of the keyword-name schema analyzes. */
    private List<QueryColumn> keywordNameColumns(String sql) {
        return keywordNameModel(sql).columns();
    }

    /** The model one query of the keyword-name schema analyzes. */
    private QueryModel keywordNameModel(String sql) {
        return analyzer.analyze(
            new Query("ReadEvents", QueryType.MANY, sql),
            PARSER.parse(sql),
            keywordNameSchema
        );
    }

    @Test
    void shouldRejectUnknownReturningColumn() {
        String sql = "INSERT INTO users (id) VALUES ($1) RETURNING missing";

        Query query = new Query("InsertUser", QueryType.ONE, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(
            "Column not found in sources users: missing",
            exception.getMessage()
        );
    }

    @Test
    void shouldKeepPlaceholderTextThatIsNotAParameter() {
        String sql = """
            SELECT id, name
            FROM users -- keep $9
            WHERE name = '$1 literal'
              AND id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("FindUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            """
                SELECT id, name
                FROM users -- keep $9
                WHERE name = '$1 literal'
                  AND id = ?
                """,
            model.executableSql()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /**
     * A column the schema recorded without a mapped type fails the query that
     * reads, binds, or expands it, naming the column and the recorded type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT tags FROM users|MANY",
            "SELECT id FROM users WHERE tags = $1|MANY",
            "SELECT id FROM users WHERE tags IN ($1)|MANY",
            "SELECT id FROM users WHERE tags LIKE $1|MANY",
            "SELECT id FROM users WHERE tags = ANY($1)|MANY",
            "INSERT INTO users (tags) VALUES ($1)|EXEC",
            "UPDATE users SET tags = $1|EXEC",
            "DELETE FROM users WHERE id = $1 RETURNING tags|MANY"
        }
    )
    void shouldRejectQueryThatUsesAnUnsupportedTypeColumn(String sql, QueryType type) {
        Query query = new Query("UseTags", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, unsupportedTypeSchema)
        );

        assertEquals(
            "Column 'tags' has unsupported type JSONB[]",
            exception.getMessage()
        );
    }

    /**
     * A wildcard that expands a column the schema recorded without a mapped
     * type states, beside the column and the recorded type, that a wildcard
     * selected it and that the query may list the columns it needs instead,
     * because the query itself never wrote the column. Every wildcard that
     * types its columns reports it: a bare {@code *}, one over a {@code USING}
     * join, whose sources expand through the merged path, a qualified
     * {@code c.*}, and both {@code RETURNING} forms.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT * FROM users|MANY",
            "SELECT * FROM users a JOIN users b USING (id)|MANY",
            "SELECT b.* FROM users b|MANY",
            "DELETE FROM users WHERE id = $1 RETURNING *|MANY",
            "UPDATE users SET name = $1 WHERE id = $2 RETURNING users.*|MANY"
        }
    )
    void shouldRejectWildcardThatExpandsAnUnsupportedTypeColumn(String sql, QueryType type) {
        Query query = new Query("ExpandUsers", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, unsupportedTypeSchema)
        );

        assertEquals(
            "Column 'tags' has unsupported type JSONB[]; a wildcard selects it,"
                + " so list the columns the query needs instead.",
            exception.getMessage()
        );
    }

    /**
     * A query that neither reads, binds, nor expands the recorded column is
     * analyzed exactly as it is over a table without that column. Both schemas
     * declare the same {@code id} and {@code name} columns, and neither query
     * references any other column.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id, name FROM users WHERE id = $1",
            "SELECT COUNT(*) AS total FROM users"
        }
    )
    void shouldAnalyzeQueryBesideAnUnsupportedTypeColumn(String sql) {
        Query query = new Query("ReadUsers", QueryType.MANY, sql);

        assertEquals(
            analyzer.analyze(query, PARSER.parse(sql), schema),
            analyzer.analyze(query, PARSER.parse(sql), unsupportedTypeSchema)
        );
    }

    /**
     * {@code IS NULL} consumes no column type, so it resolves the recorded
     * column without failing.
     */
    @Test
    void shouldAnalyzeIsNullOnAnUnsupportedTypeColumn() {
        String sql = "SELECT id FROM users WHERE tags IS NULL";

        QueryModel model = analyzer.analyze(
            new Query("ListUntagged", QueryType.MANY, sql),
            PARSER.parse(sql),
            unsupportedTypeSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertTrue(model.parameters().isEmpty());

        assertEquals(
            "SELECT id FROM users WHERE tags IS NULL",
            model.executableSql()
        );
    }

    /**
     * A selected enum column, an enum column returned by a write, and a
     * placeholder typed from one carry the enum type the schema declared, so
     * generation can name the Java enum of that type.
     */
    @Test
    void shouldCarryTheEnumTypeOfASelectedColumnAndItsParameter() {
        String sql = "SELECT setting, handle FROM stages WHERE setting = $1";

        QueryModel model = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("setting", ColumnType.ENUM, false, "stage_setting"),
                new QueryColumn("handle", ColumnType.TEXT, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "setting", ColumnType.ENUM, "stage_setting")),
            model.parameters()
        );
    }

    @Test
    void shouldCarryTheEnumTypeOfAReturningColumnAndItsParameter() {
        String sql = "INSERT INTO stages (id, setting) VALUES ($1, $2) RETURNING setting";

        QueryModel model = analyzer.analyze(
            new Query("CreateStage", QueryType.ONE, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(new QueryColumn("setting", ColumnType.ENUM, false, "stage_setting")),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "setting", ColumnType.ENUM, "stage_setting")
            ),
            model.parameters()
        );
    }

    /**
     * A repeated placeholder index must resolve to one Java type, and each
     * enum type generates a Java type of its own, so an index shared by an enum
     * and a text column, or by two enum types, is rejected. An enum is named by
     * its PostgreSQL type, because analysis renders no Java name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "UPDATE stages SET setting = $1 WHERE handle = $1|"
                + "Placeholder $1 has conflicting types: stage_setting from 'setting' and String from 'handle'"
                + "; write the same cast at every use, such as $1::<type>,"
                + " or use two placeholders",
            "UPDATE stages SET handle = $1 WHERE setting = $1|"
                + "Placeholder $1 has conflicting types: String from 'handle' and stage_setting from 'setting'"
                + "; write the same cast at every use, such as $1::<type>,"
                + " or use two placeholders",
            "UPDATE stages SET setting = $1 WHERE state = $1|"
                + "Placeholder $1 has conflicting types: stage_setting from 'setting' and shelf_state from 'state'"
                + "; write the same cast at every use, such as $1::<type>,"
                + " or use two placeholders"
        }
    )
    void shouldRejectARepeatedIndexAcrossConflictingEnumTypes(String sql, String message) {
        Query query = new Query("UpdateStage", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, enumSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * An array column carries its element type and its array shape into every
     * selected column and into every parameter typed from it, in a comparison,
     * an {@code IN} list, and a range bound alike.
     */
    @Test
    void shouldCarryTheArrayShapeOfSelectedColumnsAndTheirParameters() {
        String sql = """
            SELECT tags, past_settings, handle
            FROM stages
            WHERE tags = $1
              AND past_settings IN ($2)
              AND scores BETWEEN $3 AND $4""";

        QueryModel model = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            arraySchema
        );

        assertEquals(
            List.of(
                new QueryColumn("tags", ColumnType.VARCHAR, true, null, true),
                new QueryColumn("past_settings", ColumnType.ENUM, true, "stage_setting", true),
                new QueryColumn("handle", ColumnType.TEXT, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "tags", ColumnType.VARCHAR, null, true),
                new QueryParameter(2, "past_settings", ColumnType.ENUM, "stage_setting", true),
                new QueryParameter(3, "scores", ColumnType.INTEGER, null, true),
                new QueryParameter(4, "scores", ColumnType.INTEGER, null, true)
            ),
            model.parameters()
        );
    }

    /**
     * A parameter typed from a blank-padded character array column carries that
     * spelling, so that generation can bind its elements as {@code bpchar}, and
     * a parameter typed from a varying one does not.
     */
    @Test
    void shouldCarryTheBlankPaddedSpellingOfAnArrayParameter() {
        Schema schema = new Schema(
            List.of(
                new Table(
                    "stages",
                    List.of(
                        new Column("marks", ColumnType.VARCHAR, true, null, null, true, true),
                        new Column("tags", ColumnType.VARCHAR, true, null, null, true)
                    ),
                    List.of()
                )
            ),
            List.of()
        );

        String sql = """
            SELECT marks
            FROM stages
            WHERE marks = $1
              AND tags = $2""";

        QueryModel model = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "marks", ColumnType.VARCHAR, null, true, true),
                new QueryParameter(2, "tags", ColumnType.VARCHAR, null, true)
            ),
            model.parameters()
        );
    }

    /** A wildcard expands an array column with its array shape. */
    @Test
    void shouldExpandTheArrayColumnsOfAWildcard() {
        String sql = "SELECT * FROM stages";

        QueryModel model = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            arraySchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("tags", ColumnType.VARCHAR, true, null, true),
                new QueryColumn("scores", ColumnType.INTEGER, false, null, true),
                new QueryColumn("past_settings", ColumnType.ENUM, true, "stage_setting", true),
                new QueryColumn("setting", ColumnType.ENUM, false, "stage_setting"),
                new QueryColumn("handle", ColumnType.TEXT, true)
            ),
            model.columns()
        );
    }

    /**
     * An {@code INSERT} value and an {@code UPDATE} assignment take the array
     * shape of the column they write, and a {@code RETURNING} item and a
     * {@code RETURNING *} carry it back.
     */
    @Test
    void shouldCarryTheArrayShapeOfAReturningWrite() {
        String insert = "INSERT INTO stages (id, tags) VALUES ($1, $2) RETURNING tags";

        QueryModel inserted = analyzer.analyze(
            new Query("CreateStage", QueryType.ONE, insert),
            PARSER.parse(insert),
            arraySchema
        );

        assertEquals(
            List.of(new QueryColumn("tags", ColumnType.VARCHAR, true, null, true)),
            inserted.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "tags", ColumnType.VARCHAR, null, true).asNullable()
            ),
            inserted.parameters()
        );

        String update = "UPDATE stages SET past_settings = $1 WHERE id = $2 RETURNING *";

        QueryModel updated = analyzer.analyze(
            new Query("UpdateStage", QueryType.ONE, update),
            PARSER.parse(update),
            arraySchema
        );

        assertEquals(
            List.of(
                new QueryParameter(
                    1,
                    "past_settings",
                    ColumnType.ENUM,
                    "stage_setting",
                    true
                ).asNullable(),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            updated.parameters()
        );

        assertEquals(
            new QueryColumn("past_settings", ColumnType.ENUM, true, "stage_setting", true),
            updated.columns().get(3)
        );
    }

    /**
     * An array parameter is a list of its element's Java type, so a placeholder
     * index shared by an array and a value of its element type has no single
     * Java type and is rejected.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "UPDATE stages SET tags = $1 WHERE handle = $1|"
                + "Placeholder $1 has conflicting types: List<String> from 'tags' and String from 'handle'"
                + "; write the same cast at every use, such as $1::<type>,"
                + " or use two placeholders",
            "UPDATE stages SET past_settings = $1 WHERE setting = $1|"
                + "Placeholder $1 has conflicting types: stage_setting[] from 'past_settings' and stage_setting from 'setting'"
                + "; write the same cast at every use, such as $1::<type>,"
                + " or use two placeholders"
        }
    )
    void shouldRejectARepeatedIndexAcrossAnArrayAndItsElement(String sql, String message) {
        Query query = new Query("UpdateStage", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, arraySchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A {@code LIKE} pattern takes the tested column's type, and a list of text
     * is no pattern, so an array column is rejected like any other non-text
     * column.
     */
    @Test
    void shouldRejectLikeOnAnArrayColumn() {
        String sql = "SELECT id FROM stages WHERE tags LIKE $1";

        Query query = new Query("FindStages", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, arraySchema)
        );

        assertEquals(
            "A LIKE pattern placeholder requires a VARCHAR, TEXT, or CITEXT column,"
                + " but tags is VARCHAR[].",
            exception.getMessage()
        );
    }

    /**
     * A reference written with a subscript or a slice projects one element or
     * one range of an array column rather than the column, so it is rejected
     * like any other computed projection, qualified or not.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT tags[1] AS first FROM stages|tags[1]|first",
            "SELECT tags[1:2] AS s FROM stages|tags[1:2]|s",
            "SELECT s.tags[1] FROM stages s|s.tags[1]|<alias>"
        }
    )
    void shouldRejectASubscriptedProjection(String sql, String written, String alias) {
        Query query = new Query("ListStages", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, arraySchema)
        );

        assertEquals(
            "Cannot infer the type of %s in SELECT;"
                .formatted(written)
                + " state it with a cast and an alias, such as (%s)::<type> AS %s"
                    .formatted(written, alias),
            exception.getMessage()
        );
    }

    /**
     * A cast states the type of a subscripted projection, as it states the type
     * of any other computed one: an element cast is a scalar column, and a slice
     * cast of an array type is an array column.
     */
    @Test
    void shouldAnalyzeACastSubscriptedProjection() {
        String element = "SELECT tags[1]::text AS first FROM stages";

        QueryModel elementModel = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, element),
            PARSER.parse(element),
            arraySchema
        );

        assertEquals(
            List.of(new QueryColumn("first", ColumnType.TEXT, true)),
            elementModel.columns()
        );

        String slice = "SELECT tags[1:2]::varchar[] AS s FROM stages";

        QueryModel sliceModel = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, slice),
            PARSER.parse(slice),
            arraySchema
        );

        assertEquals(
            List.of(new QueryColumn("s", ColumnType.VARCHAR, true, null, true)),
            sliceModel.columns()
        );
    }

    /**
     * A subscripted or sliced reference returns an element rather than a column
     * of the write target, so it is rejected like any other computed returned
     * item, aliased or not, naming the cast that states its type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "UPDATE stages SET handle = :h RETURNING tags[1]|tags[1]|<alias>",
            "UPDATE stages SET handle = :h RETURNING tags[1] AS t|tags[1]|t",
            "UPDATE stages SET handle = :h RETURNING tags[1:2]|tags[1:2]|<alias>",
            "UPDATE stages SET handle = :h RETURNING tags[1:2] AS s|tags[1:2]|s"
        }
    )
    void shouldRejectASubscriptedReturningItem(String sql, String written, String alias) {
        Query query = new Query("UpdateStage", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, arraySchema)
        );

        assertEquals(
            ("Cannot infer the type of %s in RETURNING; state it with a cast and an alias,"
                + " such as (%s)::<type> AS %s").formatted(written, written, alias),
            exception.getMessage()
        );
    }

    /**
     * A placeholder written beside a subscripted or sliced reference is not
     * typed from the array column, in any clause that types a placeholder from
     * a column, so it is rejected as untyped wherever a cast does not state its
     * type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM stages WHERE tags[1] = :tag|MANY|:tag|tags[1] = :tag",
            "SELECT id FROM stages WHERE tags[1:2] = :tag|MANY|:tag|tags[1:2] = :tag",
            "SELECT id FROM stages WHERE :tag = tags[1]|MANY|:tag|:tag = tags[1]",
            "SELECT id FROM stages WHERE :tag = tags[1:2]|MANY|:tag|:tag = tags[1:2]",
            "SELECT id FROM stages WHERE tags[1] IN (:a, 'x')|MANY|:a|tags[1] IN (:a, 'x')",
            "SELECT id FROM stages WHERE tags[1:2] IN (:a)|MANY|:a|tags[1:2] IN (:a)",
            "SELECT id FROM stages WHERE tags[1] LIKE :p|MANY|:p|tags[1] LIKE :p",
            "SELECT id FROM stages WHERE scores[1] BETWEEN :a AND 2"
                + "|MANY|:a|scores[1] BETWEEN :a AND 2",
            "SELECT id FROM stages WHERE scores[1:2] BETWEEN :a AND NULL"
                + "|MANY|:a|scores[1:2] BETWEEN :a AND NULL",
            "SELECT id FROM stages WHERE tags[1] = ANY(:xs)|MANY|:xs|tags[1] = ANY(:xs)",
            "SELECT s.id FROM stages s JOIN stages t ON s.tags[1] = :x AND t.id = s.id"
                + "|MANY|:x|s.tags[1] = :x",
            "UPDATE stages SET handle = 'x' WHERE tags[1] = :w|EXEC|:w|tags[1] = :w",
            "DELETE FROM stages WHERE tags[1:2] = :w|EXEC|:w|tags[1:2] = :w",
            "INSERT INTO stages (id, handle) VALUES (:id, 'x')"
                + " ON CONFLICT (id) DO UPDATE SET handle = 'y' WHERE stages.tags[1] = :w"
                + "|EXEC|:w|stages.tags[1] = :w",
            "UPDATE stages SET tags[1] = :l WHERE id = :id|EXEC|:l|SET",
            "UPDATE stages SET tags[1:2] = :l WHERE id = :id|EXEC|:l|SET",
            "INSERT INTO stages (id, tags[1]) VALUES (:id, :l)|EXEC|:l|VALUES"
        }
    )
    void shouldRejectAnUncastPlaceholderBesideASubscriptedColumn(
        String sql,
        QueryType type,
        String placeholder,
        String enclosing
    ) {
        Query query = new Query("FindStages", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, arraySchema)
        );

        assertEquals(
            "Cannot infer the type of %s in %s; state it with a cast, such as %s::<type>"
                .formatted(placeholder, enclosing, placeholder),
            exception.getMessage()
        );
    }

    /**
     * A cast placeholder beside a subscripted reference is typed by its cast
     * and named after its own placeholder, so an indexed one is named after its
     * index and a named one keeps its name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM stages WHERE tags[1] = $1::text|param1|TEXT|false",
            "SELECT id FROM stages WHERE tags[1] = :tag::text|tag|TEXT|false",
            "SELECT id FROM stages WHERE $1::text = tags[1]|param1|TEXT|false",
            "SELECT id FROM stages WHERE tags[1:2] = $1::varchar[]|param1|VARCHAR|true"
        }
    )
    void shouldNameACastPlaceholderBesideASubscriptedColumnAfterItself(
        String sql,
        String name,
        ColumnType type,
        boolean array
    ) {
        QueryModel model = analyzer.analyze(
            new Query("FindStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            arraySchema
        );

        assertEquals(
            List.of(new QueryParameter(1, name, type, null, array)),
            model.parameters()
        );
    }

    /**
     * A cast placeholder written into a subscripted write target is typed by
     * its cast and named after its own placeholder, beside the parameters the
     * unsubscripted columns of the same statement type.
     */
    @Test
    void shouldNameACastPlaceholderOfASubscriptedWriteTargetAfterItself() {
        String update = "UPDATE stages SET tags[1] = $1::text WHERE id = $2";

        QueryModel updated = analyzer.analyze(
            new Query("UpdateStage", QueryType.EXEC, update),
            PARSER.parse(update),
            arraySchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "param1", ColumnType.TEXT),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            updated.parameters()
        );

        String insert = "INSERT INTO stages (id, tags[1]) VALUES ($1, $2::text)";

        QueryModel inserted = analyzer.analyze(
            new Query("CreateStage", QueryType.EXEC, insert),
            PARSER.parse(insert),
            arraySchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "param2", ColumnType.TEXT)
            ),
            inserted.parameters()
        );
    }

    /**
     * A subscripted write target writes into its array column, so that column
     * must exist, as an unsubscripted target must.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "UPDATE stages SET missing[1] = $1::text WHERE id = $2",
            "INSERT INTO stages (id, missing[1]) VALUES ($1, $2::text)"
        }
    )
    void shouldRejectAnUnknownSubscriptedWriteTarget(String sql) {
        Query query = new Query("UpdateStage", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, arraySchema)
        );

        assertEquals(
            "Column not found in table stages: missing",
            exception.getMessage()
        );
    }

    /**
     * A value assigned to a subscripted target that binds no placeholder
     * reaches the database as written, so the statement is analyzed and its
     * executable SQL keeps the subscript.
     */
    @Test
    void shouldAnalyzeALiteralAssignedToASubscriptedColumn() {
        String sql = "UPDATE stages SET tags[1] = 'first' WHERE id = $1";

        QueryModel model = analyzer.analyze(
            new Query("UpdateStage", QueryType.EXEC, sql),
            PARSER.parse(sql),
            arraySchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(
            "UPDATE stages SET tags[1] = 'first' WHERE id = ?",
            model.executableSql()
        );
    }

    /** A repeated index of one enum type shares one generated parameter. */
    @Test
    void shouldAcceptARepeatedIndexOfOneEnumType() {
        String sql = "SELECT id FROM stages WHERE setting = $1 OR setting = $1";

        QueryModel model = analyzer.analyze(
            new Query("ListStages", QueryType.MANY, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "setting", ColumnType.ENUM, "stage_setting")),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    /**
     * An {@code INSERT} value that binds no placeholder contributes no
     * parameter and reaches the database as written, while the placeholders
     * beside it keep their own numbering and textual binding order.
     */
    @Test
    void shouldAnalyzeInsertWithNonBindingValues() {
        String sql = "INSERT INTO users (version, name, id) VALUES ($2, now(), $1)";

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "version", ColumnType.INTEGER)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO users (version, name, id) VALUES (?, now(), ?)",
            model.executableSql()
        );
    }

    /** The same insert written with named placeholders. */
    @Test
    void shouldAnalyzeNamedInsertWithNonBindingValues() {
        String sql = "INSERT INTO users (version, name, id) VALUES (:b, now(), :a)";

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "b", ColumnType.INTEGER),
                new QueryParameter(2, "a", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO users (version, name, id) VALUES (?, now(), ?)",
            model.executableSql()
        );
    }

    /**
     * A {@code VALUES} row written inside parentheses states the same single
     * row, so the insert analyzes to the parameters, binding order, and
     * executable SQL of the row it writes.
     */
    @Test
    void shouldAnalyzeInsertWhoseValuesRowIsParenthesized() {
        String sql = "INSERT INTO users (id, name) (VALUES ($1, $2))";

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO users (id, name) (VALUES (?, ?))",
            model.executableSql()
        );
    }

    /**
     * Each {@code VALUES} row pairs with the column list by position, so a
     * named placeholder repeated across two rows is one parameter bound at both
     * of its textual positions.
     */
    @Test
    void shouldAnalyzeInsertWithSeveralValuesRows() {
        String sql = "INSERT INTO memberships (project_id, user_id)"
            + " VALUES (:projectId, :firstUser), (:projectId, :secondUser)";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "projectId", ColumnType.BIGINT),
                new QueryParameter(2, "firstUser", ColumnType.BIGINT),
                new QueryParameter(3, "secondUser", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 1, 3), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO memberships (project_id, user_id)"
                + " VALUES (?, ?), (?, ?)",
            model.executableSql()
        );
    }

    /**
     * Several rows written with indexed placeholders repeat one index across
     * rows and accept a value that binds none, exactly as a single row does.
     */
    @Test
    void shouldAnalyzeIndexedInsertWithSeveralValuesRows() {
        String sql = "INSERT INTO memberships (project_id, user_id, role)"
            + " VALUES ($1, $2, DEFAULT), ($1, $3, 'owner')";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "project_id", ColumnType.BIGINT),
                new QueryParameter(2, "user_id", ColumnType.BIGINT),
                new QueryParameter(3, "user_id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 1, 3), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO memberships (project_id, user_id, role)"
                + " VALUES (?, ?, DEFAULT), (?, ?, 'owner')",
            model.executableSql()
        );
    }

    /**
     * An insert's {@code SELECT} may omit {@code FROM}, which states one row of
     * values: a placeholder item is typed and named by its target column, while
     * a cast placeholder inside a computed item keeps its own name and the type
     * its cast states.
     */
    @Test
    void shouldAnalyzeInsertSelectWithoutFrom() {
        String sql = "INSERT INTO memberships (project_id, user_id)"
            + " SELECT :projectId, unnest(:userIds::bigint[])";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "projectId", ColumnType.BIGINT),
                new QueryParameter(2, "userIds", ColumnType.BIGINT, null, true)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO memberships (project_id, user_id)"
                + " SELECT ?, unnest(?::bigint[])",
            model.executableSql()
        );
    }

    /**
     * A cast placeholder that is a whole item is typed by its cast and named
     * after the column it is written into, as a cast write value is.
     */
    @Test
    void shouldNameAnInsertSelectCastItemAfterItsTargetColumn() {
        String sql = "INSERT INTO memberships (project_id, user_id) SELECT $1::bigint, $2";

        QueryModel model = analyzer.analyze(
            new Query("CreateMembership", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "project_id", ColumnType.BIGINT),
                new QueryParameter(2, "user_id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A subscripted target writes one element of its array column rather than
     * the column, so its item is not typed from that column and a cast
     * placeholder there is named after its own index.
     */
    @Test
    void shouldNotTypeAnInsertSelectItemOfASubscriptedTarget() {
        String sql = "INSERT INTO memberships (project_id, labels[1]) SELECT $1, $2::text";

        QueryModel model = analyzer.analyze(
            new Query("CreateMembership", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "project_id", ColumnType.BIGINT),
                new QueryParameter(2, "param2", ColumnType.TEXT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * An insert's {@code SELECT} over tables resolves its own sources and types
     * its join condition, {@code WHERE}, and pagination placeholders by the
     * clause rules of a read, while its direct column items only resolve.
     */
    @Test
    void shouldAnalyzeInsertSelectFromATable() {
        String sql = "INSERT INTO memberships (project_id, user_id)"
            + " SELECT i.project_id, i.user_id"
            + " FROM invitations i"
            + " JOIN users u ON u.id = i.user_id AND u.name = :name"
            + " WHERE u.active = :active"
            + " LIMIT :pageSize";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                new QueryParameter(2, "active", ColumnType.BOOLEAN),
                rowCount(3, "pageSize")
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * A wildcard item stands for the columns of its source in order, so it
     * counts as one item per column and types nothing.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "INSERT INTO memberships (project_id, user_id) SELECT * FROM invitations"
                + "|INSERT INTO memberships (project_id, user_id)"
                + " SELECT \"invitations\".\"project_id\", \"invitations\".\"user_id\" FROM invitations",
            "INSERT INTO memberships (project_id, user_id) SELECT i.* FROM invitations i"
                + "|INSERT INTO memberships (project_id, user_id)"
                + " SELECT \"i\".\"project_id\", \"i\".\"user_id\" FROM invitations i"
        }
    )
    void shouldCountOneInsertSelectItemPerWildcardColumn(String sql, String executableSql) {
        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertTrue(model.parameters().isEmpty());
        assertEquals(executableSql, model.executableSql());
    }

    /**
     * A {@code WITH} clause written before the {@code INSERT} is read by the
     * insert's own {@code SELECT}, and its body types its placeholders from its
     * own columns.
     */
    @Test
    void shouldAnalyzeInsertSelectReadingACommonTableExpressionOfTheInsert() {
        String sql = "WITH invited AS (SELECT user_id FROM invitations WHERE user_id = :invitedUser)"
            + " INSERT INTO memberships (project_id, user_id)"
            + " SELECT :projectId, invited.user_id FROM invited";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "invitedUser", ColumnType.BIGINT),
                new QueryParameter(2, "projectId", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A {@code WITH} clause written after the column list belongs to the row
     * source, and is analyzed and read exactly as the insert's own is.
     */
    @Test
    void shouldAnalyzeACommonTableExpressionOfAnInsertSelect() {
        String sql = "INSERT INTO memberships (project_id, user_id)"
            + " WITH invited AS (SELECT user_id FROM invitations WHERE user_id = $1)"
            + " SELECT $2, invited.user_id FROM invited";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "user_id", ColumnType.BIGINT),
                new QueryParameter(2, "project_id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A {@code VALUES} source may declare a {@code WITH} clause of its own,
     * whose body is analyzed for its own placeholders even though no source
     * reads it.
     */
    @Test
    void shouldAnalyzeACommonTableExpressionOfAValuesSource() {
        String sql = "INSERT INTO memberships (project_id, user_id)"
            + " WITH invited AS (SELECT user_id FROM invitations WHERE user_id = :invitedUser)"
            + " VALUES (:projectId, :userId)";

        QueryModel model = analyzer.analyze(
            new Query("CreateMembership", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "invitedUser", ColumnType.BIGINT),
                new QueryParameter(2, "projectId", ColumnType.BIGINT),
                new QueryParameter(3, "userId", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * {@code VALUES} rows written inside parentheses, at any depth, state those
     * same rows, on an {@code :exec} and on a returning insert alike.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "ONE|INSERT INTO memberships (project_id) (VALUES ($1)) RETURNING project_id",
            "EXEC|INSERT INTO memberships (project_id) ((VALUES ($1)))"
        }
    )
    void shouldAnalyzeParenthesizedValuesRowsAtAnyDepth(QueryType type, String sql) {
        QueryModel model = analyzer.analyze(
            new Query("CreateMembership", type, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "project_id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
        assertEquals(sql.replace("$1", "?"), model.executableSql());
    }

    /**
     * A multi-row insert accepts a conflict clause and a bare
     * {@code RETURNING *}, which returns the complete row of the target table.
     */
    @Test
    void shouldAnalyzeSeveralValuesRowsWithConflictAndReturningAllColumns() {
        String sql = "INSERT INTO memberships (project_id, user_id)"
            + " VALUES ($1, $2), ($1, $3)"
            + " ON CONFLICT (project_id, user_id) DO NOTHING"
            + " RETURNING *";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.MANY, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals("memberships", model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("role", ColumnType.VARCHAR, true),
                new QueryColumn("labels", ColumnType.VARCHAR, true, null, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "project_id", ColumnType.BIGINT),
                new QueryParameter(2, "user_id", ColumnType.BIGINT),
                new QueryParameter(3, "user_id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 1, 3), model.bindingParameterIndexes());
    }

    /**
     * An insert's {@code SELECT} accepts a {@code DO UPDATE} action whose
     * predicate placeholder is typed by the predicate rules, and a returned
     * column list, which keeps the query's own result.
     */
    @Test
    void shouldAnalyzeInsertSelectWithConflictUpdateAndReturningColumns() {
        String sql = "INSERT INTO memberships (project_id, user_id)"
            + " SELECT i.project_id, i.user_id FROM invitations i"
            + " ON CONFLICT (project_id, user_id) DO UPDATE"
            + " SET role = :role"
            + " WHERE memberships.user_id = :owner"
            + " RETURNING project_id, user_id";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.MANY, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("project_id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "role", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "owner", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * Every placeholder of an insert binds in the textual order the query
     * writes it, across the insert's {@code WITH} body, the items and
     * {@code WHERE} of its {@code SELECT}, and its conflict clause.
     */
    @Test
    void shouldBindInsertSelectParametersInTextualOrder() {
        String sql = "WITH invited AS (SELECT user_id FROM invitations WHERE user_id = $4)"
            + " INSERT INTO memberships (project_id, user_id)"
            + " SELECT $3, invited.user_id FROM invited"
            + " WHERE invited.user_id = $2"
            + " ON CONFLICT (project_id, user_id) DO UPDATE SET role = $1";

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "role", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "user_id", ColumnType.BIGINT),
                new QueryParameter(3, "project_id", ColumnType.BIGINT),
                new QueryParameter(4, "user_id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(4, 3, 2, 1), model.bindingParameterIndexes());
    }

    /** Each {@code VALUES} row and an insert's {@code SELECT} must write one value per written column. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO memberships (project_id, user_id) VALUES ($1, $2), ($3)",
            "INSERT INTO memberships (project_id) SELECT * FROM invitations"
        }
    )
    void shouldRejectInsertColumnAndValueCountMismatch(String sql) {
        Query query = new Query("CreateMemberships", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, insertSourceSchema)
        );

        assertEquals("INSERT column and value counts must match.", exception.getMessage());
    }

    /**
     * An insert's row source is classified inside its parentheses as a
     * top-level read is, and a set operation there pairs its own branches'
     * columns rather than the written column list, so it is rejected with the
     * subquery rewrite that reads the same rows.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO memberships (project_id, user_id)"
                + " SELECT project_id, user_id FROM invitations"
                + " UNION SELECT project_id, user_id FROM invitations",
            "INSERT INTO memberships (project_id, user_id)"
                + " (SELECT project_id, user_id FROM invitations"
                + " UNION SELECT project_id, user_id FROM invitations)"
        }
    )
    void shouldRejectASetOperationAsAnInsertRowSource(String sql) {
        Query query = new Query("CreateMemberships", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, insertSourceSchema)
        );

        assertEquals(
            "A set operation as the row source of INSERT is not supported;"
                + " select from it as a subquery,"
                + " such as SELECT * FROM (SELECT ... UNION SELECT ...) AS combined.",
            exception.getMessage()
        );
    }

    /**
     * The rewrite the {@code INSERT} diagnostic names is analyzed: the set
     * operation is a subquery source of the insert's {@code SELECT}, whose
     * items pair with the written column list, and a placeholder of one branch
     * is typed by that branch's own {@code WHERE} rules.
     */
    @Test
    void shouldAnalyzeAnInsertSelectFromASetOperationSubquerySource() {
        String sql = """
            INSERT INTO memberships (project_id, user_id)
            SELECT s.project_id, s.user_id
            FROM (SELECT project_id, user_id FROM invitations WHERE project_id = $1
                  UNION
                  SELECT project_id, user_id FROM invitations) s
            """;

        QueryModel model = analyzer.analyze(
            new Query("CreateMemberships", QueryType.EXEC, sql),
            PARSER.parse(sql),
            insertSourceSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "project_id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A direct column item resolves against the sources of the insert's
     * {@code SELECT} alone, which expose neither an unknown column nor the
     * insert's target.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "INSERT INTO memberships (project_id, user_id)"
                + " SELECT project_id, missing FROM invitations"
                + "|Column not found in sources invitations: missing",
            "INSERT INTO memberships (project_id, user_id)"
                + " SELECT memberships.project_id, user_id FROM invitations"
                + "|Unknown source qualifier in query: memberships;"
                + " the sources are invitations"
        }
    )
    void shouldRejectAnInsertSelectItemOutsideItsSources(String sql, String message) {
        Query query = new Query("CreateMemberships", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, insertSourceSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A returning insert accepts non-binding values without changing the
     * columns it returns.
     */
    @Test
    void shouldAnalyzeReturningInsertWithNonBindingValues() {
        String sql = """
            INSERT INTO users (id, version, name, updated_at)
            VALUES ($1, DEFAULT, 'anon', now())
            RETURNING id, name""";

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());

        assertEquals(
            """
                INSERT INTO users (id, version, name, updated_at)
                VALUES (?, DEFAULT, 'anon', now())
                RETURNING id, name""",
            model.executableSql()
        );
    }

    /**
     * Non-binding assignments of every listed form are accepted, and the
     * assignment placeholder still binds before the predicate placeholder.
     */
    @Test
    void shouldAnalyzeUpdateWithNonBindingAssignments() {
        String sql = """
            UPDATE users
            SET nickname = $2,
                version = version + 1,
                updated_at = now(),
                name = 'anon',
                active = DEFAULT,
                bio = NULL
            WHERE id = $1""";

        QueryModel model = analyzer.analyze(
            new Query("TouchUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());

        assertEquals(
            """
                UPDATE users
                SET nickname = ?,
                    version = version + 1,
                    updated_at = now(),
                    name = 'anon',
                    active = DEFAULT,
                    bio = NULL
                WHERE id = ?""",
            model.executableSql()
        );
    }

    /** A write whose every value binds nothing has no parameter at all. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id, version, updated_at) VALUES (DEFAULT, 1, now())",
            "UPDATE users SET version = version + 1, updated_at = now()"
        }
    )
    void shouldAnalyzeWriteWithoutAnyPlaceholder(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("TouchUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertTrue(model.parameters().isEmpty());
        assertTrue(model.bindingParameterIndexes().isEmpty());
        assertEquals(sql, model.executableSql());
    }

    /**
     * Nothing binds a non-binding value, so its target column's type need not
     * be mapped.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id, tags) VALUES ($1, DEFAULT)",
            "UPDATE users SET tags = NULL WHERE id = $1"
        }
    )
    void shouldAnalyzeNonBindingValueOnAnUnsupportedTypeColumn(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ClearTags", QueryType.EXEC, sql),
            PARSER.parse(sql),
            unsupportedTypeSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /** The target column of a non-binding value must exist in the table. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id, missing) VALUES ($1, now())",
            "UPDATE users SET missing = now() WHERE id = $1"
        }
    )
    void shouldRejectAnUnknownNonBindingTargetColumn(String sql) {
        Query query = new Query("TouchUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, writeSchema)
        );

        assertEquals(
            "Column not found in table users: missing",
            exception.getMessage()
        );
    }

    /**
     * A write value that contains a placeholder without being one leaves that
     * placeholder untyped, which is rejected naming the value expression it
     * stands in.
     */
    @Test
    void shouldRejectAPlaceholderInsideAnInsertValue() {
        String sql = "INSERT INTO users (id, name) VALUES ($1, $2 || 'x')";

        Query query = new Query("CreateUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, writeSchema)
        );

        assertEquals(
            "Cannot infer the type of $2 in $2 || 'x';"
                + " state it with a cast, such as $2::<type>",
            exception.getMessage()
        );
    }

    @Test
    void shouldRejectAPlaceholderInsideAnUpdateAssignment() {
        String sql = "UPDATE users SET name = :n || name WHERE id = :id";

        Query query = new Query("TouchUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, writeSchema)
        );

        assertEquals(
            "Cannot infer the type of :n in :n || name;"
                + " state it with a cast, such as :n::<type>",
            exception.getMessage()
        );
    }

    /**
     * An assigned placeholder written as an operand of {@code +}, {@code -},
     * {@code *}, or {@code /} beside a column of one of the numeric types takes
     * that column's type, on either side of the operator.
     */
    @Test
    void shouldTypeAnAssignedPlaceholderFromTheNumericColumnBesideIt() {
        String sql = """
            UPDATE users
            SET score = score + :a,
                visits = :b + visits,
                id = id - :c,
                balance = :d * balance,
                ratio = ratio / :e,
                weight = :f + weight
            WHERE name = :name""";

        QueryModel model = analyzer.analyze(
            new Query("TouchUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            aggregateSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "a", ColumnType.SMALLINT),
                new QueryParameter(2, "b", ColumnType.INTEGER),
                new QueryParameter(3, "c", ColumnType.BIGINT),
                new QueryParameter(4, "d", ColumnType.DECIMAL),
                new QueryParameter(5, "e", ColumnType.REAL),
                new QueryParameter(6, "f", ColumnType.DOUBLE_PRECISION),
                new QueryParameter(7, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7), model.bindingParameterIndexes());
    }

    /**
     * An indexed assigned placeholder is named after the column that types it,
     * and the occurrence reaches the database as a bare {@code ?}.
     */
    @Test
    void shouldNameAnIndexedAssignedPlaceholderAfterItsNumericColumn() {
        String sql = "UPDATE users SET version = version + $1 WHERE id = $2";

        QueryModel model = analyzer.analyze(
            new Query("TouchUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "version", ColumnType.INTEGER),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "UPDATE users SET version = version + ? WHERE id = ?",
            model.executableSql()
        );
    }

    /** A cast placeholder in arithmetic keeps stating its own type. */
    @Test
    void shouldKeepTheCastTypeOfAnAssignedPlaceholderInArithmetic() {
        String sql = "UPDATE users SET version = version + :n::int WHERE id = :id";

        QueryModel model = analyzer.analyze(
            new Query("TouchUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "n", ColumnType.INTEGER),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    /**
     * Arithmetic types a placeholder only from a numeric column, so a date,
     * time, or interval column beside it leaves it untyped.
     */
    @ParameterizedTest
    @CsvSource(
        {
            "UPDATE durations SET age = age + :d, age + :d",
            "UPDATE durations SET created_at = created_at + :d, created_at + :d"
        }
    )
    void shouldRejectAnArithmeticPlaceholderBesideATemporalColumn(String sql, String value) {
        Query query = new Query("TouchDurations", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, intervalSchema)
        );

        assertEquals(
            "Cannot infer the type of :d in " + value
                + "; state it with a cast, such as :d::<type>",
            exception.getMessage()
        );
    }

    /** A column the parser recorded without a mapped type types nothing. */
    @Test
    void shouldRejectAnArithmeticPlaceholderBesideAnUnmappedColumn() {
        String sql = "UPDATE contacts SET amount = amount + :d";

        Query query = new Query("TouchContacts", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, domainSchema)
        );

        assertEquals(
            "Cannot infer the type of :d in amount + :d;"
                + " state it with a cast, such as :d::<type>",
            exception.getMessage()
        );
    }

    /** An assignment that sets a row of columns at once stays rejected. */
    @Test
    void shouldRejectExcludedWriteValueForm() {
        String sql = "UPDATE users SET (name, active) = ('a', true)";

        Query query = new Query("TouchUsers", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, writeSchema)
        );

        assertEquals(
            "UPDATE assignments must set one column at a time.",
            exception.getMessage()
        );
    }

    /**
     * A {@code DO UPDATE} action assigns its columns as an {@code UPDATE} does:
     * {@code EXCLUDED.column} and a computed value bind nothing, while the
     * assigned placeholder binds after the {@code VALUES} placeholders, in the
     * textual order the query writes them.
     */
    @Test
    void shouldAnalyzeUpsertThatUpdatesOnConflict() {
        String sql = """
            INSERT INTO users (id, name)
            VALUES ($1, $2)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name,
                active = $3,
                version = users.version + 1,
                updated_at = now()""";

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "active", ColumnType.BOOLEAN).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());

        assertEquals(
            """
                INSERT INTO users (id, name)
                VALUES (?, ?)
                ON CONFLICT (id) DO UPDATE
                SET name = EXCLUDED.name,
                    active = ?,
                    version = users.version + 1,
                    updated_at = now()""",
            model.executableSql()
        );
    }

    /** The same upsert returns the row the action wrote. */
    @Test
    void shouldAnalyzeReturningUpsertThatUpdatesOnConflict() {
        String sql = """
            INSERT INTO users (id, name)
            VALUES ($1, $2)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name,
                active = $3,
                version = users.version + 1,
                updated_at = now()
            RETURNING id""";

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "active", ColumnType.BOOLEAN).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * An undelimited name matches in any letter case, and the generated names
     * keep the spelling of the query and of the schema.
     */
    @Test
    void shouldAnalyzeAWriteWhoseNamesDifferInLetterCase() {
        String sql = "UPDATE Users SET Name = $1 WHERE ID = $2";

        QueryModel model = analyzer.analyze(
            new Query("RenameUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals("Users", model.table());
        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    /**
     * A named upsert numbers its parameters by first occurrence, so a name
     * repeated by the action binds the parameter the {@code VALUES} row
     * introduced, and a cast placeholder inside an assigned expression is typed
     * by its cast.
     */
    @Test
    void shouldAnalyzeNamedUpsertThatUpdatesOnConflict() {
        String sql = """
            INSERT INTO users (id, name)
            VALUES (:id, :name)
            ON CONFLICT (id) DO UPDATE
            SET name = :name,
                bio = COALESCE(:bio::text, users.bio)""";

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "bio", ColumnType.TEXT).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * A {@code DO NOTHING} action binds nothing, so the insert keeps exactly
     * the parameters of its {@code VALUES} row, and a quoted target column
     * resolves by its unquoted name.
     */
    @Test
    void shouldAnalyzeUpsertThatDoesNothingOnConflict() {
        String sql = "INSERT INTO users (id, name) VALUES ($1, $2) ON CONFLICT (\"id\", name) DO NOTHING";

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO users (id, name) VALUES (?, ?) ON CONFLICT (\"id\", name) DO NOTHING",
            model.executableSql()
        );
    }

    /** A returning upsert that does nothing still returns one complete row. */
    @Test
    void shouldResolveRowTableForUpsertThatDoesNothingOnConflict() {
        String sql = "INSERT INTO users (id, name) VALUES ($1, $2) ON CONFLICT (id) DO NOTHING RETURNING *";

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.OPTIONAL, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals("users", model.rowTable());

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            model.parameters()
        );
    }

    /**
     * A {@code DO NOTHING} action decides the conflict by itself, so an insert
     * may omit the conflict target and still bind exactly the parameters of its
     * {@code VALUES} row, on an {@code :exec} and on a returning insert alike.
     */
    @Test
    void shouldAnalyzeUpsertWithoutAConflictTarget() {
        List<QueryParameter> parameters = List.of(
            new QueryParameter(1, "id", ColumnType.BIGINT),
            new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
        );

        QueryModel model = analyzeConflict(QueryType.EXEC, "ON CONFLICT DO NOTHING");

        assertEquals(parameters, model.parameters());
        assertEquals(List.of(1, 2), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO users (id, name) VALUES (?, ?) ON CONFLICT DO NOTHING",
            model.executableSql()
        );

        QueryModel returning = analyzeConflict(
            QueryType.OPTIONAL,
            "ON CONFLICT DO NOTHING RETURNING id"
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            returning.columns()
        );

        assertEquals(parameters, returning.parameters());
        assertEquals(List.of(1, 2), returning.bindingParameterIndexes());
    }

    /**
     * A named constraint names the conflict PostgreSQL resolves, as the unique
     * index a column-name target matches is also resolved there, so sqlcj
     * accepts it with either action and analyzes only what the action writes.
     */
    @Test
    void shouldAnalyzeUpsertOnANamedConstraint() {
        List<QueryParameter> parameters = List.of(
            new QueryParameter(1, "id", ColumnType.BIGINT),
            new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
        );

        for (QueryType type : List.of(QueryType.EXEC, QueryType.OPTIONAL)) {
            String returning = type == QueryType.EXEC ? "" : " RETURNING id";

            QueryModel doNothing = analyzeConflict(
                type,
                "ON CONFLICT ON CONSTRAINT users_pkey DO NOTHING" + returning
            );

            assertEquals(parameters, doNothing.parameters());
            assertEquals(List.of(1, 2), doNothing.bindingParameterIndexes());

            QueryModel doUpdate = analyzeConflict(
                type,
                "ON CONFLICT ON CONSTRAINT users_pkey DO UPDATE"
                    + " SET name = EXCLUDED.name, active = $3" + returning
            );

            assertEquals(
                List.of(
                    new QueryParameter(1, "id", ColumnType.BIGINT),
                    new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                    new QueryParameter(3, "active", ColumnType.BOOLEAN).asNullable()
                ),
                doUpdate.parameters()
            );

            assertEquals(List.of(1, 2, 3), doUpdate.bindingParameterIndexes());
        }
    }

    /**
     * A conflict-target predicate selects the partial unique index PostgreSQL
     * matches, and reads the inserted table alone, so a placeholder compared
     * with one of its columns is typed by the {@code WHERE} rules. A predicate
     * that compares nothing with a placeholder binds nothing of its own.
     */
    @Test
    void shouldAnalyzeAPlaceholderInAConflictTargetPredicate() {
        QueryModel model = analyzeConflict(
            QueryType.EXEC,
            "ON CONFLICT (name) WHERE active = $3 DO NOTHING"
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "active", ColumnType.BOOLEAN)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());

        assertEquals(
            "INSERT INTO users (id, name) VALUES (?, ?)"
                + " ON CONFLICT (name) WHERE active = ? DO NOTHING",
            model.executableSql()
        );

        QueryModel bare = analyzeConflict(
            QueryType.EXEC,
            "ON CONFLICT (name) WHERE active DO NOTHING"
        );

        assertEquals(List.of(1, 2), bare.bindingParameterIndexes());
    }

    /** A named target-predicate placeholder keeps the name it is written with. */
    @Test
    void shouldAnalyzeANamedPlaceholderInAConflictTargetPredicate() {
        String sql = "INSERT INTO users (id, name) VALUES (:id, :name)"
            + " ON CONFLICT (name) WHERE active = :flag DO NOTHING";

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "flag", ColumnType.BOOLEAN)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * A {@code DO UPDATE ... WHERE} predicate reads both the stored row and the
     * proposed {@code EXCLUDED} row, so a qualified column of either one types
     * the placeholder it is compared with.
     */
    @Test
    void shouldAnalyzePlaceholdersInAConflictUpdatePredicate() {
        QueryModel model = analyzeConflict(
            QueryType.EXEC,
            "ON CONFLICT (id) DO UPDATE SET name = $3"
                + " WHERE users.version < $4 AND EXCLUDED.nickname <> $5"
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(4, "version", ColumnType.INTEGER),
                new QueryParameter(5, "nickname", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3, 4, 5), model.bindingParameterIndexes());
    }

    /**
     * The inserted table exposes its alias to a conflict predicate, as a read
     * source exposes its own.
     */
    @Test
    void shouldAnalyzeAConflictUpdatePredicateThroughTheInsertedTableAlias() {
        String sql = """
            INSERT INTO users AS u (id, name)
            VALUES ($1, $2)
            ON CONFLICT (id) DO UPDATE
            SET name = EXCLUDED.name
            WHERE u.version < $3""";

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "version", ColumnType.INTEGER)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * Both conflict predicates bind in the textual order the query writes them,
     * so a target predicate binds before the {@code DO UPDATE} assignments it
     * is written before.
     */
    @Test
    void shouldBindConflictPredicatesInTextualOrder() {
        QueryModel model = analyzeConflict(
            QueryType.EXEC,
            "ON CONFLICT (name) WHERE active = $5 DO UPDATE"
                + " SET bio = $3 WHERE users.version < $4"
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "bio", ColumnType.TEXT).asNullable(),
                new QueryParameter(4, "version", ColumnType.INTEGER),
                new QueryParameter(5, "active", ColumnType.BOOLEAN)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 5, 3, 4), model.bindingParameterIndexes());
    }

    /**
     * Each conflict predicate resolves a placeholder's column against its own
     * scope: the inserted table and {@code EXCLUDED} both carry the columns a
     * {@code DO UPDATE ... WHERE} predicate reads, so an unqualified one is
     * ambiguous, while a target predicate reads the inserted table alone.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name WHERE version = $3|"
                + "Ambiguous column reference 'version' in sources: users, EXCLUDED",
            "ON CONFLICT (name) WHERE EXCLUDED.active = $3 DO NOTHING|"
                + "Unknown source qualifier in query: EXCLUDED; the sources are users"
        }
    )
    void shouldRejectAConflictPredicateColumnOutsideItsScope(
        String conflictClause,
        String message
    ) {
        String insert = "INSERT INTO users (id, name) VALUES ($1, $2) " + conflictClause;

        assertEquals(
            message,
            conflictRejection(IllegalArgumentException.class, QueryType.EXEC, insert)
                .getMessage()
        );

        assertEquals(
            message,
            conflictRejection(
                IllegalArgumentException.class,
                QueryType.ONE,
                insert + " RETURNING id"
            ).getMessage()
        );
    }

    /**
     * A conflict target element that is an expression or carries a collation or
     * an operator class decides the conflict by something the analyzed model
     * does not describe.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ON CONFLICT (lower(name)) DO NOTHING",
            "ON CONFLICT (name COLLATE \"C\") DO NOTHING",
            "ON CONFLICT (name text_pattern_ops) DO NOTHING"
        }
    )
    void shouldRejectAConflictTargetThatIsNotColumnNames(String conflictClause) {
        assertConflictRejection(
            conflictClause,
            "ON CONFLICT requires a target of column names, such as ON CONFLICT (id)."
        );
    }

    /** The remaining conflict forms outside the subset and their messages. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "ON CONFLICT DO UPDATE SET name = EXCLUDED.name|"
                + "ON CONFLICT DO UPDATE requires a conflict target, such as"
                + " ON CONFLICT (id) or ON CONFLICT ON CONSTRAINT name.",
            "ON CONFLICT (id) DO UPDATE SET (name, active) = ('a', TRUE)|"
                + "UPDATE assignments must set one column at a time."
        }
    )
    void shouldRejectExcludedConflictForm(String conflictClause, String message) {
        assertConflictRejection(conflictClause, message);
    }

    /**
     * Asserts that one conflict clause is rejected with the same message on an
     * {@code :exec} insert and on a returning insert.
     */
    private void assertConflictRejection(String conflictClause, String message) {
        String insert = "INSERT INTO users (id, name) VALUES ($1, $2) " + conflictClause;

        assertEquals(message, conflictRejection(QueryType.EXEC, insert).getMessage());

        assertEquals(
            message,
            conflictRejection(QueryType.ONE, insert + " RETURNING id").getMessage()
        );
    }

    /** Analyzes one conflict clause on an insert of the write schema. */
    private QueryModel analyzeConflict(QueryType type, String conflictClause) {
        String sql = "INSERT INTO users (id, name) VALUES ($1, $2) " + conflictClause;

        return analyzer.analyze(
            new Query("UpsertUser", type, sql),
            PARSER.parse(sql),
            writeSchema
        );
    }

    private UnsupportedOperationException conflictRejection(QueryType type, String sql) {
        return conflictRejection(UnsupportedOperationException.class, type, sql);
    }

    private <T extends Throwable> T conflictRejection(
        Class<T> exceptionType,
        QueryType type,
        String sql
    ) {
        Query query = new Query("UpsertUser", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        return assertThrows(
            exceptionType,
            () -> analyzer.analyze(query, parsedSql, writeSchema)
        );
    }

    /**
     * A {@code DO UPDATE} value reads both the stored row and {@code EXCLUDED},
     * so an unqualified column written beside a placeholder is rejected as
     * ambiguous.
     */
    @Test
    void shouldRejectAnAmbiguousColumnInsideAConflictUpdateValue() {
        String sql = """
            INSERT INTO users (id, name)
            VALUES ($1, $2)
            ON CONFLICT (id) DO UPDATE SET version = version + $3""";

        Query query = new Query("UpsertUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, writeSchema)
        );

        assertEquals(
            "Ambiguous column reference 'version' in sources: users, EXCLUDED",
            exception.getMessage()
        );
    }

    /**
     * A {@code DO UPDATE} assignment reads both the stored row and the proposed
     * one, so a placeholder written beside a qualified numeric column of either
     * one takes that column's type, after the {@code VALUES} parameters.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id, name) VALUES ($1, $2)"
                + " ON CONFLICT (id) DO UPDATE SET version = users.version + $3",
            "INSERT INTO users (id, name) VALUES ($1, $2)"
                + " ON CONFLICT (id) DO UPDATE SET version = EXCLUDED.version + $3"
        }
    )
    void shouldTypeAnArithmeticPlaceholderInAConflictUpdateValue(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            writeSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "version", ColumnType.INTEGER)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * A target column, an assigned column, and a column read from
     * {@code EXCLUDED} must each exist in the inserted table.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id) VALUES ($1) ON CONFLICT (missing) DO NOTHING",
            "INSERT INTO users (id) VALUES ($1) ON CONFLICT (id) DO UPDATE SET missing = 'a'",
            "INSERT INTO users (id) VALUES ($1) ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.missing"
        }
    )
    void shouldRejectAnUnknownConflictColumn(String sql) {
        Query query = new Query("UpsertUser", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, writeSchema)
        );

        assertEquals(
            "Column not found in table users: missing",
            exception.getMessage()
        );
    }

    /**
     * A placeholder that is the argument of {@code = ANY} is one list of the
     * compared column's type, named after that column and bound at its own
     * {@code ?} position, however the operator and the column are spelled. The
     * rest of the statement, including the operator, reaches JDBC as written.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT id FROM users WHERE id = ANY($1)",
            "SELECT id FROM users WHERE id = any($1)",
            "SELECT u.id FROM users u WHERE u.id = ANY($1)"
        }
    )
    void shouldResolveListParameterOfAnyFromItsComparedColumn(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            anyListSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT, null, true)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
        assertEquals(sql.replace("$1", "?"), model.executableSql());
    }

    /**
     * A named list placeholder keeps its own name, and one name used by two
     * list predicates is one parameter bound at both of its positions.
     */
    @Test
    void shouldResolveNamedListParameterOfAnyAtEveryOccurrence() {
        String sql = "SELECT id FROM users WHERE id = ANY(:ids) OR parent_id = ANY(:ids)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            anyListSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "ids", ColumnType.BIGINT, null, true)),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    /**
     * A list parameter carries its column's enum type and blank-padded
     * spelling, so that generation binds the labels of an enum list and the
     * {@code bpchar} elements of a blank-padded character list.
     */
    @Test
    void shouldCarryTheEnumTypeAndBlankPaddingOfAListParameterOfAny() {
        String sql = "SELECT id FROM users WHERE role = ANY($1) OR code = ANY($2)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            anyListSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "role", ColumnType.ENUM, "user_role", true),
                new QueryParameter(2, "code", ColumnType.VARCHAR, null, true, true)
            ),
            model.parameters()
        );
    }

    /**
     * The {@code WHERE} clause of a write analyzes a list predicate as a read
     * does, so the written value is bound before the list it selects rows by.
     */
    @Test
    void shouldResolveListParameterOfAnyInWrites() {
        String delete = "DELETE FROM users WHERE id = ANY($1)";

        QueryModel deleted = analyzer.analyze(
            new Query("DeleteUsers", QueryType.EXEC, delete),
            PARSER.parse(delete),
            anyListSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT, null, true)),
            deleted.parameters()
        );

        assertEquals(List.of(1), deleted.bindingParameterIndexes());

        String update = "UPDATE users SET name = $1 WHERE id = ANY($2)";

        QueryModel updated = analyzer.analyze(
            new Query("RenameUsers", QueryType.EXEC, update),
            PARSER.parse(update),
            anyListSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "id", ColumnType.BIGINT, null, true)
            ),
            updated.parameters()
        );

        assertEquals(List.of(1, 2), updated.bindingParameterIndexes());
    }

    /**
     * A cast that is the direct argument of {@code = ANY} states its own type
     * and keeps the compared column's name, as a cast beside a compared column
     * does, while a named one keeps its own name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users WHERE id = ANY($1::bigint[])|id",
            "SELECT id FROM users WHERE id = ANY(CAST($1 AS bigint[]))|id",
            "SELECT id FROM users WHERE id = ANY(:ids::bigint[])|ids"
        }
    )
    void shouldNameTheCastArgumentOfAnyAfterItsComparedColumn(String sql, String name) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            anyListSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, name, ColumnType.BIGINT, null, true)),
            model.parameters()
        );
    }

    /**
     * A cast placeholder under an operator that is not the list predicate is
     * named after its own placeholder, as any other unnamed cast is.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users WHERE id <> ANY($1::bigint[])|BIGINT",
            "SELECT id FROM users WHERE tags && $1::varchar[]|VARCHAR"
        }
    )
    void shouldNameACastArgumentOutsideTheListPredicateAfterItsPlaceholder(
        String sql,
        ColumnType type
    ) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            anyListSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "param1", type, null, true)),
            model.parameters()
        );
    }

    /**
     * A list parameter takes the compared column's type as its element type, so
     * a column sqlcj binds no array of is rejected: an array column, whose own
     * values are not elements of its type, and a {@code BYTEA}, {@code JSON},
     * or {@code JSONB} column, which has no array element binding.
     */
    @ParameterizedTest
    @CsvSource(
        {
            "tags, VARCHAR[]",
            "avatar, BYTEA",
            "payload, JSON",
            "document, JSONB"
        }
    )
    void shouldRejectAListParameterOfAColumnWithoutAnArrayBinding(
        String column,
        String type
    ) {
        String sql = "SELECT id FROM users WHERE %s = ANY($1)".formatted(column);

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, anyListSchema)
        );

        assertEquals(
            ("An = ANY placeholder requires a non-array column of a type other than BYTEA, "
                + "JSON, and JSONB, but %s is %s.").formatted(column, type),
            exception.getMessage()
        );
    }

    /**
     * Only the exact list-predicate shape binds a list, so another operator,
     * another quantifier, and an argument that is not one placeholder leave
     * their placeholders untyped, each rejected naming the expression it stands
     * in.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users WHERE id <> ANY($1)|id <> ANY($1)",
            "SELECT id FROM users WHERE id = ANY(ARRAY[$1])|ARRAY[$1]"
        }
    )
    void shouldRejectAPlaceholderOutsideTheListPredicateShape(String sql, String enclosing) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, anyListSchema)
        );

        assertEquals(
            "Cannot infer the type of $1 in %s; state it with a cast, such as $1::<type>"
                .formatted(enclosing),
            exception.getMessage()
        );
    }

    /**
     * A list and a value of its element type are two Java types, so one name
     * used as both has no single type and is rejected.
     */
    @Test
    void shouldRejectANameUsedAsBothAListAndItsElement() {
        String sql = "SELECT id FROM users WHERE id = ANY(:ids) OR id = :ids";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, anyListSchema)
        );

        assertEquals(
            "Placeholder :ids has conflicting types: List<Long> and Long"
                + "; write the same cast at every use, such as :ids::<type>,"
                + " or use two placeholders",
            exception.getMessage()
        );
    }

    /**
     * sqlcj models one namespace, so an unqualified and a
     * {@code public}-qualified query source are the same table and analyze
     * alike. The qualifier is matched without its SQL identifier delimiters and
     * case-insensitively.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "users",
            "public.users",
            "\"public\".\"users\"",
            "PUBLIC.users"
        }
    )
    void shouldResolveAPublicQualifiedSource(String declaredName) {
        String sql = "SELECT id, name FROM %s WHERE id = $1".formatted(declaredName);

        QueryModel model = analyzer.analyze(
            new Query("GetUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /**
     * A source qualified with a schema other than the one its query group
     * models names a table that group models nowhere, so it states the schema
     * it belongs to, the schema the group models, and the setting that would
     * model the named schema instead, rather than resolving to the modeled
     * table of the same unqualified name, in every query that names a table.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "MANY|SELECT id FROM reporting.users",
            "MANY|SELECT u.id FROM users u JOIN reporting.profiles p ON p.user_id = u.id",
            "MANY|SELECT u.id FROM users u LEFT JOIN reporting.profiles p ON p.user_id = u.id",
            "EXEC|INSERT INTO reporting.users (name) VALUES ($1)",
            "EXEC|UPDATE reporting.users SET name = $1 WHERE id = $2",
            "EXEC|DELETE FROM reporting.users WHERE id = $1"
        }
    )
    void shouldRejectASourceOfAnotherSchema(QueryType type, String sql) {
        Query query = new Query("TouchUsers", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "reporting.%s belongs to schema reporting, ".formatted(
                sql.contains("profiles")
                    ? "profiles"
                    : "users"
            )
                + "which this query group does not model; it models schema public. "
                + "Set sql[].namespace to reporting to model that schema instead.",
            exception.getMessage()
        );
    }

    /**
     * An array constructor holds expressions rather than a slice, so each cast
     * placeholder a constructor writes is a parameter of the type its cast
     * states, in the order the constructor writes them, in a list predicate's
     * constructor, beside an array operator, and in the rows of a
     * multidimensional constructor alike.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id FROM users WHERE id = ANY(ARRAY[:a::bigint, :b::bigint])|a|b",
            "SELECT id FROM users WHERE ARRAY[:a::bigint] && ARRAY[:b::bigint]|a|b"
        }
    )
    void shouldResolveCastPlaceholdersOfAnArrayConstructor(String sql, String first, String second) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);

        QueryModel model = analyzer.analyze(query, PARSER.parse(sql), schema);

        assertEquals(
            List.of(
                new QueryParameter(1, first, ColumnType.BIGINT),
                new QueryParameter(2, second, ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A query group that models a schema of its own resolves a source and a
     * cast type there, named unqualified as the query's own service writes it
     * and qualified with the modeled schema alike.
     */
    @ParameterizedTest
    @ValueSource(strings = { "", "billing." })
    void shouldResolveASourceAndACastTypeOfTheConfiguredNamespace(String qualifier) {
        String sql = """
            SELECT id, state
            FROM %1$sinvoices
            WHERE state = $1::%1$sinvoice_state""".formatted(qualifier);

        Query query = new Query("ListInvoices", QueryType.MANY, sql);

        QueryModel model = analyzer.analyze(query, PARSER.parse(sql), billingSchema);

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("state", ColumnType.ENUM, false, "invoice_state")
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "state", ColumnType.ENUM, "invoice_state")),
            model.parameters()
        );
    }

    /**
     * {@code public} is a schema like any other: a source of it in a group that
     * models {@code billing} states the schema it belongs to, the schema the
     * group models, and the setting that would model {@code public} instead.
     */
    @Test
    void shouldRejectAPublicSourceUnderAConfiguredNamespace() {
        String sql = "SELECT id FROM public.invoices";

        Query query = new Query("ListInvoices", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, billingSchema)
        );

        assertEquals(
            "public.invoices belongs to schema public, "
                + "which this query group does not model; it models schema billing. "
                + "Set sql[].namespace to public to model that schema instead.",
            exception.getMessage()
        );
    }

    /**
     * A source that names a view or a materialized view the schema records
     * reads that view, in every position a source is resolved: a {@code FROM},
     * a {@code JOIN}, a {@code LEFT JOIN}, a subquery source, a {@code WITH}
     * body, the {@code SELECT} of an {@code INSERT}, an {@code UPDATE ... FROM}
     * and a {@code DELETE ... USING}. A view's columns are those of its own
     * defining query, analyzed against the schema recorded with it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id, name FROM active_users",
            "SELECT id, name FROM public.active_users",
            "SELECT a.id, a.name FROM active_users a",
            "SELECT a.id, a.name FROM public.active_users AS a",
            "SELECT u.id, a.name FROM users u JOIN active_users a ON a.id = u.id",
            "SELECT s.id, s.name FROM (SELECT id, name FROM active_users) s",
            "WITH recent AS (SELECT id, name FROM active_users) SELECT id, name FROM recent"
        }
    )
    void shouldResolveAViewSource(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListActiveUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertNull(model.rowTable(), "a view contributes no shared row record");
    }

    /**
     * A {@code LEFT JOIN} of a view reads every column it exposes as a column
     * that may be absent, as it reads a null-extended table.
     */
    @Test
    void shouldReadALeftJoinedViewAsNullable() {
        String sql = "SELECT u.id, a.id AS active_id, a.name FROM users u"
            + " LEFT JOIN active_users a ON a.id = u.id";

        QueryModel model = analyzer.analyze(
            new Query("ListUsersWithActive", QueryType.MANY, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("active_id", ColumnType.BIGINT, true),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /** A materialized view is read exactly as a view is. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT total FROM user_totals",
            "SELECT t.total FROM user_totals t",
            "SELECT t.total FROM users u JOIN user_totals t ON t.total = u.id"
        }
    )
    void shouldResolveAMaterializedViewSource(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("CountUsers", QueryType.ONE, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals(
            List.of(new QueryColumn("total", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertNull(model.rowTable());
    }

    /**
     * A read of one non-null column of a view resolves that one column, which
     * a generated query returns the value of (D-P), and no row record (D-I).
     */
    @Test
    void shouldResolveOneNonNullViewColumn() {
        String sql = "SELECT id FROM active_users WHERE id = $1";

        QueryModel model = analyzer.analyze(
            new Query("GetActiveUserId", QueryType.OPTIONAL, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertNull(model.rowTable());
    }

    /**
     * A wildcard of a view, bare or qualified, expands into this query's own
     * result columns, as it does for a common table expression, and a column
     * added to an underlying table after the view was created is none of them,
     * because PostgreSQL fixed the view's columns when it was created.
     */
    @ParameterizedTest
    @ValueSource(strings = { "SELECT * FROM star_users", "SELECT s.* FROM star_users s" })
    void shouldExpandAWildcardOfAViewWithoutAColumnAddedLater(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListStarUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns(),
            "the email column added after the view was created is no column of it"
        );

        assertNull(model.rowTable());
    }

    /**
     * A column list written after a view's name renames its leading columns,
     * as a column list on a {@code WITH} name does, and a view over such a view
     * reads the renamed columns from its own recorded schema.
     */
    @Test
    void shouldRenameTheColumnsAViewListsAfterItsName() {
        String sql = "SELECT ident, label FROM listed";

        assertEquals(
            List.of(
                new QueryColumn("ident", ColumnType.BIGINT, false),
                new QueryColumn("label", ColumnType.VARCHAR, true)
            ),
            analyzer.analyze(
                new Query("ListListed", QueryType.MANY, sql),
                PARSER.parse(sql),
                viewSchema
            )
                .columns()
        );

        String overView = "SELECT ident, label FROM over_view";

        assertEquals(
            List.of(
                new QueryColumn("ident", ColumnType.BIGINT, false),
                new QueryColumn("label", ColumnType.VARCHAR, true)
            ),
            analyzer.analyze(
                new Query("ListOverView", QueryType.MANY, overView),
                PARSER.parse(overView),
                viewSchema
            )
                .columns()
        );
    }

    /**
     * A write reads a view like any other source: an {@code INSERT ... SELECT},
     * an {@code UPDATE ... FROM}, and a {@code DELETE ... USING} each resolve
     * their columns and type their placeholders through it.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id, name) SELECT id, name FROM active_users",
            "UPDATE users SET name = $1 FROM active_users a WHERE a.id = users.id",
            "DELETE FROM users USING active_users a WHERE a.id = users.id"
        }
    )
    void shouldReadAViewSourceOfAWrite(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("TouchUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals("users", model.table());
    }

    /**
     * A write whose target names a view or a materialized view states its kind
     * and the table to write to instead, on an {@code INSERT}, an
     * {@code UPDATE}, and a {@code DELETE} alike. The name is the query's own,
     * without its SQL identifier delimiters and without the modeled schema
     * qualifier.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "INSERT INTO active_users (name) VALUES ($1)|active_users|view",
            "INSERT INTO public.active_users (name) VALUES ($1)|active_users|view",
            "INSERT INTO ACTIVE_USERS (name) VALUES ($1)|ACTIVE_USERS|view",
            "UPDATE active_users SET name = $1 WHERE id = $2|active_users|view",
            "DELETE FROM active_users WHERE id = $1|active_users|view",
            "INSERT INTO user_totals (total) VALUES ($1)|user_totals|materialized view",
            "UPDATE user_totals SET total = $1|user_totals|materialized view",
            "DELETE FROM user_totals WHERE total = $1|user_totals|materialized view"
        }
    )
    void shouldRejectAWriteIntoAView(String sql, String name, String kind) {
        Query query = new Query("TouchActiveUsers", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, viewSchema)
        );

        assertEquals(
            "%s is a %s, which sqlcj reads but does not write through; "
                .formatted(name, kind)
                + "write to the table it reads instead.",
            exception.getMessage()
        );
    }

    /**
     * A source that names a view whose defining query sqlcj cannot analyze
     * states its kind and the reason, which is the failure's own text: a query
     * the SQL parser cannot read, a query whose own analysis fails, a query
     * that writes a placeholder, a column list longer than the query's columns,
     * a recursive view, and a query written as the {@code TABLE t} command,
     * which the view's query is read by the same rule as a user's own.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id FROM unreadable_view|unreadable_view|view"
                + "|syntax error at or near \"SELEC\"",
            "SELECT id FROM table_command_view|table_command_view|view"
                + "|Only SELECT, INSERT, UPDATE, and DELETE statements are supported.",
            "SELECT id FROM nested_table_command_view|nested_table_command_view|view"
                + "|Only SELECT, INSERT, UPDATE, and DELETE statements are supported.",
            "SELECT nickname FROM missing_column_view|missing_column_view|view"
                + "|Column not found in sources users: nickname",
            "SELECT id FROM placeholder_view|placeholder_view|view"
                + "|sqlcj does not analyze a view whose query writes a placeholder.",
            "SELECT a FROM long_list_view|long_list_view|view"
                + "|The column list of long_list_view names 3 columns,"
                + " but its SELECT returns only 2.",
            "SELECT id FROM recursive_view|recursive_view|view"
                + "|sqlcj does not analyze a recursive view.",
            "SELECT u.id FROM users u JOIN recursive_view r ON r.id = u.id|recursive_view|view"
                + "|sqlcj does not analyze a recursive view."
        }
    )
    void shouldRejectAViewSqlcjCannotAnalyze(String sql, String name, String kind, String reason) {
        Query query = new Query("ReadView", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, viewSchema)
        );

        assertEquals(
            "%s is a %s whose query sqlcj cannot analyze: %s".formatted(name, kind, reason),
            exception.getMessage()
        );
    }

    /**
     * A common table expression in scope is resolved before a view of its name,
     * as it is before a table of its name.
     */
    @Test
    void shouldResolveACommonTableExpressionBeforeAViewOfItsName() {
        String sql = "WITH active_users AS (SELECT name FROM users) SELECT * FROM active_users";

        assertEquals(
            List.of(new QueryColumn("name", ColumnType.VARCHAR, true)),
            analyzer.analyze(
                new Query("ListActiveUsers", QueryType.MANY, sql),
                PARSER.parse(sql),
                viewSchema
            )
                .columns()
        );
    }

    /**
     * A modeled table is found before a recorded view of its name, so such a
     * source keeps returning the table's shared row record, and a source that
     * names neither keeps failing as a missing table.
     */
    @Test
    void shouldResolveAModeledTableBeforeAViewOfItsName() {
        String sql = "SELECT * FROM users";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals("users", model.table());
        assertEquals("users", model.rowTable());

        String missing = "SELECT id FROM missing";
        Query query = new Query("ListMissing", QueryType.MANY, missing);
        ParsedSql parsedSql = PARSER.parse(missing);

        assertEquals(
            "Table not found in schema: missing",
            assertThrows(
                IllegalArgumentException.class,
                () -> analyzer.analyze(query, parsedSql, viewSchema)
            )
                .getMessage()
        );
    }

    /**
     * Every column of a view an {@code ALTER COLUMN ... DROP NOT NULL} stated
     * after it reached is nullable, whatever its own analysis resolves,
     * because sqlcj does not track which table column a view column reads.
     */
    @Test
    void shouldReadEveryColumnOfAViewADropNotNullReachedAsNullable() {
        String sql = "SELECT id, name FROM nullable_users";

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            analyzer.analyze(
                new Query("ListNullableUsers", QueryType.MANY, sql),
                PARSER.parse(sql),
                reachedViewSchema
            )
                .columns()
        );
    }

    /**
     * A column of a view whose enum type was renamed after it carries the name
     * the renames stated after the view leave, applied in their order, which
     * is the name the schema declares the type under.
     */
    @Test
    void shouldTypeAViewColumnWithTheRenamedEnumType() {
        String sql = "SELECT id, state FROM mood_states";

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("state", ColumnType.ENUM, false, "emotion")
            ),
            analyzer.analyze(
                new Query("ListMoodStates", QueryType.MANY, sql),
                PARSER.parse(sql),
                reachedViewSchema
            )
                .columns()
        );
    }

    /**
     * A parenthesized join group that opens a {@code FROM} list is read as the
     * same joins unparenthesized, at any depth of leading groups and in a
     * write's own clause, which is the shape {@code pg_dump} writes every join
     * of a view in.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT u.id, a.name FROM (users u JOIN active_users a ON a.id = u.id)",
            "SELECT u.id, a.name FROM (users u LEFT JOIN active_users a ON a.id = u.id)",
            "SELECT u.id, a.name FROM ((users u JOIN active_users a ON a.id = u.id)"
                + " JOIN listed l ON l.ident = u.id)",
            "SELECT u.id, a.name FROM (users u JOIN active_users a ON a.id = u.id)"
                + " JOIN listed l ON l.ident = u.id"
        }
    )
    void shouldReadAParenthesizedJoinThatOpensAFromList(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsersWithActive", QueryType.MANY, sql),
            PARSER.parse(sql),
            viewSchema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of("id", "name"),
            model.columns().stream()
                .map(QueryColumn::name)
                .toList()
        );
    }

    /** A parenthesized join of a {@code DELETE ... USING} clause is read too. */
    @Test
    void shouldReadAParenthesizedJoinOfAUsingClause() {
        String sql = "DELETE FROM users"
            + " USING (active_users a JOIN listed l ON l.ident = a.id)"
            + " WHERE a.id = users.id";

        assertEquals(
            "users",
            analyzer.analyze(
                new Query("DeleteListedUsers", QueryType.EXEC, sql),
                PARSER.parse(sql),
                viewSchema
            )
                .table()
        );
    }

    /**
     * A parenthesized join keeps today's rejection everywhere else: where it
     * writes an alias, which exposes a name of its own, where a join joins it,
     * and where it stands after the first item of its clause.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT x.* FROM (users u JOIN active_users a ON a.id = u.id) x"
                + "|Only table sources are supported.",
            "SELECT u.id FROM users u JOIN (users b JOIN active_users a ON a.id = b.id) ON TRUE"
                + "|Only table join sources are supported."
        }
    )
    void shouldRejectAParenthesizedJoinElsewhere(String sql, String message) {
        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        assertEquals(
            message,
            assertThrows(
                UnsupportedOperationException.class,
                () -> analyzer.analyze(query, parsedSql, viewSchema)
            )
                .getMessage()
        );
    }

    /**
     * An {@code unnest} source of one array is a derived source of one column,
     * which carries that array's element type, its enum type and its
     * blank-padded spelling included, and is always nullable, because an element
     * of the array may be {@code NULL}.
     *
     * <p>The argument states its array as a catalogue call's argument states its
     * type: a column of a source written before it, a cast of a placeholder or
     * of a literal, and a typed nested call alike. Without a column list the one
     * column takes the name PostgreSQL gives it, which is the source's own
     * alias.
     */
    @Test
    void shouldTypeAnUnnestSource() {
        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns("SELECT t.tag FROM items, unnest(tags) AS t(tag)"),
            "a text array column expands a text element"
        );

        assertEquals(
            List.of(new QueryColumn("rank", ColumnType.INTEGER, true)),
            expressionColumns("SELECT t.rank FROM items, unnest(ranks) AS t(rank)"),
            "an integer array column expands an integer element"
        );

        assertEquals(
            List.of(new QueryColumn("state", ColumnType.ENUM, true, "item_status")),
            expressionColumns("SELECT t.state FROM items, unnest(states) AS t(state)"),
            "an enum array keeps its declared enum type"
        );

        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns("SELECT t.tag FROM unnest(:tags::text[]) AS t(tag)"),
            "a cast placeholder states its own element type"
        );

        assertEquals(
            List.of(new QueryColumn("code", ColumnType.VARCHAR, true)),
            expressionColumns("SELECT t.code FROM unnest('{a,b}'::varchar(8)[]) AS t(code)"),
            "a cast literal states its own element type"
        );

        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns(
                "SELECT t.tag FROM items, unnest(coalesce(labels, tags)) AS t(tag)"
            ),
            "a nested catalogue call states the array it returns"
        );

        assertEquals(
            List.of(new QueryColumn("t", ColumnType.TEXT, true)),
            expressionColumns("SELECT t.t FROM items, unnest(tags) AS t"),
            "one array without a column list is named after the alias"
        );

        assertEquals(
            "Set operation column pad has types bpchar and bytea;"
                + " cast it to one type in every branch, such as pad::bpchar",
            expressionRejection(
                "SELECT t.pad FROM items, unnest(pads) AS t(pad)"
                    + " UNION SELECT avatar FROM items"
            ),
            "the element keeps the blank-padded spelling of its own array"
        );
    }

    /**
     * An {@code unnest} of several arrays has one column per array, in the order
     * the call writes them, each of its own array's element type. PostgreSQL
     * names every one of them after the function, so a column list on the alias
     * renames them by position and the positions past a shorter list keep that
     * name.
     */
    @Test
    void shouldTypeAnUnnestSourceOfSeveralArrays() {
        assertEquals(
            List.of(
                new QueryColumn("tag", ColumnType.TEXT, true),
                new QueryColumn("rank", ColumnType.INTEGER, true)
            ),
            expressionColumns(
                "SELECT t.tag, t.rank FROM items, unnest(tags, ranks) AS t(tag, rank)"
            ),
            "a column list names every column of the source"
        );

        assertEquals(
            List.of(
                new QueryColumn("tag", ColumnType.TEXT, true),
                new QueryColumn("unnest", ColumnType.INTEGER, true)
            ),
            expressionColumns(
                "SELECT t.tag, t.unnest FROM items, unnest(tags, ranks) AS t(tag)"
            ),
            "a shorter column list leaves the later columns named after the function"
        );
    }

    /**
     * An {@code unnest} source reads the sources written before it in its own
     * clause, which is how PostgreSQL scopes a function source whether or not
     * the query writes {@code LATERAL}, and a join that null-extends it reads it
     * as rows that may be absent. A {@code RIGHT} join reads the sources before
     * it as rows that may be absent instead, so its own joined source sees none
     * of them.
     */
    @Test
    void shouldReadTheSourcesBeforeAnUnnestSource() {
        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns("SELECT t.tag FROM items, unnest(items.tags) AS t(tag)"),
            "a comma-separated source reads the source before it"
        );

        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns("SELECT t.tag FROM items, LATERAL unnest(items.tags) AS t(tag)"),
            "an explicit LATERAL reads the same sources"
        );

        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns(
                "SELECT t.tag FROM items CROSS JOIN LATERAL unnest(items.tags) AS t(tag)"
            ),
            "a CROSS JOIN LATERAL reads the left side of its join"
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("tag", ColumnType.TEXT, true)
            ),
            expressionColumns(
                "SELECT items.id, t.tag"
                    + " FROM items LEFT JOIN LATERAL unnest(items.labels) AS t(tag) ON TRUE"
            ),
            "a LEFT JOIN LATERAL reads the left side and null-extends the source"
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("tag", ColumnType.TEXT, true)
            ),
            expressionColumns(
                "SELECT items.id, t.tag"
                    + " FROM items JOIN unnest(:tags::text[]) AS t(tag) ON t.tag = items.label"
            ),
            "an inner join reads the source"
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("tag", ColumnType.TEXT, true)
            ),
            expressionColumns(
                "SELECT items.id, t.tag"
                    + " FROM items RIGHT JOIN unnest(:tags::text[]) AS t(tag)"
                    + " ON t.tag = items.label"
            ),
            "a RIGHT join reads the source and null-extends the sources before it"
        );

        assertEquals(
            "Unknown source qualifier in query: items",
            assertThrows(
                IllegalArgumentException.class,
                () -> expressionColumns(
                    "SELECT t.tag FROM items RIGHT JOIN unnest(items.labels) AS t(tag) ON TRUE"
                )
            )
                .getMessage(),
            "a RIGHT join leaves the sources before it out of its own source's scope"
        );
    }

    /**
     * A wildcard expands an {@code unnest} source's columns in their own order,
     * flat rather than as an embedded row, as it expands any derived source, and
     * {@code qualifier.*} reads it through the alias it is exposed under.
     */
    @Test
    void shouldExpandAWildcardOfAnUnnestSource() {
        assertEquals(
            List.of(
                new QueryColumn("tag", ColumnType.TEXT, true),
                new QueryColumn("rank", ColumnType.INTEGER, true)
            ),
            expressionColumns(
                "SELECT * FROM unnest(:tags::text[], :ranks::integer[]) AS t(tag, rank)"
            ),
            "a bare wildcard expands the source's columns"
        );

        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns("SELECT t.* FROM items, unnest(tags) AS t(tag)"),
            "a qualified wildcard reads the source under its alias"
        );
    }

    /**
     * A wildcard over an {@code unnest} source reads each column a delimited
     * column list names under the spelling PostgreSQL stores, so a letter the
     * list keeps upper case is never folded, and an undelimited name is read
     * folded as before.
     */
    @Test
    void shouldExpandAWildcardOfAnUnnestSourceUnderItsStoredColumnNames() {
        QueryModel bare = expressionModel("SELECT * FROM unnest(:tags::text[]) AS t(\"Tag\")");

        assertEquals(List.of(new QueryColumn("Tag", ColumnType.TEXT, true)), bare.columns());
        assertEquals(
            "SELECT \"t\".\"Tag\" FROM unnest(?::text[]) AS t(\"Tag\")",
            bare.executableSql()
        );

        QueryModel qualified = expressionModel(
            "SELECT t.* FROM unnest(:ids::bigint[], :ls::text[]) AS t(\"userId\", \"Name\")"
        );

        assertEquals(
            List.of(
                new QueryColumn("userId", ColumnType.BIGINT, true),
                new QueryColumn("Name", ColumnType.TEXT, true)
            ),
            qualified.columns()
        );
        assertEquals(
            "SELECT \"t\".\"userId\", \"t\".\"Name\""
                + " FROM unnest(?::bigint[], ?::text[]) AS t(\"userId\", \"Name\")",
            qualified.executableSql()
        );

        assertEquals(
            "SELECT \"t\".\"x\" FROM unnest(?::text[]) AS T(X)",
            expressionModel("SELECT * FROM unnest(:tags::text[]) AS T(X)").executableSql(),
            "an undelimited name is read folded"
        );
    }

    /**
     * An {@code unnest} source is read wherever a source is resolved: a
     * {@code WITH} body, a subquery, an {@code INSERT ... SELECT}, and the
     * {@code FROM} of an {@code UPDATE} and the {@code USING} of a
     * {@code DELETE}.
     */
    @Test
    void shouldReadAnUnnestSourceInEverySourcePosition() {
        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns(
                "WITH listed AS (SELECT t.tag FROM unnest(:tags::text[]) AS t(tag))"
                    + " SELECT tag FROM listed"
            ),
            "a WITH body reads the source"
        );

        assertEquals(
            List.of(new QueryColumn("tag", ColumnType.TEXT, true)),
            expressionColumns(
                "SELECT d.tag FROM (SELECT t.tag FROM unnest(:tags::text[]) AS t(tag)) d"
            ),
            "a subquery source reads the source"
        );

        List<QueryParameter> boundList = List.of(
            new QueryParameter(1, "ids", ColumnType.BIGINT, null, true)
        );

        assertEquals(
            boundList,
            writeParameters(
                "INSERT INTO users (id) SELECT t.id FROM unnest(:ids::bigint[]) AS t(id)"
            ),
            "an INSERT ... SELECT reads the source"
        );

        assertEquals(
            boundList,
            writeParameters(
                "UPDATE users SET name = 'x' FROM unnest(:ids::bigint[]) AS t(id)"
                    + " WHERE users.id = t.id"
            ),
            "an UPDATE ... FROM reads the source"
        );

        assertEquals(
            boundList,
            writeParameters(
                "DELETE FROM users USING unnest(:ids::bigint[]) AS t(id) WHERE users.id = t.id"
            ),
            "a DELETE ... USING reads the source"
        );
    }

    /** The parameters one write of the join schema analyzes, in logical order. */
    private List<QueryParameter> writeParameters(String sql) {
        return analyzer.analyze(
            new Query("ChangeUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        )
            .parameters();
    }

    /**
     * Every {@code unnest} source this subset does not read states what it does
     * not read and the fix where one exists: a source without the alias its
     * columns are read through, a {@code ROWS FROM} list whatever it calls,
     * {@code WITH ORDINALITY} and a column definition list, which each state
     * columns the call does not return, an argument that states no array, an
     * uncast placeholder and an uncast array literal included, a column list
     * longer than the arrays, and two columns of one name, which an
     * {@code unnest} of several arrays writes without a column list. An element
     * type the schema maps no Java type for is rejected as a selected column of
     * it is.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT unnest.unnest FROM unnest(:tags::text[])"
                + "|A function source requires an alias, such as unnest(...) AS t(value).",
            "SELECT t.tag FROM ROWS FROM (unnest(:tags::text[])) AS t(tag)"
                + "|ROWS FROM (...) is not supported; write each function as a source of its"
                + " own, or read arrays side by side with unnest(a, b, ...).",
            "SELECT t.n FROM ROWS FROM (generate_series(1, 3), unnest(:tags::text[]))"
                + " AS t(n, tag)"
                + "|ROWS FROM (...) is not supported; write each function as a source of its"
                + " own, or read arrays side by side with unnest(a, b, ...).",
            "SELECT t.tag FROM unnest(:tags::text[]) WITH ORDINALITY AS t(tag, n)"
                + "|unnest(...) WITH ORDINALITY is not supported.",
            "SELECT t.tag FROM unnest(:tags::text[]) AS t(tag text)"
                + "|A column definition list on unnest(...) is not supported; name its columns"
                + " without types, such as AS t(a, b).",
            "SELECT t.tag FROM unnest(:tags) AS t(tag)"
                + "|Cannot infer the type of :tags in unnest(:tags); state it with a cast,"
                + " such as (:tags)::<type>[]",
            "SELECT t.tag FROM items, unnest(label) AS t(tag)"
                + "|Cannot infer the type of label in unnest(label); state it with a cast,"
                + " such as (label)::<type>[]",
            "SELECT t.tag FROM unnest(ARRAY['a']) AS t(tag)"
                + "|Cannot infer the type of ARRAY['a'] in unnest(ARRAY['a']); state it with a"
                + " cast, such as (ARRAY['a'])::<type>[]",
            "SELECT t.tag FROM items, unnest(tags, label) AS t(tag, named)"
                + "|Cannot infer the type of label in unnest(tags, label); state it with a"
                + " cast, such as (label)::<type>[]",
            "SELECT t.tag FROM unnest(:tags::text[]) AS t(tag, extra)"
                + "|The column list of t names 2 columns, but unnest(...) returns only 1.",
            "SELECT t.* FROM unnest(:tags::text[], :ranks::integer[]) AS t"
                + "|Derived source t has more than one column named unnest; give each a"
                + " distinct alias.",
            "SELECT t.doc FROM items, unnest(docs) AS t(doc)"
                + "|Column 'docs' has unsupported type JSONB[]"
        }
    )
    void shouldRejectAnUnnestSourceOutsideTheSubset(String sql, String message) {
        assertEquals(message, expressionRejection(sql));
    }

    /**
     * A numeric {@code generate_series} source is one column of the common type
     * PostgreSQL resolves its bounds and its step to, which is never
     * {@code NULL}, because a {@code NULL} argument generates no row at all. An
     * untyped literal takes the type the other arguments state.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "generate_series(1, 3)|INTEGER",
            "generate_series(:first::integer, :last::integer, 2)|INTEGER",
            "generate_series(items.score, items.rating)|INTEGER",
            "generate_series(1::bigint, :last::bigint)|BIGINT",
            "generate_series(1, items.id)|BIGINT",
            "generate_series(1, 3, 1::bigint)|BIGINT",
            "generate_series(1::numeric, 3::numeric)|DECIMAL",
            "generate_series(1, 2.5)|DECIMAL",
            "generate_series(1, 2, 0.5)|DECIMAL",
            "generate_series(1::smallint, 3)|INTEGER",
            "generate_series(1::smallint, 3::smallint, 1)|INTEGER",
            "generate_series('1', 3)|INTEGER",
            "generate_series(1, NULL, '1')|INTEGER"
        }
    )
    void shouldTypeANumericSeriesSource(String call, ColumnType type) {
        assertEquals(
            List.of(new QueryColumn("n", type, false)),
            expressionColumns("SELECT g.n FROM items, " + call + " AS g(n)")
        );
    }

    /**
     * A {@code generate_series} source of time is a {@code timestamptz} where
     * either bound is one and a {@code timestamp} otherwise, and an untyped
     * literal is read at a bound beside a typed one and at the step.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "generate_series(:a::timestamp, :b::timestamp, interval '1 day')|TIMESTAMP",
            "generate_series(:a::timestamp, :b::timestamp, '1 day')|TIMESTAMP",
            "generate_series('2026-01-01', :b::timestamp, :step::interval)|TIMESTAMP",
            "generate_series(:a::timestamp, '2026-01-02', '1 day')|TIMESTAMP",
            "generate_series(items.at_zoned, now(), interval '1 day')|TIMESTAMP_WITH_TIME_ZONE",
            "generate_series('2026-01-01', now(), '1 day')|TIMESTAMP_WITH_TIME_ZONE",
            "generate_series(:a::timestamp, now(), '1 day')|TIMESTAMP_WITH_TIME_ZONE",
            "generate_series(now(), :b::timestamp, '1 day')|TIMESTAMP_WITH_TIME_ZONE"
        }
    )
    void shouldTypeATimeSeriesSource(String call, ColumnType type) {
        assertEquals(
            List.of(new QueryColumn("day", type, false)),
            expressionColumns("SELECT g.day FROM items, " + call + " AS g(day)")
        );
    }

    /**
     * A {@code jsonb_array_elements} source is one non-null {@code jsonb}
     * column and a {@code jsonb_array_elements_text} source one nullable
     * {@code text} column, because a JSON {@code null} element is a
     * {@code jsonb} value of its own but no {@code text}. Each is named
     * {@code value} whatever its argument is: a column, a cast placeholder, an
     * untyped literal, and an expression sqlcj states no type of alike.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "items.document",
            "extra",
            ":doc::jsonb",
            "'[1, null]'",
            "document -> 'items'"
        }
    )
    void shouldTypeAJsonArraySource(String argument) {
        assertEquals(
            List.of(new QueryColumn("value", ColumnType.JSONB, false)),
            expressionColumns(
                "SELECT e.value FROM items, jsonb_array_elements(" + argument + ") AS e"
            )
        );

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.TEXT, true)),
            expressionColumns(
                "SELECT e.value FROM items, jsonb_array_elements_text(" + argument + ") AS e"
            )
        );
    }

    /**
     * A series source without a column list is named after its alias, and a JSON
     * array source is not. A column list renames either, a wildcard expands
     * either, a {@code LEFT} join null-extends either, and a write reads it as a
     * read does.
     */
    @Test
    void shouldReadASeriesOrJsonArraySourceAsAnyFunctionSource() {
        assertEquals(
            List.of(new QueryColumn("n", ColumnType.INTEGER, false)),
            expressionColumns("SELECT n.n FROM generate_series(1, 3) AS n"),
            "a series without a column list is named after the alias"
        );

        assertEquals(
            List.of(
                new QueryColumn("element", ColumnType.JSONB, false),
                new QueryColumn("word", ColumnType.TEXT, true)
            ),
            expressionColumns(
                "SELECT e.element, w.word FROM items,"
                    + " jsonb_array_elements(document) AS e(element),"
                    + " jsonb_array_elements_text(document) AS w(word)"
            ),
            "a column list renames the declared column"
        );

        QueryModel wildcard = expressionModel(
            "SELECT * FROM generate_series(1, 3) AS n, jsonb_array_elements('[1]') AS e"
        );

        assertEquals(
            List.of(
                new QueryColumn("n", ColumnType.INTEGER, false),
                new QueryColumn("value", ColumnType.JSONB, false)
            ),
            wildcard.columns(),
            "a wildcard expands each source's column"
        );

        assertEquals(
            List.of(
                new QueryColumn("n", ColumnType.INTEGER, true),
                new QueryColumn("value", ColumnType.JSONB, true)
            ),
            expressionColumns(
                "SELECT n.n, e.value FROM items"
                    + " LEFT JOIN LATERAL generate_series(1, items.rating) AS n ON TRUE"
                    + " LEFT JOIN LATERAL jsonb_array_elements(items.extra) AS e ON TRUE"
            ),
            "a LEFT join null-extends each source"
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "first", ColumnType.BIGINT),
                new QueryParameter(2, "last", ColumnType.BIGINT)
            ),
            writeParameters(
                "INSERT INTO users (id)"
                    + " SELECT s.id FROM generate_series(:first::bigint, :last::bigint) AS s(id)"
            ),
            "an INSERT ... SELECT reads the source"
        );
    }

    /**
     * A series or JSON array source whose argument states no type its function
     * takes names the first such argument and its cast, and the forms every
     * function source rejects are rejected here too. A direct column of an
     * unmapped type is rejected as a selected column of it is.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "generate_series(1, :last) AS t"
                + "|Cannot infer the type of :last in generate_series(1, :last); state it with a"
                + " cast, such as (:last)::<type>",
            "generate_series(now() - interval '7 days', :b, '1 day') AS t"
                + "|Cannot infer the type of now() - interval '7 days' in"
                + " generate_series(now() - interval '7 days', :b, '1 day'); state it with a"
                + " cast, such as (now() - interval '7 days')::<type>",
            "generate_series(1, docs) AS t|Column 'docs' has unsupported type JSONB[]",
            "jsonb_array_elements(:doc) AS t"
                + "|Cannot infer the type of :doc in jsonb_array_elements(:doc); state it with a"
                + " cast, such as (:doc)::jsonb",
            "jsonb_array_elements(payload) AS t"
                + "|Cannot infer the type of payload in jsonb_array_elements(payload); state it"
                + " with a cast, such as (payload)::jsonb",
            "jsonb_array_elements_text(label) AS t"
                + "|Cannot infer the type of label in jsonb_array_elements_text(label); state it"
                + " with a cast, such as (label)::jsonb",
            "jsonb_array_elements(docs) AS t|Column 'docs' has unsupported type JSONB[]",
            "generate_series(1, 3)"
                + "|A function source requires an alias, such as generate_series(...) AS t(value).",
            "generate_series(1, 3) WITH ORDINALITY AS t"
                + "|generate_series(...) WITH ORDINALITY is not supported.",
            "jsonb_array_elements(document) AS t(a jsonb)"
                + "|A column definition list on jsonb_array_elements(...) is not supported; name"
                + " its columns without types, such as AS t(a, b).",
            "jsonb_array_elements(document) AS t(a, b)"
                + "|The column list of t names 2 columns, but jsonb_array_elements(...) returns"
                + " only 1."
        }
    )
    void shouldRejectASeriesOrJsonArraySourceOutsideTheSubset(String source, String message) {
        assertEquals(message, expressionRejection("SELECT 1 AS one FROM items, " + source));
    }

    /**
     * A {@code generate_series} whose arguments each state a type or are
     * untyped literals, but make no series sqlcj reads, quotes the call and
     * names the series it reads: {@code date} bounds, {@code smallint} or
     * {@code real} ones alone, no typed argument at all, too few or too many
     * arguments, and a series of time without an {@code interval} step.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "generate_series(at_day, at_day, '1 day')",
            "generate_series(at_day, at_zoned, '1 day')",
            "generate_series(1::smallint, 3::smallint)",
            "generate_series(1::real, 3)",
            "generate_series('1', '3')",
            "generate_series('2026-01-01', '2026-01-02', interval '1 day')",
            "generate_series(1)",
            "generate_series(now(), now(), '1 day', 'UTC')",
            "generate_series(now(), now())",
            "generate_series(now(), now(), 1)",
            "generate_series(1, now(), '1 day')",
            "generate_series(ranks, ranks)"
        }
    )
    void shouldRejectASeriesOfOtherArguments(String call) {
        assertEquals(
            call
                + " is not a series sqlcj reads; a series has integer, bigint, or numeric bounds"
                + " and an optional step, or timestamp or timestamptz bounds and an interval"
                + " step; state such a type with a cast, such as 1::bigint or"
                + " '2026-01-01'::timestamptz.",
            expressionRejection("SELECT g.g FROM items, " + call + " AS g")
        );
    }

    /**
     * A source that calls a function sqlcj does not read states the function,
     * that sqlcj does not model that source, and what a source may be instead,
     * in every position a source is resolved: a read's {@code FROM}, a
     * {@code LATERAL} call, and an {@code UPDATE ... FROM}. The name is the
     * query's own, qualifier included. A function sqlcj reads that is written
     * qualified or in a form this subset does not read is such a source too.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "MANY|SELECT g.n FROM pg_catalog.generate_series(1, 3) AS g(n)"
                + "|pg_catalog.generate_series",
            "MANY|SELECT g.n FROM users, LATERAL GENERATE_SERIES(DISTINCT 1, 3) AS g(n)"
                + "|GENERATE_SERIES",
            "MANY|SELECT j.id FROM jsonb_each(:doc::jsonb) AS j(id)|jsonb_each",
            "MANY|SELECT j.id FROM jsonb_array_elements(:a::jsonb, :b::jsonb) AS j(id)"
                + "|jsonb_array_elements",
            "EXEC|UPDATE users SET name = :name FROM jsonb_each(:doc::jsonb) AS j(id)"
                + " WHERE users.id = j.id|jsonb_each",
            "MANY|SELECT u.id FROM unnest(DISTINCT :ids::bigint[]) AS u(id)|unnest",
            "MANY|SELECT u.id FROM unnest(VARIADIC :ids::bigint[]) AS u(id)|unnest",
            "MANY|SELECT u.id FROM pg_catalog.unnest(:ids::bigint[]) AS u(id)"
                + "|pg_catalog.unnest",
            "MANY|SELECT u.id FROM unnest(ids => :ids::bigint[]) AS u(id)|unnest"
        }
    )
    void shouldRejectAFunctionSource(QueryType type, String sql, String function) {
        Query query = new Query("ReadRows", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            function
                + "(...) is a function source, which sqlcj does not model; a source must be a"
                + " table, a view, a WITH query, a subquery, or a call of unnest,"
                + " generate_series, jsonb_array_elements, or jsonb_array_elements_text.",
            exception.getMessage()
        );
    }

    /**
     * A top-level {@code SELECT} that projects a call of a built-in function
     * PostgreSQL declares as returning {@code void} states that no result
     * column holds it and names the read that works: the call cast to text
     * under {@code :one}. The call and the alias are the query's own, with
     * {@code <alias>} where it writes none, and the rejection runs before the
     * annotation check, so it holds under every annotation, with and without
     * {@code FROM}, inside parentheses, and beside a {@code WITH} list. The
     * first matching item of the projection, in order, is the one named.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "EXEC|SELECT pg_advisory_lock(:key::bigint)"
                + "|pg_advisory_lock(:key::bigint)|<alias>",
            "BATCH_EXEC|SELECT pg_advisory_unlock_all()|pg_advisory_unlock_all()|<alias>",
            "ONE|SELECT pg_advisory_xact_lock(:key::bigint) AS locked FROM users"
                + "|pg_advisory_xact_lock(:key::bigint)|locked",
            "OPTIONAL|(SELECT PG_SLEEP(0) AS \"Slept\")|PG_SLEEP(0)|\"Slept\"",
            "MANY|WITH listed AS (SELECT id FROM users)"
                + " SELECT pg_notify(:channel::text, :payload::text) FROM listed"
                + "|pg_notify(:channel::text, :payload::text)|<alias>",
            "MANY|SELECT pg_advisory_lock_shared(:key::bigint),"
                + " pg_advisory_xact_lock_shared(:key::bigint)"
                + "|pg_advisory_lock_shared(:key::bigint)|<alias>",
            "MANY|SELECT id, pg_sleep(0) FROM users|pg_sleep(0)|<alias>"
        }
    )
    void shouldRejectAProjectedVoidCall(QueryType type, String sql, String call, String alias) {
        Query query = new Query("LockKey", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        assertEquals(
            "%s returns void, which no result column holds;".formatted(call)
                + " declare the query :one and select the call as text,"
                + " such as %s::text AS %s".formatted(call, alias),
            assertThrows(
                UnsupportedOperationException.class,
                () -> analyzer.analyze(query, parsedSql, schema)
            )
                .getMessage()
        );
    }

    /**
     * Every other form that writes one of those calls keeps the diagnostic it
     * states today, because the rule reads the top-level statement's own
     * projection and the call it writes directly: a qualified call and a set
     * operation are checked against the annotation first, and a call in a
     * {@code WITH} body is a computed projection.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "EXEC|SELECT pg_catalog.pg_sleep(0)"
                + "|SELECT queries must be declared as :one, :optional, or :many",
            "EXEC|SELECT pg_sleep(0) UNION ALL SELECT pg_sleep(1)"
                + "|SELECT queries must be declared as :one, :optional, or :many",
            "MANY|WITH slept AS (SELECT pg_sleep(0)) SELECT * FROM slept"
                + "|Cannot infer the type of pg_sleep(0) in SELECT; state it with a cast"
                + " and an alias, such as pg_sleep(0)::<type> AS <alias>"
        }
    )
    void shouldKeepTheDiagnosticOfEveryOtherVoidCallForm(
        QueryType type,
        String sql,
        String message
    ) {
        Query query = new Query("LockKey", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        assertEquals(
            message,
            assertThrows(
                UnsupportedOperationException.class,
                () -> analyzer.analyze(query, parsedSql, schema)
            )
                .getMessage()
        );
    }

    /**
     * The read the {@code void}-call rejection names is analyzed: the call cast
     * to text is one {@code TEXT} result column under the query's alias, and
     * its cast placeholder argument is the one parameter of the query.
     */
    @Test
    void shouldAnalyzeTheTextReadTheVoidCallRejectionNames() {
        String sql = "SELECT pg_advisory_xact_lock(:key::bigint)::text AS locked";

        QueryModel model = analyzer.analyze(
            new Query("LockKey", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("locked", ColumnType.TEXT, true)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "key", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /**
     * A cast type resolves its enum in the one namespace sqlcj models, so a
     * {@code public}-qualified cast names the declared enum, scalar and array
     * alike, and a cast type of any other schema is rejected with its declared
     * text.
     */
    @Test
    void shouldResolveAPublicQualifiedEnumCastType() {
        String sql = "SELECT handle::public.stage_setting[] AS s FROM stages";

        QueryModel model = analyzer.analyze(
            new Query("ListStageSettings", QueryType.MANY, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(new QueryColumn("s", ColumnType.ENUM, true, "stage_setting", true)),
            model.columns()
        );

        String unmapped = "SELECT handle::reporting.stage_setting AS s FROM stages";
        Query query = new Query("ListStageSettings", QueryType.MANY, unmapped);
        ParsedSql parsedSql = PARSER.parse(unmapped);

        assertEquals(
            "Result column 's' has unsupported cast type REPORTING.STAGE_SETTING",
            assertThrows(
                UnsupportedOperationException.class,
                () -> analyzer.analyze(query, parsedSql, enumSchema)
            )
                .getMessage()
        );
    }

    /**
     * A source that names a common table expression reads that expression, so
     * its result columns are the body's own columns and an uncast placeholder
     * of the body is typed and named from the column it is compared with.
     */
    @Test
    void shouldResolveCommonTableExpressionSource() {
        String sql = """
            WITH recent AS (SELECT user_id, total
                            FROM orders
                            WHERE total = $1)
            SELECT recent.user_id, recent.total
            FROM recent
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListRecentOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("recent", model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A common table expression sees the ones written before it in its own
     * list, so a chain of expressions resolves its columns through each link,
     * and an aliased source exposes the chain's last link under its alias.
     */
    @Test
    void shouldResolveChainedCommonTableExpressions() {
        String sql = """
            WITH matching AS (SELECT id, user_id, total
                              FROM orders
                              WHERE total = $1),
                 totals AS (SELECT user_id, total AS amount
                            FROM matching)
            SELECT t.user_id, t.amount
            FROM totals t
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderTotals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("t", model.table());

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("amount", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A common table expression named like a schema table shadows that table
     * for the sources written after it, while its own body reads the table, as
     * PostgreSQL scopes it.
     */
    @Test
    void shouldReadTheSchemaTableInsideACommonTableExpressionNamedLikeIt() {
        String sql = """
            WITH orders AS (SELECT id, total
                            FROM orders
                            WHERE total = $1)
            SELECT orders.id
            FROM orders
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A subquery source analyzes its own {@code WITH} list, so a common table
     * expression declared inside it is a source of that body alone.
     */
    @Test
    void shouldResolveCommonTableExpressionDeclaredInsideASubquerySource() {
        String sql = """
            SELECT s.total
            FROM (WITH matching AS (SELECT total
                                    FROM orders
                                    WHERE total = $1)
                  SELECT total
                  FROM matching) s
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTotals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("s", model.table());

        assertEquals(
            List.of(new QueryColumn("total", ColumnType.DECIMAL, true)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A subquery may be joined like a table, and its columns are read through
     * its alias.
     */
    @Test
    void shouldResolveSubquerySourceOfAJoin() {
        String sql = """
            SELECT u.name, s.total
            FROM users u
            JOIN (SELECT user_id, total
                  FROM orders
                  WHERE total = $1) s ON s.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A left join of a derived source reads every one of its columns as
     * nullable, including the ones its body declares {@code NOT NULL}, both
     * selected by name and expanded by a wildcard.
     */
    @Test
    void shouldReadColumnsOfALeftJoinedDerivedSourceAsNullable() {
        String sql = """
            WITH totals AS (SELECT user_id, total
                            FROM orders)
            SELECT u.id, totals.user_id, totals.*
            FROM users u
            LEFT JOIN totals ON totals.user_id = u.id
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserTotals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, true),
                new QueryColumn("user_id", ColumnType.BIGINT, true),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /**
     * A derived source exposes an aliased {@code COUNT(*)} and an aliased cast
     * as columns of its own, so a reader of the source takes their types
     * without restating the cast.
     */
    @Test
    void shouldResolveCountAndCastColumnsThroughADerivedSource() {
        String sql = """
            WITH stats AS (SELECT user_id,
                                  COUNT(*) AS order_count,
                                  SUM(total)::numeric AS amount
                           FROM orders
                           GROUP BY user_id)
            SELECT stats.user_id, stats.order_count, stats.amount
            FROM stats
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderStats", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("order_count", ColumnType.BIGINT, false),
                new QueryColumn("amount", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /**
     * A derived source returns no shared table row, so {@code SELECT *} over a
     * common table expression or a subquery returns a result specific to its
     * own query, even when the source is named like a schema table.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "WITH users AS (SELECT id, name FROM users) SELECT * FROM users|users",
            "SELECT * FROM (SELECT id, name FROM users) s|s"
        }
    )
    void shouldResolveQuerySpecificResultForAllColumnsOfADerivedSource(String sql, String table) {
        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(table, model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * Every placeholder binds in the textual order the parser reported,
     * whatever order the analyzer resolves the scopes in, so a common table
     * expression body, a subquery source, and the outer query bind in the order
     * the query writes them.
     */
    @Test
    void shouldBindDerivedSourceParametersInTextualOrder() {
        String sql = """
            WITH recent AS (SELECT user_id
                            FROM orders
                            WHERE total = $3)
            SELECT s.user_id
            FROM (SELECT user_id
                  FROM recent
                  WHERE user_id = $2) s
            WHERE s.user_id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListRecentUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "user_id", ColumnType.BIGINT),
                new QueryParameter(2, "user_id", ColumnType.BIGINT),
                new QueryParameter(3, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(3, 2, 1), model.bindingParameterIndexes());
    }

    /**
     * A returning write may declare a common table expression, whose body is
     * analyzed by its own clause rules while the returned columns stay the
     * write target's.
     */
    @Test
    void shouldAnalyzeReturningWriteWithACommonTableExpression() {
        String sql = """
            WITH known AS (SELECT id
                           FROM users
                           WHERE name = $1)
            INSERT INTO users (id)
            VALUES ($2)
            RETURNING id
            """;

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals("users", model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * The common table expressions of a write without {@code RETURNING} are
     * analyzed as well, so an uncast placeholder of a body is typed from the
     * column it is compared with.
     */
    @Test
    void shouldAnalyzeCommonTableExpressionOfAWriteWithoutReturning() {
        String sql = """
            WITH recent AS (SELECT user_id
                            FROM orders
                            WHERE total = $1)
            DELETE FROM users
            WHERE id = $2
            """;

        QueryModel model = analyzer.analyze(
            new Query("DeleteUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "total", ColumnType.DECIMAL),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A common table expression no source of the query itself reads is
     * analyzed too, so its body's placeholders are typed, and a predicate
     * subquery reads it as the derived source it declares.
     */
    @Test
    void shouldAnalyzeACommonTableExpressionReadOnlyInsideAPredicateSubquery() {
        String sql = """
            WITH recent AS (SELECT user_id
                            FROM orders
                            WHERE total = $1)
            SELECT id
            FROM users
            WHERE id IN (SELECT user_id FROM recent)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListRecentUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A {@code MATERIALIZED} and a {@code NOT MATERIALIZED} clause state how
     * PostgreSQL evaluates the body, not what it returns, so both analyze like
     * a plain one.
     */
    @ParameterizedTest
    @ValueSource(strings = { "MATERIALIZED ", "NOT MATERIALIZED ", "" })
    void shouldAcceptMaterializedCommonTableExpression(String materialized) {
        String sql = "WITH recent AS %s(SELECT id FROM orders WHERE total = $1) SELECT id FROM recent"
            .formatted(materialized);

        QueryModel model = analyzer.analyze(
            new Query("ListRecentOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A column list on a {@code WITH} name renames its body's columns by
     * position, so the source exposes the listed names while each column keeps
     * the type and the nullability its body states, and an uncast placeholder
     * compared with a renamed column is typed and named from it.
     */
    @Test
    void shouldRenameCommonTableExpressionColumnsByItsColumnList() {
        String sql = """
            WITH c (uid, amount) AS (SELECT user_id, total
                                     FROM orders)
            SELECT c.uid, c.amount
            FROM c
            WHERE c.amount = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderAmounts", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("c", model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("uid", ColumnType.BIGINT, false),
                new QueryColumn("amount", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "amount", ColumnType.DECIMAL)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A column list shorter than its body's projection renames the leading
     * columns alone, so a wildcard over the source reads the renamed column
     * followed by the names the body itself states.
     */
    @Test
    void shouldRenameOnlyTheLeadingColumnsOfAShorterColumnList() {
        String sql = """
            WITH c (uid) AS (SELECT user_id, total
                             FROM orders)
            SELECT *
            FROM c
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderAmounts", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("uid", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /**
     * A column list names no position past its own length, so an unaliased
     * aggregate written there takes the name PostgreSQL gives its column and a
     * wildcard over the source reads it under that name.
     */
    @Test
    void shouldNameAnUnaliasedAggregatePastAShorterColumnList() {
        String sql = """
            WITH recent (uid) AS (SELECT user_id, COUNT(*)
                                  FROM orders
                                  GROUP BY user_id)
            SELECT *
            FROM recent
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderCounts", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("uid", ColumnType.BIGINT, false),
                new QueryColumn("count", ColumnType.BIGINT, false)
            ),
            model.columns()
        );

        assertTrue(
            model.executableSql().contains("SELECT \"recent\".\"uid\", \"recent\".\"count\""),
            model.executableSql()
        );
    }

    /**
     * A position a column list names takes its name from the list, so an
     * aggregate and a cast written there need no alias of their own and are
     * read under the listed name.
     */
    @Test
    void shouldNameAnUnaliasedAggregateAndCastFromTheColumnList() {
        String sql = """
            WITH c (uid, placed, amount) AS (SELECT user_id, COUNT(*), total::numeric
                                             FROM orders
                                             GROUP BY user_id, total)
            SELECT *
            FROM c
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListOrderCounts", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("uid", ColumnType.BIGINT, false),
                new QueryColumn("placed", ColumnType.BIGINT, false),
                new QueryColumn("amount", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /**
     * The distinct-name rule of a derived source reads the renamed columns, so
     * a column list resolves a name its body repeats.
     */
    @Test
    void shouldResolveARepeatedBodyColumnNameWithAColumnList() {
        String sql = """
            WITH pairs (user_id, profile_id) AS (SELECT u.id, p.id
                                                 FROM users u
                                                 JOIN profiles p ON p.user_id = u.id)
            SELECT *
            FROM pairs
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("profile_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A {@code WITH} item of a write is renamed by its own column list too, so
     * a predicate subquery of that write reads the clause's columns under the
     * listed names.
     */
    @Test
    void shouldRenameColumnsOfAWriteCommonTableExpressionByItsColumnList() {
        String sql = """
            WITH recent (uid) AS (SELECT user_id
                                  FROM orders
                                  WHERE total = $1)
            DELETE FROM users
            WHERE id IN (SELECT uid FROM recent)
            """;

        QueryModel model = analyzer.analyze(
            new Query("DeleteRecentUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A subquery source that is not {@code LATERAL} sees no source of the query
     * around it, as PostgreSQL scopes it, so a reference to one is an unknown
     * qualifier.
     */
    @Test
    void shouldRejectAnOuterSourceReferenceInsideASubquerySource() {
        String sql = "SELECT s.name FROM users u JOIN (SELECT u.name FROM orders) s ON TRUE";

        Query query = new Query("ListUserOrders", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals("Unknown source qualifier in query: u; the sources are orders", exception.getMessage());
    }

    /**
     * The derived-source forms outside this subset are rejected with their own
     * diagnostic: a write in a {@code WITH} clause
     * it may not stand in, one without {@code RETURNING} that is read, and one
     * that reads itself, a subquery source without an alias, a column list on a subquery alias,
     * either of them on a {@code LATERAL} source, which exposes its columns the
     * same way, a
     * body that states no supported query at all, which is classified inside
     * its own parentheses, a
     * column list on a {@code WITH} name that names more columns than its body
     * returns, and a derived source whose columns repeat a name, whether its
     * body or its column list states that name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "MANY|SELECT m.id FROM (WITH moved AS (UPDATE users SET name = $1 WHERE id = $2 RETURNING id)"
                + " SELECT id FROM moved) AS m"
                + "|WITH clause moved writes rows, which PostgreSQL allows only in the WITH of the"
                + " outermost statement; move it there.",
            "EXEC|WITH removed AS (DELETE FROM users WHERE id = $1)"
                + " DELETE FROM users USING removed WHERE users.id = $2"
                + "|WITH clause removed writes rows without RETURNING, so nothing can read from it;"
                + " add RETURNING with the columns to read.",
            "EXEC|WITH RECURSIVE added AS (INSERT INTO users (id) SELECT id FROM added RETURNING id)"
                + " UPDATE users SET name = $1 WHERE id = $2"
                + "|WITH RECURSIVE added writes rows, so it may not read itself.",
            "MANY|WITH rows AS (VALUES (1)) SELECT * FROM rows"
                + "|VALUES in WITH is not supported; write its rows as SELECT statements,"
                + " such as WITH rows AS (SELECT 1 AS id UNION ALL SELECT 2)",
            "MANY|WITH RECURSIVE n(id) AS (VALUES (1) UNION ALL SELECT id + 1 FROM n WHERE id < 3) SELECT id FROM n"
                + "|VALUES in WITH is not supported; write its rows as SELECT statements,"
                + " such as WITH n AS (SELECT 1 AS id UNION ALL SELECT 2)",
            "MANY|WITH \"My Rows\" AS (VALUES (1)) SELECT * FROM \"My Rows\""
                + "|VALUES in WITH is not supported; write its rows as SELECT statements,"
                + " such as WITH \"My Rows\" AS (SELECT 1 AS id UNION ALL SELECT 2)",
            "MANY|SELECT s.n FROM (SELECT id FROM users) AS s(n)"
                + "|A column list on s is not supported; alias the columns in its SELECT instead.",
            "MANY|SELECT v.n FROM (VALUES (1), (2)) AS v(n)"
                + "|VALUES in FROM is not supported; write its rows as SELECT statements,"
                + " such as (SELECT 1 AS id UNION ALL SELECT 2) AS v",
            "MANY|SELECT * FROM (VALUES (1), (2)) AS v"
                + "|VALUES in FROM is not supported; write its rows as SELECT statements,"
                + " such as (SELECT 1 AS id UNION ALL SELECT 2) AS v",
            "MANY|SELECT id FROM (SELECT id FROM users)"
                + "|A subquery in FROM requires an alias, such as (SELECT ...) AS recent.",
            "MANY|SELECT u.id FROM users u JOIN (SELECT user_id FROM orders) ON TRUE"
                + "|A subquery in FROM requires an alias, such as (SELECT ...) AS recent.",
            "MANY|SELECT u.id FROM users u JOIN LATERAL (SELECT u.id) ON TRUE"
                + "|A subquery in FROM requires an alias, such as (SELECT ...) AS recent.",
            "MANY|SELECT l.m FROM users u JOIN LATERAL (SELECT u.id) AS l(m) ON TRUE"
                + "|A column list on l is not supported; alias the columns in its SELECT instead.",
            "MANY|WITH recent (a, b, c) AS (SELECT id, total FROM orders) SELECT * FROM recent"
                + "|The column list of recent names 3 columns,"
                + " but its SELECT returns only 2.",
            "MANY|WITH pairs AS (SELECT u.id, p.id FROM users u JOIN profiles p"
                + " ON p.user_id = u.id) SELECT * FROM pairs"
                + "|Derived source pairs has more than one column named id;"
                + " give each a distinct alias.",
            "MANY|WITH c (name) AS (SELECT id, name FROM users) SELECT * FROM c"
                + "|Derived source c has more than one column named name;"
                + " give each a distinct alias.",
            "MANY|SELECT s.* FROM (SELECT id, name AS ID FROM users) s"
                + "|Derived source s has more than one column named ID;"
                + " give each a distinct alias."
        }
    )
    void shouldRejectExcludedDerivedSourceForm(QueryType type, String sql, String message) {
        Query query = new Query("ReadUsers", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A predicate subquery is analyzed by the clause rules of a read, so an
     * uncast placeholder of its {@code WHERE} is typed and named from the
     * column of its own source, in each subquery form the predicate rules
     * reach: {@code EXISTS} and its negation, {@code IN} and {@code NOT IN}
     * over a query, whatever the tested value is, and a comparison subquery as
     * either operand of any comparison operator. The subquery itself reaches
     * the database as written.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "EXISTS (SELECT 1 FROM orders WHERE total = :total)",
            "NOT EXISTS (SELECT 1 FROM orders WHERE total = :total)",
            "id IN (SELECT user_id FROM orders WHERE total = :total)",
            "id NOT IN (SELECT user_id FROM orders WHERE total = :total)",
            "lower(name) IN (SELECT user_id FROM orders WHERE total = :total)",
            "id = (SELECT user_id FROM orders WHERE total = :total)",
            "(SELECT user_id FROM orders WHERE total = :total) = id",
            "id > (SELECT user_id FROM orders WHERE total = :total)",
            "NOT (id IN (SELECT user_id FROM orders WHERE total = :total))"
        }
    )
    void shouldTypePredicateSubqueryPlaceholderFromItsOwnColumn(String predicate) {
        String sql = "SELECT id FROM users WHERE " + predicate;

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
        assertEquals(sql.replace(":total", "?"), model.executableSql());
    }

    /**
     * A predicate subquery of a join condition is analyzed as one of a
     * {@code WHERE} is, over the sources written up to that join.
     */
    @Test
    void shouldTypePredicateSubqueryPlaceholderOfAJoinCondition() {
        String sql = """
            SELECT u.id
            FROM users u
                     JOIN orders o ON o.user_id = u.id
                AND EXISTS (SELECT 1
                            FROM profiles p
                            WHERE p.user_id = u.id
                              AND p.nickname = :nickname)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUserOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "nickname", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * The {@code WHERE} of an {@code UPDATE} and of a {@code DELETE} analyzes
     * its predicate subqueries as a read's does, and the subquery reads the
     * write target as well as its own source.
     */
    @Test
    void shouldTypePredicateSubqueryPlaceholderOfAnUpdate() {
        String sql = """
            UPDATE users
            SET name = $1
            WHERE EXISTS (SELECT 1
                          FROM orders
                          WHERE orders.user_id = users.id
                            AND orders.total = $2)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ClearUserNames", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    @Test
    void shouldTypePredicateSubqueryPlaceholderOfADelete() {
        String sql = "DELETE FROM users WHERE id IN (SELECT user_id FROM orders WHERE total = $1)";

        QueryModel model = analyzer.analyze(
            new Query("DeleteOrderingUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
        assertEquals(sql.replace("$1", "?"), model.executableSql());
    }

    /**
     * A {@code DO UPDATE} predicate analyzes its subqueries over the inserted
     * table and {@code EXCLUDED}, so a subquery placeholder there is typed from
     * the subquery's own column and binds after the conflict assignments.
     */
    @Test
    void shouldTypePredicateSubqueryPlaceholderOfAConflictPredicate() {
        String sql = """
            INSERT INTO users (id, name)
            VALUES ($1, $2)
            ON CONFLICT (id) DO UPDATE SET name = $3
            WHERE EXISTS (SELECT 1
                          FROM orders
                          WHERE orders.user_id = users.id
                            AND orders.total = $4)
            """;

        QueryModel model = analyzer.analyze(
            new Query("CreateUser", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(4, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3, 4), model.bindingParameterIndexes());
    }

    /**
     * A subquery sees the sources of the query around it, so a placeholder
     * compared with a column of an enclosing level is typed from that column,
     * whether the query qualifies the column or not.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT u.id FROM users u"
                + " WHERE EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id AND u.name = :name)",
            "SELECT id FROM users"
                + " WHERE EXISTS (SELECT 1 FROM orders"
                + " WHERE orders.user_id = users.id AND name = :name)"
        }
    )
    void shouldTypeCorrelatedPlaceholderFromAnEnclosingSource(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListOrderingUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * An unqualified column resolves in the innermost level that has it, so a
     * column name an enclosing source also exposes is read from the subquery's
     * own source.
     */
    @Test
    void shouldResolveAnUnqualifiedColumnInTheInnermostLevelThatHasIt() {
        String sql = """
            WITH shadow AS (SELECT total AS id
                            FROM orders)
            SELECT u.id
            FROM users u
            WHERE EXISTS (SELECT 1 FROM shadow WHERE id = :id)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A qualified column resolves through the innermost source of that exposed
     * name, so a subquery source that reuses the alias of an enclosing source
     * is the one its own references read.
     */
    @Test
    void shouldResolveAReusedAliasInTheInnermostLevel() {
        String sql = "SELECT u.id FROM users u"
            + " WHERE EXISTS (SELECT 1 FROM orders u WHERE u.total = :total)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * One column name exposed by a source of two levels is ambiguous in
     * neither, because the reference resolves in the innermost level alone, as
     * PostgreSQL resolves it.
     */
    @Test
    void shouldAcceptOneColumnNameExposedByTwoLevels() {
        String sql = "SELECT o.id FROM orders o"
            + " WHERE EXISTS (SELECT 1 FROM profiles WHERE user_id = :userId)";

        QueryModel model = analyzer.analyze(
            new Query("ListOrders", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "userId", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /**
     * A column no level in scope exposes names every visible source, from the
     * innermost level outward.
     */
    @Test
    void shouldRejectAnUnknownColumnNamingEveryVisibleSource() {
        String sql = """
            SELECT u.id
            FROM users u
            WHERE EXISTS (SELECT 1
                          FROM orders o
                          WHERE EXISTS (SELECT 1
                                        FROM profiles p
                                        WHERE missing = :missing))
            """;

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Column not found in sources p, o, u: missing",
            exception.getMessage()
        );
    }

    /**
     * A column two sources of one level expose is ambiguous in that level,
     * whatever the levels around it expose.
     */
    @Test
    void shouldRejectAnAmbiguousColumnWithinOnePredicateSubqueryLevel() {
        String sql = "SELECT id FROM users"
            + " WHERE EXISTS (SELECT 1 FROM orders o JOIN profiles p ON p.user_id = o.user_id"
            + " WHERE user_id = :userId)";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Ambiguous column reference 'user_id' in sources: o, p",
            exception.getMessage()
        );
    }

    /**
     * A subquery inside a subquery is one more level, so its placeholders are
     * typed from its own source and from each enclosing one, in textual order.
     */
    @Test
    void shouldTypeNestedPredicateSubqueryPlaceholdersFromEveryLevel() {
        String sql = """
            SELECT u.id
            FROM users u
            WHERE EXISTS (SELECT 1
                          FROM orders o
                          WHERE EXISTS (SELECT 1
                                        FROM profiles p
                                        WHERE p.nickname = :nickname
                                          AND u.name = :name
                                          AND o.total = :total))
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "nickname", ColumnType.VARCHAR),
                new QueryParameter(2, "name", ColumnType.VARCHAR),
                new QueryParameter(3, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * One named placeholder typed in two levels is one parameter, bound at each
     * of its textual positions.
     */
    @Test
    void shouldShareOneParameterBetweenTwoLevelsOfOneName() {
        String sql = "SELECT id FROM users"
            + " WHERE id = :id AND EXISTS (SELECT 1 FROM orders WHERE user_id = :id)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    /**
     * Placeholders bind in the textual order of the query, so a placeholder of
     * a subquery binds before one written after it in the enclosing predicate,
     * whatever their indexes are.
     */
    @Test
    void shouldBindPredicateSubqueryParametersInTextualOrder() {
        String sql = "SELECT id FROM users"
            + " WHERE EXISTS (SELECT 1 FROM orders WHERE total = $2) AND name = $1";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                new QueryParameter(2, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 1), model.bindingParameterIndexes());
    }

    /**
     * A negated predicate states the operands of the predicate it negates, so
     * the predicate rules reach through {@code NOT} and type its placeholder.
     */
    @Test
    void shouldTypePlaceholderOfANegatedPredicate() {
        String sql = "SELECT id FROM users WHERE NOT (id = :id)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );

        assertEquals(List.of(1), model.bindingParameterIndexes());
    }

    /**
     * A predicate subquery states no result column of the query, so its
     * {@code SELECT} list accepts a literal, a wildcard, and a column beside
     * them, each reaching the database as written.
     */
    @ParameterizedTest
    @ValueSource(strings = { "1", "*", "orders.*", "1, orders.id, *" })
    void shouldAcceptPredicateSubquerySelectItems(String selectItems) {
        String sql = "SELECT id FROM users WHERE EXISTS (SELECT %s FROM orders WHERE total = :total)"
            .formatted(selectItems);

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "total", ColumnType.DECIMAL)),
            model.parameters()
        );
    }

    /**
     * A column the schema recorded without a mapped type is accepted in a
     * predicate subquery's {@code SELECT} list, because the subquery generates
     * no result column of that type.
     */
    @Test
    void shouldAcceptAnUnmappedColumnOfAPredicateSubquerySelectList() {
        String sql = "SELECT id FROM users"
            + " WHERE EXISTS (SELECT u.tags FROM users u WHERE u.name = :name)";

        QueryModel model = analyzer.analyze(
            new Query("ListUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            unsupportedTypeSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "name", ColumnType.VARCHAR)),
            model.parameters()
        );
    }

    /**
     * A direct column of a predicate subquery's {@code SELECT} list still
     * names a column of the sources in scope.
     */
    @Test
    void shouldRejectAnUnknownColumnOfAPredicateSubquerySelectList() {
        String sql = "SELECT id FROM users WHERE EXISTS (SELECT missing FROM orders)";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Column not found in sources orders, users: missing",
            exception.getMessage()
        );
    }

    /**
     * A predicate subquery is classified inside its own parentheses as a
     * top-level read is, and a set operation there states no result column of
     * the analyzed query, so each of its branches follows the
     * predicate-subquery rules in every form the predicate rules reach, of a
     * read and of a write alike: a branch reads an outer column, each branch's
     * {@code WHERE} types and names its own placeholder, the placeholders bind
     * in textual order, and the {@code LIMIT} paging the list's result is an
     * {@code INTEGER}.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "MANY|SELECT id FROM users"
                + " WHERE EXISTS (SELECT 1 FROM profiles"
                + " WHERE nickname = $1 AND user_id = users.id"
                + " UNION SELECT 1 FROM orders WHERE total = $2 ORDER BY 1 LIMIT $3)",
            "MANY|SELECT id FROM users"
                + " WHERE id IN (SELECT user_id FROM profiles"
                + " WHERE nickname = $1 AND user_id = users.id"
                + " UNION SELECT user_id FROM orders WHERE total = $2 ORDER BY 1 LIMIT $3)",
            "MANY|SELECT id FROM users"
                + " WHERE id = (SELECT user_id FROM profiles"
                + " WHERE nickname = $1 AND user_id = users.id"
                + " INTERSECT SELECT user_id FROM orders WHERE total = $2 ORDER BY 1 LIMIT $3)",
            "EXEC|DELETE FROM users"
                + " WHERE id IN (SELECT user_id FROM profiles"
                + " WHERE nickname = $1 AND user_id = users.id"
                + " UNION ALL SELECT user_id FROM orders WHERE total = $2 ORDER BY 1 LIMIT $3)"
        }
    )
    void shouldAnalyzeASetOperationInsideAPredicateSubquery(QueryType type, String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ReadUsers", type, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "nickname", ColumnType.VARCHAR),
                new QueryParameter(2, "total", ColumnType.DECIMAL),
                rowCount(3, "limit")
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * The common table expressions a write declares are in scope of its
     * predicate subqueries, so a subquery source may read one and its
     * placeholders are typed from that derived source's columns.
     */
    @Test
    void shouldResolveAWriteCommonTableExpressionInsideItsPredicateSubquery() {
        String sql = """
            WITH recent AS (SELECT user_id
                            FROM orders
                            WHERE total = $1)
            DELETE FROM users
            WHERE id IN (SELECT user_id FROM recent WHERE user_id = $2)
            """;

        QueryModel model = analyzer.analyze(
            new Query("DeleteRecentUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "total", ColumnType.DECIMAL),
                new QueryParameter(2, "user_id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A source an {@code UPDATE ... FROM} clause adds is in scope of the
     * update's {@code WHERE}, so a placeholder compared with one of its columns
     * is typed and named from that column.
     */
    @Test
    void shouldTypeUpdateWhereParameterFromAnAddedSourceColumn() {
        String sql = """
            UPDATE users u
            SET name = :name
            FROM profiles p
            WHERE p.user_id = u.id
              AND p.nickname = :nickname
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameProfiledUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.table());
        assertTrue(model.columns().isEmpty());

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A source a {@code DELETE ... USING} clause adds is in scope of the
     * delete's {@code WHERE} and of its {@code RETURNING} clause, and the
     * executable SQL keeps the clause as the query writes it.
     */
    @Test
    void shouldTypeDeleteWhereParameterFromAUsingSourceColumn() {
        String sql = """
            DELETE FROM users u
            USING profiles p
            WHERE p.user_id = u.id
              AND p.nickname = :nickname
            RETURNING u.id, p.nickname
            """;

        QueryModel model = analyzer.analyze(
            new Query("DeleteProfiledUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "nickname", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(
            """
                DELETE FROM users u
                USING profiles p
                WHERE p.user_id = u.id
                  AND p.nickname = ?
                RETURNING u.id, p.nickname
                """,
            model.executableSql()
        );
    }

    /**
     * A join inside an {@code UPDATE ... FROM} clause types its own
     * {@code ON} placeholders from the columns of the joined sources, and the
     * joined source is in scope of the update's {@code WHERE}.
     */
    @Test
    void shouldTypeJoinConditionParameterOfAnUpdateFromClause() {
        String sql = """
            UPDATE users u
            SET name = $1
            FROM profiles p
            JOIN orders o ON o.user_id = p.user_id
                AND o.total = $2
            WHERE u.id = p.user_id
              AND u.id = $3
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameOrderingUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "total", ColumnType.DECIMAL),
                new QueryParameter(3, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());
    }

    /**
     * An {@code UPDATE ... FROM} clause may write its sources as a
     * comma-separated list, which is PostgreSQL's own form of the clause, and
     * each of them is in scope of the update's {@code WHERE}.
     */
    @Test
    void shouldResolveCommaSeparatedUpdateFromSources() {
        String sql = """
            UPDATE users u
            SET name = :name
            FROM profiles p, orders o
            WHERE p.user_id = u.id
              AND o.user_id = u.id
              AND o.total = :total
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameOrderingUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A subquery source of an {@code UPDATE ... FROM} clause is a derived
     * source whose columns are its body's result columns, which the update's
     * {@code WHERE} and {@code RETURNING} read, while the body types its own
     * placeholders from its own columns.
     */
    @Test
    void shouldResolveSubquerySourceOfAnUpdateFromClause() {
        String sql = """
            UPDATE users u
            SET name = recent.nickname
            FROM (SELECT p.user_id, p.nickname
                  FROM profiles p
                  WHERE p.nickname = :nickname) recent
            WHERE u.id = recent.user_id
            RETURNING u.id, recent.nickname
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameUsersFromProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "nickname", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(
            """
                UPDATE users u
                SET name = recent.nickname
                FROM (SELECT p.user_id, p.nickname
                      FROM profiles p
                      WHERE p.nickname = ?) recent
                WHERE u.id = recent.user_id
                RETURNING u.id, recent.nickname
                """,
            model.executableSql()
        );
    }

    /**
     * A {@code USING} source that names a common table expression of the delete
     * reads that expression, so its columns are the body's own columns and the
     * body types its placeholders from them.
     */
    @Test
    void shouldResolveCommonTableExpressionSourceOfADeleteUsingClause() {
        String sql = """
            WITH top_orders AS (SELECT user_id, total
                                FROM orders
                                WHERE total = :total)
            DELETE FROM users u
            USING top_orders
            WHERE top_orders.user_id = u.id
              AND u.id = :id
            RETURNING u.id, top_orders.total
            """;

        QueryModel model = analyzer.analyze(
            new Query("DeleteTopOrderUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "total", ColumnType.DECIMAL),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A join condition inside an {@code UPDATE ... FROM} clause sees only the
     * sources of the comma-separated item it joins onto, up to its own joined
     * source, as PostgreSQL scopes it, so neither the target nor an earlier
     * comma-separated source is a known qualifier there.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "UPDATE users u SET name = $1 FROM profiles p JOIN orders o ON o.user_id = u.id"
                + " WHERE u.id = p.user_id|u; the sources are p, o",
            "UPDATE users u SET name = $1 FROM profiles p, orders o"
                + " JOIN users x ON x.id = p.user_id WHERE u.id = o.user_id|p; the sources are o, x"
        }
    )
    void shouldRejectAnUpdateFromJoinConditionOutsideItsJoinGroup(String sql, String qualifier) {
        Query query = new Query("RenameUsers", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Unknown source qualifier in query: " + qualifier,
            exception.getMessage()
        );
    }

    /**
     * A returned column of a joined write takes the nullability of its schema
     * column, and every column of a left-joined source is nullable, because an
     * unmatched row reads it as {@code NULL}.
     */
    @Test
    void shouldResolveNullabilityOfJoinedWriteReturningColumns() {
        String sql = """
            UPDATE users u
            SET name = :name
            FROM profiles p
            LEFT JOIN orders o ON o.user_id = p.user_id
            WHERE p.user_id = u.id
            RETURNING u.id, u.name, o.id AS order_id, o.total
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameProfiledUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true),
                new QueryColumn("order_id", ColumnType.BIGINT, true),
                new QueryColumn("total", ColumnType.DECIMAL, true)
            ),
            model.columns()
        );
    }

    /**
     * A {@code RIGHT JOIN} inside an {@code UPDATE ... FROM} clause
     * null-extends the earlier sources of its group, so every column returned
     * from them is nullable, while its own joined source and the target, which
     * is in no join group, keep their schema nullability.
     */
    @Test
    void shouldResolveNullabilityOfARightJoinedUpdateFromClause() {
        String sql = """
            UPDATE users u
            SET name = :name
            FROM profiles p
            RIGHT JOIN orders o ON o.user_id = p.user_id
            WHERE u.id = o.user_id
            RETURNING u.id, p.id AS profile_id, o.id AS order_id
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameOrderingUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("profile_id", ColumnType.BIGINT, true),
                new QueryColumn("order_id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A {@code CROSS JOIN} and a comma-separated item inside an
     * {@code UPDATE ... FROM} clause add their sources with no condition of
     * their own, and the update's {@code WHERE} reads each of them.
     */
    @Test
    void shouldResolveCrossAndCommaJoinedUpdateFromSources() {
        String sql = """
            UPDATE users u
            SET name = :name
            FROM profiles p
            CROSS JOIN orders o, users x
            WHERE u.id = p.user_id
              AND o.user_id = x.id
              AND o.total = :total
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameOrderingUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "total", ColumnType.DECIMAL)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * {@code RETURNING <target>.*} returns the complete row of the write
     * target, so it carries the target table's shared row identity on a joined
     * and on a single-table insert, update, and delete alike.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users AS u (id, name) VALUES ($1, $2) RETURNING u.*",
            "UPDATE users u SET name = $1 WHERE u.id = $2 RETURNING u.*",
            "DELETE FROM users u WHERE u.id = $1 RETURNING u.*",
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id RETURNING u.*",
            "DELETE FROM users u USING profiles p WHERE p.user_id = u.id RETURNING u.*"
        }
    )
    void shouldResolveRowTableForATargetWildcardOfAWrite(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("WriteUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals("users", model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("name", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A target wildcard written beside another returned column embeds the
     * target's row in its own position, which is a result specific to the query
     * rather than the target's shared row.
     */
    @Test
    void shouldNotResolveRowTableForATargetWildcardBesideAnotherColumn() {
        String sql = """
            UPDATE users u
            SET name = :name
            FROM profiles p
            WHERE p.user_id = u.id
            RETURNING u.*, p.nickname
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameProfiledUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                usersRow("u"),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A bare target wildcard of a single-table write written beside another
     * returned column embeds the target's row the same way, named after the
     * name the write exposes for its target.
     */
    @Test
    void shouldEmbedTheTargetRowOfABareReturningWildcardBesideAnotherColumn() {
        String sql = "UPDATE users SET name = :name WHERE id = :id RETURNING *, id";

        QueryModel model = analyzer.analyze(
            new Query("RenameUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                usersRow("users"),
                new QueryColumn("id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * An aliased cast returned beside a direct column is one result column of
     * the cast type, named after its alias and nullable because the comparison
     * it casts is no operand sqlcj knows to read no {@code NULL}, in either
     * cast spelling and with or without {@code AS}. The clause is a column
     * list, so it keeps the query's own result rather than the target's row.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO users (id) VALUES ($1) ON CONFLICT (id) DO UPDATE"
                + " SET name = EXCLUDED.name RETURNING id, (xmax = 0)::boolean AS inserted",
            "INSERT INTO users (id) VALUES ($1) ON CONFLICT (id) DO UPDATE"
                + " SET name = EXCLUDED.name RETURNING id, CAST((xmax = 0) AS boolean) AS inserted",
            "INSERT INTO users (id) VALUES ($1) ON CONFLICT (id) DO UPDATE"
                + " SET name = EXCLUDED.name RETURNING id, (xmax = 0)::boolean inserted"
        }
    )
    void shouldTypeACastReturningItemByItsCast(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("inserted", ColumnType.BOOLEAN, true)
            ),
            model.columns()
        );

        assertNull(model.rowTable());
    }

    /**
     * A target wildcard written beside a returned cast embeds the target's row
     * in its own position, as it does beside a direct column, and the cast is
     * the result column after it.
     */
    @Test
    void shouldEmbedTheTargetRowBesideACastReturningItem() {
        String sql = """
            INSERT INTO users (id, name) VALUES (:id, :name)
            ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
            RETURNING *, (xmax = 0)::boolean AS inserted
            """;

        QueryModel model = analyzer.analyze(
            new Query("UpsertUser", QueryType.ONE, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                usersRow("users"),
                new QueryColumn("inserted", ColumnType.BOOLEAN, true)
            ),
            model.columns()
        );
    }

    /**
     * A returned cast reads {@code NULL} exactly where its operand does, which
     * it resolves against the write's sources: a {@code NOT NULL} column of the
     * target or of an added source is non-null, and a nullable column and a
     * column of a null-extended added source are nullable.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "INSERT INTO users (id) VALUES ($1) RETURNING id::text AS v|false",
            "INSERT INTO users (id, name) VALUES ($1, $2) RETURNING name::text AS v|true",
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id"
                + " RETURNING p.user_id::text AS v|false",
            "UPDATE users u SET name = $1 FROM profiles p"
                + " LEFT JOIN orders o ON o.user_id = p.user_id"
                + " WHERE p.user_id = u.id RETURNING o.id::text AS v|true",
            "DELETE FROM users WHERE id = $1 RETURNING id::text AS v|false",
            "DELETE FROM users u USING profiles p WHERE p.user_id = u.id"
                + " RETURNING p.nickname::text AS v|true"
        }
    )
    void shouldResolveNullnessOfACastReturningItem(String sql, boolean nullable) {
        QueryModel model = analyzer.analyze(
            new Query("WriteUsers", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(new QueryColumn("v", ColumnType.TEXT, nullable)),
            model.columns()
        );
    }

    /** A returned cast may name a declared enum type. */
    @Test
    void shouldResolveEnumCastReturningItem() {
        String sql = "UPDATE stages SET handle = :h RETURNING handle::stage_setting AS s";

        QueryModel model = analyzer.analyze(
            new Query("UpdateStage", QueryType.MANY, sql),
            PARSER.parse(sql),
            enumSchema
        );

        assertEquals(
            List.of(new QueryColumn("s", ColumnType.ENUM, true, "stage_setting")),
            model.columns()
        );
    }

    /** A returned cast of a one-dimensional array is an array column. */
    @Test
    void shouldResolveArrayCastReturningItem() {
        String sql = "UPDATE stages SET handle = :h RETURNING handle::text[] AS labels";

        QueryModel model = analyzer.analyze(
            new Query("UpdateStage", QueryType.MANY, sql),
            PARSER.parse(sql),
            arraySchema
        );

        assertEquals(
            List.of(new QueryColumn("labels", ColumnType.TEXT, true, null, true)),
            model.columns()
        );
    }

    /**
     * A returned cast names one result column, so it requires an alias, which
     * is rejected naming the cast as the query writes it, and a cast type sqlcj
     * does not map is rejected naming the result column and the declared type,
     * as a cast projection reports it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "INSERT INTO users (id) VALUES ($1) RETURNING (xmax = 0)::boolean"
                + "|(xmax = 0)::boolean requires a result alias,"
                + " such as (xmax = 0)::boolean AS <alias>.",
            "DELETE FROM users WHERE id = $1 RETURNING id::text"
                + "|id::text requires a result alias, such as id::text AS <alias>.",
            "INSERT INTO users (id) VALUES ($1) RETURNING id::money AS i"
                + "|Result column 'i' has unsupported cast type MONEY"
        }
    )
    void shouldRejectUnsupportedCastReturningItem(String sql, String message) {
        Query query = new Query("WriteUser", QueryType.ONE, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, schema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * The only complete row a joined write returns is its target's, so a bare
     * {@code *} and a wildcard of another source are rejected naming what to
     * write instead, and a wildcard carries no alias.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id RETURNING *"
                + "|RETURNING * is not supported with UPDATE ... FROM or DELETE ... USING;"
                + " write RETURNING u.* for the target's row.",
            "DELETE FROM users USING profiles p WHERE p.user_id = users.id RETURNING *"
                + "|RETURNING * is not supported with UPDATE ... FROM or DELETE ... USING;"
                + " write RETURNING users.* for the target's row.",
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id RETURNING p.*"
                + "|RETURNING p.* is not supported; return the columns of p by name.",
            "DELETE FROM users u USING profiles p WHERE p.user_id = u.id RETURNING p.*"
                + "|RETURNING p.* is not supported; return the columns of p by name.",
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id RETURNING u.* AS x"
                + "|RETURNING u.* must not be aliased."
        }
    )
    void shouldRejectAnUnsupportedJoinedWriteReturningWildcard(String sql, String message) {
        Query query = new Query("WriteUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * PostgreSQL 18 returns the row before and after a write as {@code old} and
     * {@code new}, which are no sources. A column of one takes its type from a
     * cast, so the message names that cast.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "UPDATE users SET name = $1 WHERE id = $2 RETURNING old.name AS previous"
                + "|RETURNING old.name needs a cast and an alias, such as (old.name)::<type> AS old_name",
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id RETURNING u.id, new.name"
                + "|RETURNING new.name needs a cast and an alias, such as (new.name)::<type> AS new_name",
            "UPDATE users u SET name = $1 FROM profiles p WHERE p.user_id = u.id RETURNING old.*"
                + "|RETURNING old.* is not supported; return the columns of old by name."
        }
    )
    void shouldSayWhatToWriteForTheRowBeforeOrAfterAWrite(String sql, String message) {
        Query query = new Query("RenameUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * The sources of a joined write expose distinct names, the target's name
     * included, because a repeated name would make every reference to it
     * ambiguous.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "UPDATE users u SET name = $1 FROM profiles u WHERE u.user_id = $2|u",
            "DELETE FROM users u USING profiles p, orders p WHERE p.user_id = u.id|p"
        }
    )
    void shouldRejectARepeatedJoinedWriteSourceName(String sql, String name) {
        Query query = new Query("WriteUsers", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Duplicate source name in query: " + name,
            exception.getMessage()
        );
    }

    /**
     * The placeholders of a joined write bind in the textual order of the
     * query, across its {@code SET} assignments, its {@code FROM} sources, and
     * its {@code WHERE} predicate, whatever their indexes are.
     */
    @Test
    void shouldBindJoinedUpdateParametersInTextualOrder() {
        String sql = """
            UPDATE users u
            SET name = $2
            FROM (SELECT user_id
                  FROM profiles
                  WHERE nickname = $3) recent
            WHERE u.id = recent.user_id
              AND u.id = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameRecentUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "id", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(3, "nickname", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(2, 3, 1), model.bindingParameterIndexes());
    }

    /**
     * One named placeholder written in a joined write's {@code SET} clause and
     * in its {@code WHERE} predicate is one parameter, bound at each of its
     * textual positions, beside the parameter a join condition types.
     */
    @Test
    void shouldShareOneNamedParameterAcrossAJoinedUpdate() {
        String sql = """
            UPDATE users u
            SET name = :nickname
            FROM profiles p
            JOIN orders o ON o.user_id = p.user_id
                AND o.total = :total
            WHERE p.nickname = :nickname
              AND u.id = :id
            """;

        QueryModel model = analyzer.analyze(
            new Query("RenameOrderingUsers", QueryType.EXEC, sql),
            PARSER.parse(sql),
            joinSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "nickname", ColumnType.VARCHAR).asNullable(),
                new QueryParameter(2, "total", ColumnType.DECIMAL),
                new QueryParameter(3, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 1, 3), model.bindingParameterIndexes());
    }

    /**
     * Each set operator, written with and without {@code ALL}, combines the
     * branches into one result whose column takes the leftmost branch's name,
     * the type both branches state, and the nullability of its own operator: a
     * {@code UNION} column reads {@code NULL} where either branch's does, an
     * {@code INTERSECT} column only where every branch's does, and an
     * {@code EXCEPT} column where its left side's does, because it returns rows
     * of that side alone.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "UNION|id|parent_id|true",
            "UNION ALL|id|parent_id|true",
            "UNION|parent_id|id|true",
            "UNION ALL|id|id|false",
            "INTERSECT|id|parent_id|false",
            "INTERSECT ALL|parent_id|id|false",
            "INTERSECT|parent_id|parent_id|true",
            "EXCEPT|id|parent_id|false",
            "EXCEPT ALL|parent_id|id|true"
        }
    )
    void shouldAnalyzeEachSetOperator(
        String operator,
        String first,
        String second,
        boolean nullable
    ) {
        String sql = "SELECT %s AS value FROM users %s SELECT %s FROM users"
            .formatted(first, operator, second);

        QueryModel model = analyzer.analyze(
            new Query("ListValues", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("users", model.table());

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.BIGINT, nullable)),
            model.columns()
        );

        assertNull(model.rowTable());

        assertTrue(model.parameters().isEmpty());
    }

    /**
     * {@code INTERSECT} binds more tightly than {@code UNION} and
     * {@code EXCEPT}, as it does in PostgreSQL, so consecutive
     * {@code INTERSECT} branches are one group before the remaining operators
     * fold left to right. A plain left-to-right fold of
     * {@code A UNION B INTERSECT C} would read the first row as not nullable.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "parent_id|UNION|parent_id|INTERSECT|id|true",
            "id|UNION|parent_id|INTERSECT|parent_id|true",
            "id|UNION|id|INTERSECT|parent_id|false",
            "parent_id|EXCEPT|parent_id|INTERSECT|id|true",
            "id|EXCEPT|parent_id|INTERSECT|parent_id|false"
        }
    )
    void shouldGroupIntersectBranchesBeforeTheOtherOperators(
        String first,
        String firstOperator,
        String second,
        String secondOperator,
        String third,
        boolean nullable
    ) {
        String sql = "SELECT %s AS value FROM users %s SELECT %s FROM users %s SELECT %s FROM users"
            .formatted(first, firstOperator, second, secondOperator, third);

        QueryModel model = analyzer.analyze(
            new Query("ListValues", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.BIGINT, nullable)),
            model.columns()
        );
    }

    /**
     * Each column of a set operation takes the type PostgreSQL 16 resolves the
     * branches' types to where sqlcj states it exactly: two scalar numeric
     * types and two scalar date and time types resolve to the wider, in either
     * branch order, and two scalar character types resolve to the first
     * branch's, blank-padded or not, because each converts implicitly to the
     * other.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "score|visits|INTEGER",
            "visits|parent_id|BIGINT",
            "parent_id|balance|DECIMAL",
            "balance|ratio|REAL",
            "ratio|weight|DOUBLE_PRECISION",
            "weight|score|DOUBLE_PRECISION",
            "score|weight|DOUBLE_PRECISION",
            "visits|score|INTEGER",
            "birth_date|created_at|TIMESTAMP",
            "created_at|updated_at|TIMESTAMP_WITH_TIME_ZONE",
            "updated_at|birth_date|TIMESTAMP_WITH_TIME_ZONE",
            "created_at|birth_date|TIMESTAMP",
            "name|bio|VARCHAR",
            "bio|name|TEXT",
            "code|bio|VARCHAR",
            "name|name|VARCHAR"
        }
    )
    void shouldResolveSetOperationColumnTypeAcrossBranches(
        String first,
        String second,
        ColumnType type
    ) {
        String sql = "SELECT %s AS value FROM users UNION SELECT %s FROM users"
            .formatted(first, second);

        QueryModel model = analyzer.analyze(
            new Query("ListValues", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn("value", type, true)),
            model.columns()
        );
    }

    /**
     * One type both branches state resolves to itself, its enum type and its
     * array spelling included, which no widening rule reads.
     */
    @Test
    void shouldResolveOneSetOperationColumnTypeToItself() {
        String enumSql = "SELECT role AS value FROM users UNION SELECT role FROM users";

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.ENUM, true, "user_role")),
            analyzer.analyze(
                new Query("ListValues", QueryType.MANY, enumSql),
                PARSER.parse(enumSql),
                setOperationSchema
            ).columns()
        );

        String arraySql = "SELECT labels AS value FROM users INTERSECT SELECT labels FROM users";

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.VARCHAR, true, null, true)),
            analyzer.analyze(
                new Query("ListValues", QueryType.MANY, arraySql),
                PARSER.parse(arraySql),
                setOperationSchema
            ).columns()
        );

        String enumArraySql = "SELECT past_roles AS value FROM users"
            + " UNION SELECT past_roles FROM users";

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.ENUM, true, "user_role", true)),
            analyzer.analyze(
                new Query("ListValues", QueryType.MANY, enumArraySql),
                PARSER.parse(enumArraySql),
                setOperationSchema
            ).columns()
        );
    }

    /**
     * A column whose branches state types this subset resolves to no single
     * type is rejected naming the column, both types as PostgreSQL spells them,
     * and the cast that states one type for every branch, because an inferred
     * type that is not PostgreSQL's own would model the result wrongly.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "score|active|smallint|boolean",
            "visits|external_id|integer|uuid",
            "parent_id|name|bigint|varchar",
            "balance|bio|numeric|text",
            "ratio|avatar|real|bytea",
            "weight|payload|double precision|json",
            "birth_date|document|date|jsonb",
            "opened_at|created_at|time|timestamp",
            "updated_at|labels|timestamptz|varchar[]",
            "code|scores|bpchar|integer[]",
            "role|state|user_role|user_state",
            "past_roles|role|user_role[]|user_role",
            "labels|name|varchar[]|varchar"
        }
    )
    void shouldRejectUnresolvableSetOperationColumnType(
        String first,
        String second,
        String firstType,
        String secondType
    ) {
        String sql = "SELECT %s AS value FROM users UNION SELECT %s FROM users"
            .formatted(first, second);
        Query query = new Query("ListValues", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(
            "Set operation column value has types %s and %s;"
                .formatted(firstType, secondType)
                + " cast it to one type in every branch, such as value::" + firstType,
            exception.getMessage()
        );
    }

    /**
     * The branches of a set operation pair their columns by position, so each
     * must select the number of columns the leftmost branch selects, and a
     * wildcard counts as the columns it expands to. The rejection names the
     * first branch that differs.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT id, name FROM users UNION SELECT id FROM users|2|2|1",
            "SELECT id FROM users UNION SELECT id FROM users UNION SELECT id, name FROM users|1|3|2",
            "SELECT * FROM profiles EXCEPT SELECT id FROM profiles|3|2|1"
        }
    )
    void shouldRejectDifferentSetOperationColumnCounts(
        String sql,
        int expected,
        int branch,
        int selected
    ) {
        Query query = new Query("ListValues", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(
            "Every branch of a set operation must select the same number of columns;"
                + " the first selects %d and branch %d selects %d.".formatted(
                    expected,
                    branch,
                    selected
                ),
            exception.getMessage()
        );
    }

    /**
     * The leftmost branch names the result columns, so a cast and a typed
     * aggregate of any other branch may omit the alias each requires of a read.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT name AS label FROM users UNION SELECT 'anonymous'::text FROM users"
                + "|label|VARCHAR|true",
            "SELECT visits AS total FROM users UNION SELECT COUNT(*) FROM users"
                + "|total|BIGINT|true",
            "SELECT visits AS total FROM users UNION SELECT MAX(score) FROM users"
                + "|total|INTEGER|true"
        }
    )
    void shouldAcceptAnUnaliasedCastOrAggregateOutsideTheLeftmostBranch(
        String sql,
        String name,
        ColumnType type,
        boolean nullable
    ) {
        QueryModel model = analyzer.analyze(
            new Query("ListValues", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn(name, type, nullable)),
            model.columns()
        );
    }

    /**
     * The leftmost branch names the result columns, so its own cast still
     * requires an alias, while its aggregate names the result column after the
     * name PostgreSQL gives it.
     */
    @Test
    void shouldNameAnUnaliasedAggregateInTheLeftmostBranch() {
        String sql = "SELECT COUNT(*) FROM users UNION SELECT visits AS total FROM users";

        QueryModel model = analyzer.analyze(
            new Query("ListValues", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn("count", ColumnType.BIGINT, true)),
            model.columns()
        );
    }

    /**
     * The leftmost branch names the result columns, so its own cast still
     * requires an alias.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT 'anonymous'::text FROM users UNION SELECT name AS label FROM users"
                + "|A cast projection requires a result alias,"
                + " such as SUM(amount)::numeric AS total."
        }
    )
    void shouldRequireAResultAliasInTheLeftmostBranch(String sql, String message) {
        Query query = new Query("ListValues", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A set operation whose every branch returns one table's complete row
     * returns that table's shared row record, so the whole-row reads of a
     * package stay one result type.
     */
    @Test
    void shouldReturnTheSharedRowRecordWhenEveryBranchReturnsOneTablesRow() {
        String sql = "SELECT * FROM profiles UNION SELECT * FROM profiles WHERE id > $1";

        QueryModel model = analyzer.analyze(
            new Query("ListProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("profiles", model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A set operation any branch of which returns a result of its own returns
     * flat columns, and a wildcard beside another item embeds no row there,
     * because a set operation's column belongs to no one source.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT * FROM profiles UNION SELECT id, user_id, nickname FROM profiles",
            "SELECT id, user_id, nickname FROM profiles UNION SELECT * FROM profiles"
        }
    )
    void shouldReturnFlatColumnsWhenABranchReturnsItsOwnResult(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A wildcard written beside another item embeds one row of its source in a
     * read, while a set operation resolves the columns the wildcard expands to,
     * so the result is flat.
     */
    @Test
    void shouldResolveTheExpandedColumnsOfAWildcardBesideAnotherItem() {
        String sql = """
            SELECT p.*,
                   0::bigint AS extra
            FROM profiles p
            UNION
            SELECT p.*,
                   p.user_id
            FROM profiles p
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListProfiles", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("user_id", ColumnType.BIGINT, false),
                new QueryColumn("nickname", ColumnType.VARCHAR, true),
                new QueryColumn("extra", ColumnType.BIGINT, true)
            ),
            model.columns()
        );
    }

    /**
     * The placeholders of every branch are typed by that branch's own clause
     * rules and bind in the textual order the parser reported, and a trailing
     * {@code LIMIT} and {@code OFFSET} page the whole result, which the parser
     * reports on the last branch without an {@code ORDER BY} and on the set
     * operation itself with one.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            """
                SELECT id FROM users WHERE name = $1
                UNION
                SELECT id FROM profiles WHERE nickname = $2
                LIMIT $3 OFFSET $4
                """,
            """
                SELECT id FROM users WHERE name = $1
                UNION
                SELECT id FROM profiles WHERE nickname = $2
                ORDER BY id
                LIMIT $3 OFFSET $4
                """
        }
    )
    void shouldBindSetOperationParametersInTextualOrder(String sql) {
        QueryModel model = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR),
                rowCount(3, "limit"),
                rowCount(4, "offset")
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3, 4), model.bindingParameterIndexes());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );
    }

    /**
     * One named placeholder written in two branches is one parameter, bound at
     * each of its textual positions, as it is inside one {@code SELECT}.
     */
    @Test
    void shouldShareOneNamedParameterAcrossSetOperationBranches() {
        String sql = """
            SELECT id FROM users WHERE name = :handle
            UNION ALL
            SELECT id FROM profiles WHERE nickname = :handle
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "handle", ColumnType.VARCHAR)),
            model.parameters()
        );

        assertEquals(List.of(1, 1), model.bindingParameterIndexes());
    }

    /**
     * An {@code ORDER BY} of a set operation's result may name a result column,
     * compared ignoring case, or a position, and every other item reaches the
     * database as written.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "ORDER BY value",
            "ORDER BY VALUE",
            "ORDER BY value DESC",
            "ORDER BY 1",
            "ORDER BY lower(value)"
        }
    )
    void shouldAcceptASetOperationOrderingOfItsResultColumns(String ordering) {
        String sql = "SELECT name AS value FROM users UNION SELECT nickname FROM profiles "
            + ordering;

        QueryModel model = analyzer.analyze(
            new Query("ListValues", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.VARCHAR, true)),
            model.columns()
        );
    }

    /**
     * An {@code ORDER BY} column of a set operation's result that names no
     * result column, a qualified reference to one included, is rejected as
     * PostgreSQL restricts such an ordering, naming the item as written and a
     * result column to order by.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "ORDER BY name|name",
            "ORDER BY name DESC|name DESC",
            "ORDER BY users.value|users.value"
        }
    )
    void shouldRejectASetOperationOrderingOutsideItsResultColumns(
        String ordering,
        String written
    ) {
        String sql = "SELECT name AS value FROM users UNION SELECT nickname FROM profiles "
            + ordering;
        Query query = new Query("ListValues", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(
            "ORDER BY %s must name a result column of the set operation, such as ORDER BY value."
                .formatted(written),
            exception.getMessage()
        );
    }

    /**
     * A {@code WITH} clause written before a set operation belongs to the whole
     * list, so every branch reads it, and its own body's placeholders are typed
     * by its clause rules.
     */
    @Test
    void shouldAnalyzeACommonTableExpressionBeforeASetOperation() {
        String sql = """
            WITH recent AS (SELECT id, nickname
                            FROM profiles
                            WHERE nickname = $1)
            SELECT id
            FROM recent
            UNION
            SELECT id
            FROM recent
            WHERE nickname = $2
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListRecentIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("recent", model.table());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "nickname", ColumnType.VARCHAR),
                new QueryParameter(2, "nickname", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A branch written in parentheses is the query it encloses: a set operation
     * of its own, which states the grouping the parentheses write, or a plain
     * {@code SELECT} with a {@code WITH} list of its own. A parenthesized
     * top-level set operation is the set operation it encloses, as a
     * parenthesized read is the read it encloses.
     */
    @Test
    void shouldAnalyzeAParenthesizedSetOperationBranch() {
        String nested = """
            SELECT id AS value
            FROM users
            UNION
            (SELECT parent_id FROM users INTERSECT SELECT parent_id FROM users)
            """;

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.BIGINT, true)),
            analyzer.analyze(
                new Query("ListValues", QueryType.MANY, nested),
                PARSER.parse(nested),
                setOperationSchema
            ).columns()
        );

        String withBranch = """
            SELECT id
            FROM users
            UNION
            (WITH recent AS (SELECT id FROM profiles) SELECT id FROM recent)
            """;

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            analyzer.analyze(
                new Query("ListIds", QueryType.MANY, withBranch),
                PARSER.parse(withBranch),
                setOperationSchema
            ).columns()
        );

        String parenthesized = "(SELECT id FROM users UNION SELECT parent_id FROM users)";

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
            analyzer.analyze(
                new Query("ListIds", QueryType.MANY, parenthesized),
                PARSER.parse(parenthesized),
                setOperationSchema
            ).columns()
        );
    }

    /**
     * A nested set operation written in parentheses carries the
     * {@code ORDER BY}, {@code LIMIT}, and {@code OFFSET} the parser reports on
     * it, so its own result column check and its own pagination rules apply to
     * them, beside the parameters the other branches type, and every parameter
     * binds in the textual order the parser reported.
     */
    @Test
    void shouldResolveTheOwnClausesOfANestedSetOperationBranch() {
        String sql = """
            SELECT id FROM users WHERE name = $1
            UNION
            (SELECT id FROM profiles
             UNION
             SELECT user_id FROM profiles
             ORDER BY id
             LIMIT $2 OFFSET $3)
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListIds", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "name", ColumnType.VARCHAR),
                rowCount(2, "limit"),
                rowCount(3, "offset")
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2, 3), model.bindingParameterIndexes());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );
    }

    /**
     * An {@code ORDER BY} column of a nested set operation that names no result
     * column of that nested list is rejected as one of the top-level list is,
     * naming the item as written and a result column of the nested list to
     * order by.
     */
    @Test
    void shouldRejectANestedSetOperationOrderingOutsideItsResultColumns() {
        String sql = """
            SELECT name AS value FROM users
            UNION
            (SELECT nickname FROM profiles
             UNION
             SELECT nickname FROM profiles
             ORDER BY name)
            """;
        Query query = new Query("ListValues", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(
            "ORDER BY name must name a result column of the set operation,"
                + " such as ORDER BY nickname.",
            exception.getMessage()
        );
    }

    /**
     * A set operation produces rows, so it must be declared with a result
     * annotation as every other read is.
     */
    @Test
    void shouldRejectASetOperationWithoutResultQueryType() {
        String sql = "SELECT id FROM users UNION SELECT id FROM profiles";
        Query query = new Query("ListIds", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(
            "SELECT queries must be declared as :one, :optional, or :many",
            exception.getMessage()
        );
    }

    /**
     * A {@code WITH} body that is a set operation is analyzed as a top-level
     * one is, so the derived source it declares exposes the leftmost branch's
     * names, the type the branches resolve to, and the nullability the operator
     * states. A query reading that source types its own placeholder from one of
     * those columns, and every placeholder binds in the textual order the query
     * writes it in, across the branches of the body and the outer query alike.
     */
    @Test
    void shouldAnalyzeASetOperationAsACommonTableExpressionBody() {
        String sql = """
            WITH combined AS (SELECT id AS value, score
                              FROM users
                              WHERE name = $3
                              UNION
                              SELECT parent_id, visits
                              FROM users
                              WHERE bio = $2)
            SELECT value, score
            FROM combined
            WHERE value = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListCombined", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("combined", model.table());

        assertEquals(
            List.of(
                new QueryColumn("value", ColumnType.BIGINT, true),
                new QueryColumn("score", ColumnType.INTEGER, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "value", ColumnType.BIGINT),
                new QueryParameter(2, "bio", ColumnType.TEXT),
                new QueryParameter(3, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(3, 2, 1), model.bindingParameterIndexes());
    }

    /**
     * A subquery source that is a set operation declares the same derived
     * source a {@code WITH} body of that set operation does, under its alias,
     * so a placeholder compared with one of its columns is typed from the type
     * the branches resolved to.
     */
    @Test
    void shouldAnalyzeASetOperationAsASubquerySource() {
        String sql = """
            SELECT s.value, s.score
            FROM (SELECT id AS value, score
                  FROM users
                  WHERE name = $3
                  UNION
                  SELECT parent_id, visits
                  FROM users
                  WHERE bio = $2) s
            WHERE s.score = $1
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListCombined", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("s", model.table());

        assertEquals(
            List.of(
                new QueryColumn("value", ColumnType.BIGINT, true),
                new QueryColumn("score", ColumnType.INTEGER, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "score", ColumnType.INTEGER),
                new QueryParameter(2, "bio", ColumnType.TEXT),
                new QueryParameter(3, "name", ColumnType.VARCHAR)
            ),
            model.parameters()
        );

        assertEquals(List.of(3, 2, 1), model.bindingParameterIndexes());
    }

    /**
     * A set operation nested in a {@code WITH} body, a subquery source, or a
     * predicate keeps the rejections of a top-level one: where the nested set
     * operation states result columns, branches selecting different numbers of
     * them and an {@code ORDER BY} naming none of them.
     * The columns it exposes are checked for distinct names as every derived
     * source's are.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "MANY|WITH combined AS (SELECT id FROM users UNION SELECT id, name FROM users)"
                + " SELECT id FROM combined"
                + "|Every branch of a set operation must select the same number of columns;"
                + " the first selects 1 and branch 2 selects 2.",
            "MANY|SELECT s.id FROM (SELECT id FROM users"
                + " UNION SELECT parent_id FROM users ORDER BY name) s"
                + "|ORDER BY name must name a result column of the set operation,"
                + " such as ORDER BY id.",
            "MANY|SELECT s.* FROM (SELECT id, parent_id AS ID FROM users"
                + " UNION SELECT id, parent_id FROM users) s"
                + "|Derived source s has more than one column named ID;"
                + " give each a distinct alias."
        }
    )
    void shouldRejectAnExcludedNestedSetOperation(QueryType type, String sql, String message) {
        Query query = new Query("ReadUsers", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A recursive {@code WITH} clause walks a self-referencing table: its first
     * term selects the root row, and its recursive term joins the clause
     * itself, reading the columns the first term gives it, so a placeholder
     * compared with one of them is typed from that column and every placeholder
     * binds in the textual order the query writes it in. A column is nullable
     * where either term's is.
     */
    @Test
    void shouldAnalyzeARecursiveCommonTableExpression() {
        String sql = """
            WITH RECURSIVE tree AS (SELECT id, parent_id
                                    FROM users
                                    WHERE id = :rootId
                                    UNION ALL
                                    SELECT u.id, u.parent_id
                                    FROM users u
                                             JOIN tree t ON u.parent_id = t.id
                                    WHERE t.id < :maxDepth)
            SELECT id, parent_id
            FROM tree
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTree", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("tree", model.table());
        assertNull(model.rowTable());

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("parent_id", ColumnType.BIGINT, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "rootId", ColumnType.BIGINT),
                new QueryParameter(2, "maxDepth", ColumnType.BIGINT)
            ),
            model.parameters()
        );

        assertEquals(List.of(1, 2), model.bindingParameterIndexes());
    }

    /**
     * A column list on a recursive {@code WITH} name names the columns its
     * first term gives, so a cast of the first term written at a listed
     * position needs no alias of its own, and the recursive term reads that
     * column under the listed name.
     */
    @Test
    void shouldNameRecursiveCommonTableExpressionColumnsByItsColumnList() {
        String sql = """
            WITH RECURSIVE levels (level) AS (SELECT CAST(1 AS integer)
                                              UNION ALL
                                              SELECT CAST(level + 1 AS integer)
                                              FROM levels
                                              WHERE level < 5)
            SELECT level
            FROM levels
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListLevels", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("levels", model.table());

        assertEquals(
            List.of(new QueryColumn("level", ColumnType.INTEGER, true)),
            model.columns()
        );
    }

    /**
     * A plain {@code SELECT} of a recursive clause's first term may omit
     * {@code FROM}, which is how a series' seed row is written, so it reads no
     * source at all and names its own columns.
     */
    @Test
    void shouldAnalyzeARecursiveFirstTermWithoutFrom() {
        String sql = """
            WITH RECURSIVE levels AS (SELECT CAST(1 AS integer) AS level
                                      UNION ALL
                                      SELECT CAST(level + 1 AS integer)
                                      FROM levels
                                      WHERE level < 5)
            SELECT level
            FROM levels
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListLevels", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("levels", model.table());

        assertEquals(
            List.of(new QueryColumn("level", ColumnType.INTEGER, true)),
            model.columns()
        );
    }

    /**
     * The branches before the last are the clause's first term, so a first term
     * of several branches resolves its columns by the set operation rules
     * before the recursive term reads them.
     */
    @Test
    void shouldResolveARecursiveFirstTermOfSeveralBranches() {
        String sql = """
            WITH RECURSIVE tree AS (SELECT id
                                    FROM users
                                    WHERE id = $1
                                    UNION
                                    SELECT parent_id
                                    FROM users
                                    UNION ALL
                                    SELECT t.id
                                    FROM tree t
                                             JOIN users u ON u.parent_id = t.id)
            SELECT id
            FROM tree
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTree", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
            model.columns()
        );
    }

    /**
     * A recursive term whose column resolves to the type the first term states
     * is accepted, as PostgreSQL accepts a recursive term it converts to the
     * first term's type.
     */
    @Test
    void shouldAcceptARecursiveTermNarrowerThanItsFirstTerm() {
        String sql = """
            WITH RECURSIVE tree AS (SELECT id
                                    FROM users
                                    UNION ALL
                                    SELECT u.visits
                                    FROM users u
                                             JOIN tree t ON u.parent_id = t.id)
            SELECT id
            FROM tree
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTree", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, true)),
            model.columns()
        );
    }

    /**
     * A column of a recursive clause is nullable where either term's is, and a
     * column both terms declare non-null stays non-null.
     */
    @Test
    void shouldReadARecursiveColumnNullableInEitherTerm() {
        String sql = """
            WITH RECURSIVE tree AS (SELECT parent_id AS value, id
                                    FROM users
                                    UNION ALL
                                    SELECT t.value, u.id
                                    FROM users u
                                             JOIN tree t ON u.parent_id = t.id)
            SELECT value, id
            FROM tree
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTree", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("value", ColumnType.BIGINT, true),
                new QueryColumn("id", ColumnType.BIGINT, false)
            ),
            model.columns()
        );
    }

    /**
     * A column the recursive term alone makes nullable makes every column of
     * the clause nullable, because the recursive term read them all before that
     * was known.
     */
    @Test
    void shouldMakeEveryRecursiveColumnNullableWhenTheRecursiveTermAddsOne() {
        String sql = """
            WITH RECURSIVE tree AS (SELECT id, id AS parent
                                    FROM users
                                    UNION ALL
                                    SELECT u.id, u.parent_id
                                    FROM users u
                                             JOIN tree t ON u.parent_id = t.id)
            SELECT id, parent
            FROM tree
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTree", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("parent", ColumnType.BIGINT, true)
            ),
            model.columns()
        );
    }

    /**
     * An item of a recursive list that does not read itself is analyzed exactly
     * as it is outside one, so a set-operation body keeps the widened type and
     * the operator nullability of the set operation rules, and a plain body,
     * with or without a column list, keeps its own columns.
     */
    @Test
    void shouldAnalyzeAnItemOfARecursiveListThatDoesNotReadItself() {
        String combined = """
            WITH RECURSIVE combined AS (SELECT id AS value
                                        FROM users
                                        UNION
                                        SELECT visits
                                        FROM users)
            SELECT value
            FROM combined
            """;

        assertEquals(
            List.of(new QueryColumn("value", ColumnType.BIGINT, true)),
            analyzer.analyze(
                new Query("ListCombined", QueryType.MANY, combined),
                PARSER.parse(combined),
                setOperationSchema
            ).columns()
        );

        String plain = "WITH RECURSIVE recent AS (SELECT id FROM users) SELECT id FROM recent";

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            analyzer.analyze(
                new Query("ListRecent", QueryType.MANY, plain),
                PARSER.parse(plain),
                setOperationSchema
            ).columns()
        );

        String listed = "WITH RECURSIVE recent (n) AS (SELECT id FROM users) SELECT n FROM recent";

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.BIGINT, false)),
            analyzer.analyze(
                new Query("ListRecent", QueryType.MANY, listed),
                PARSER.parse(listed),
                setOperationSchema
            ).columns()
        );
    }

    /**
     * A write declares a recursive {@code WITH} clause as a read does, and its
     * predicates read that clause, with the placeholders of both terms bound in
     * textual order before the write's own.
     */
    @Test
    void shouldAnalyzeARecursiveCommonTableExpressionOfAWrite() {
        String delete = """
            WITH RECURSIVE tree AS (SELECT id
                                    FROM users
                                    WHERE id = :rootId
                                    UNION ALL
                                    SELECT u.id
                                    FROM users u
                                             JOIN tree t ON u.parent_id = t.id)
            DELETE
            FROM users
            WHERE id IN (SELECT id FROM tree)
            """;

        QueryModel deleteModel = analyzer.analyze(
            new Query("DeleteTree", QueryType.EXEC, delete),
            PARSER.parse(delete),
            setOperationSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "rootId", ColumnType.BIGINT)),
            deleteModel.parameters()
        );

        String update = """
            WITH RECURSIVE tree AS (SELECT id
                                    FROM users
                                    WHERE id = :rootId
                                    UNION ALL
                                    SELECT u.id
                                    FROM users u
                                             JOIN tree t ON u.parent_id = t.id)
            UPDATE users
            SET name = :name
            WHERE id IN (SELECT id FROM tree)
            """;

        QueryModel updateModel = analyzer.analyze(
            new Query("RenameTree", QueryType.EXEC, update),
            PARSER.parse(update),
            setOperationSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "rootId", ColumnType.BIGINT),
                new QueryParameter(2, "name", ColumnType.VARCHAR).asNullable()
            ),
            updateModel.parameters()
        );

        assertEquals(List.of(1, 2), updateModel.bindingParameterIndexes());
    }

    /**
     * A recursive list declared inside a subquery source is analyzed there, so
     * the subquery exposes the columns the recursive clause gives it.
     */
    @Test
    void shouldAnalyzeARecursiveListInsideASubquerySource() {
        String sql = """
            SELECT s.id
            FROM (WITH RECURSIVE tree AS (SELECT id
                                          FROM users
                                          WHERE id = $1
                                          UNION ALL
                                          SELECT u.id
                                          FROM users u
                                                   JOIN tree t ON u.parent_id = t.id)
                  SELECT id
                  FROM tree) s
            """;

        QueryModel model = analyzer.analyze(
            new Query("ListTree", QueryType.MANY, sql),
            PARSER.parse(sql),
            setOperationSchema
        );

        assertEquals("s", model.table());

        assertEquals(
            List.of(new QueryColumn("id", ColumnType.BIGINT, false)),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "id", ColumnType.BIGINT)),
            model.parameters()
        );
    }

    /**
     * A recursive term whose column resolves to a type its first term does not
     * state is rejected naming the cast the first term writes, because
     * PostgreSQL gives the column the first term's type.
     */
    @Test
    void shouldRejectARecursiveTermOutsideItsFirstTermType() {
        String sql = """
            WITH RECURSIVE tree AS (SELECT visits
                                    FROM users
                                    UNION ALL
                                    SELECT u.id
                                    FROM users u
                                             JOIN tree t ON u.visits = t.visits)
            SELECT visits
            FROM tree
            """;
        Query query = new Query("ListTree", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(
            "Recursive WITH clause tree column visits has type integer in its first term"
                + " but bigint overall; cast it in the first term, such as visits::bigint",
            exception.getMessage()
        );
    }

    /**
     * The recursive forms outside this subset are rejected with their own
     * diagnostic: a clause of a recursive list read anywhere but as a source of
     * its own recursive term — in its first term, in a body that states no set
     * operation at all, in a subquery of the last branch, and in a body whose
     * last operator is not {@code UNION} — a clause declared after the one
     * reading it, a {@code SEARCH} and a {@code CYCLE} clause, and a recursive
     * term selecting another number of columns than its first term.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "MANY|WITH RECURSIVE tree AS (SELECT t.id FROM tree t"
                + " UNION ALL SELECT u.id FROM users u JOIN tree r ON u.parent_id = r.id)"
                + " SELECT id FROM tree"
                + "|WITH RECURSIVE tree may read itself only as a FROM or JOIN source"
                + " of the branch after its last UNION or UNION ALL.",
            "MANY|WITH RECURSIVE tree AS (SELECT t.id FROM tree t) SELECT id FROM tree"
                + "|WITH RECURSIVE tree may read itself only as a FROM or JOIN source"
                + " of the branch after its last UNION or UNION ALL.",
            "MANY|WITH RECURSIVE tree AS (SELECT id FROM users"
                + " UNION ALL SELECT x.id FROM (SELECT id FROM tree) x) SELECT id FROM tree"
                + "|WITH RECURSIVE tree may read itself only as a FROM or JOIN source"
                + " of the branch after its last UNION or UNION ALL.",
            "MANY|WITH RECURSIVE tree AS (SELECT id FROM users"
                + " INTERSECT SELECT t.id FROM tree t) SELECT id FROM tree"
                + "|WITH RECURSIVE tree may read itself only as a FROM or JOIN source"
                + " of the branch after its last UNION or UNION ALL.",
            "MANY|WITH RECURSIVE roots AS (SELECT id FROM tree),"
                + " tree AS (SELECT id FROM users UNION ALL SELECT t.id FROM tree t)"
                + " SELECT id FROM roots"
                + "|WITH clause tree is read before its declaration;"
                + " declare it before the clause that reads it.",
            "MANY|WITH RECURSIVE tree AS (SELECT id FROM users"
                + " UNION ALL SELECT t.id FROM tree t) SEARCH DEPTH FIRST BY id SET ord"
                + " SELECT id FROM tree"
                + "|SEARCH and CYCLE clauses are not supported.",
            "MANY|WITH RECURSIVE tree AS (SELECT id FROM users"
                + " UNION ALL SELECT t.id FROM tree t) CYCLE id SET is_cycle USING path"
                + " SELECT id FROM tree"
                + "|SEARCH and CYCLE clauses are not supported.",
            "MANY|WITH RECURSIVE tree AS (SELECT id FROM users"
                + " UNION ALL SELECT t.id, t.id FROM tree t) SELECT id FROM tree"
                + "|Every branch of a set operation must select the same number of columns;"
                + " the first selects 1 and branch 2 selects 2."
        }
    )
    void shouldRejectAnExcludedRecursiveForm(QueryType type, String sql, String message) {
        Query query = new Query("ReadTree", type, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, setOperationSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A placeholder compared with a {@code citext} or a network address column
     * is a parameter of that column's type, so the generated method takes the
     * column's text and the database types the bound value from the comparison
     * itself.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "handle|CITEXT",
            "address|INET",
            "network|CIDR",
            "mac|MACADDR",
            "mac8|MACADDR8"
        }
    )
    void shouldTypeAComparisonParameterOfACitextOrNetworkColumn(
        String column,
        ColumnType type
    ) {
        String sql = "SELECT id, %s FROM hosts WHERE %s = $1".formatted(column, column);

        QueryModel model = analyzer.analyze(
            new Query("FindHost", QueryType.OPTIONAL, sql),
            PARSER.parse(sql),
            networkSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn(column, type, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, column, type)),
            model.parameters()
        );
    }

    /**
     * Each element of an {@code IN} list is typed from the tested column, so a
     * {@code citext} list takes one {@code citext} parameter per element, in
     * written order.
     */
    @Test
    void shouldTypeAnInListOfACitextColumn() {
        String sql = "SELECT id FROM hosts WHERE handle IN ($1, $2)";

        QueryModel model = analyzer.analyze(
            new Query("FindHosts", QueryType.MANY, sql),
            PARSER.parse(sql),
            networkSchema
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "handle", ColumnType.CITEXT),
                new QueryParameter(2, "handle", ColumnType.CITEXT)
            ),
            model.parameters()
        );
    }

    /**
     * A {@code LIKE} or {@code ILIKE} pattern placeholder takes a
     * {@code citext} column, whose pattern match is a {@code citext} one, so
     * the pattern is bound as that type rather than as text.
     */
    @ParameterizedTest
    @ValueSource(strings = { "LIKE", "ILIKE" })
    void shouldTypeALikePatternOfACitextColumn(String keyword) {
        String sql = "SELECT id FROM hosts WHERE handle %s $1".formatted(keyword);

        QueryModel model = analyzer.analyze(
            new Query("SearchHosts", QueryType.MANY, sql),
            PARSER.parse(sql),
            networkSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "handle", ColumnType.CITEXT)),
            model.parameters()
        );
    }

    /**
     * An {@code = ANY} list over a {@code citext} or a network address column
     * binds an array of that column's type, because PostgreSQL maps an array of
     * each of them.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "handle|CITEXT",
            "address|INET",
            "network|CIDR",
            "mac|MACADDR",
            "mac8|MACADDR8"
        }
    )
    void shouldTypeAListParameterOfACitextOrNetworkColumn(String column, ColumnType type) {
        String sql = "SELECT id FROM hosts WHERE %s = ANY($1)".formatted(column);

        QueryModel model = analyzer.analyze(
            new Query("ListHosts", QueryType.MANY, sql),
            PARSER.parse(sql),
            networkSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, column, type, null, true)),
            model.parameters()
        );
    }

    /**
     * A cast states a {@code citext} or a network address type for a
     * placeholder and for a result column, scalar and one-dimensional array
     * alike, as it states any other mapped type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "citext|CITEXT|false",
            "inet|INET|false",
            "cidr|CIDR|false",
            "macaddr|MACADDR|false",
            "macaddr8|MACADDR8|false",
            "citext[]|CITEXT|true",
            "inet[]|INET|true"
        }
    )
    void shouldTypeACitextOrNetworkCast(String castType, ColumnType type, boolean array) {
        String sql = "SELECT :value::%s AS value FROM hosts WHERE id = :id"
            .formatted(castType);

        QueryModel model = analyzer.analyze(
            new Query("ReadValue", QueryType.ONE, sql),
            PARSER.parse(sql),
            networkSchema
        );

        assertEquals(
            List.of(new QueryColumn("value", type, true, null, array)),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "value", type, null, array),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    /**
     * A {@code MIN} or {@code MAX} of a {@code citext} or an {@code inet}
     * column is a column of that type, and one of a {@code cidr} column is an
     * {@code inet}, because PostgreSQL 16 defines the aggregate over
     * {@code inet} alone and compares a {@code cidr} as the {@code inet} it
     * converts to. An array column keeps its own element type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT MIN(handle) AS n FROM hosts|CITEXT|false",
            "SELECT MAX(handle) AS n FROM hosts|CITEXT|false",
            "SELECT MIN(address) AS n FROM hosts|INET|false",
            "SELECT MAX(network) AS n FROM hosts|INET|false",
            "SELECT MIN(handles) AS n FROM hosts|CITEXT|true",
            "SELECT MAX(addresses) AS n FROM hosts|INET|true"
        }
    )
    void shouldTypeExtremumAggregateOfACitextOrNetworkColumn(
        String sql,
        ColumnType type,
        boolean array
    ) {
        QueryModel model = analyzer.analyze(
            new Query("ReadHostExtremum", QueryType.ONE, sql),
            PARSER.parse(sql),
            networkSchema
        );

        assertEquals(
            List.of(new QueryColumn("n", type, true, null, array)),
            model.columns()
        );
    }

    /**
     * PostgreSQL 16 defines no {@code MIN} and no {@code MAX} of
     * {@code macaddr} or {@code macaddr8}, so one of either keeps the
     * diagnostic every untyped aggregate has.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT MIN(mac) AS n FROM hosts",
            "SELECT MAX(mac8) AS n FROM hosts"
        }
    )
    void shouldRejectExtremumAggregateOfAMacAddressColumn(String sql) {
        Query query = new Query("ReadHostExtremum", QueryType.ONE, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, networkSchema)
        );

        String aggregate = sql.substring("SELECT ".length(), sql.indexOf(" AS n"));

        assertEquals(
            "Cannot infer the type of %s in SELECT;".formatted(aggregate)
                + " state it with a cast and an alias,"
                + " such as %s::<type> AS n".formatted(aggregate),
            exception.getMessage()
        );
    }

    /**
     * A set operation and a merged join column resolve a {@code citext} or a
     * network address column only with a column of the identical type, scalar
     * and array alike, because PostgreSQL resolves each of them with no other
     * type this subset maps.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "handle|CITEXT|false",
            "address|INET|false",
            "network|CIDR|false",
            "mac|MACADDR|false",
            "mac8|MACADDR8|false",
            "handles|CITEXT|true"
        }
    )
    void shouldResolveOneCitextOrNetworkTypeWithItself(
        String column,
        ColumnType type,
        boolean array
    ) {
        String sql = "SELECT %s AS value FROM hosts UNION SELECT %s FROM hosts"
            .formatted(column, column);

        assertEquals(
            List.of(new QueryColumn("value", type, true, null, array)),
            analyzer.analyze(
                new Query("ListValues", QueryType.MANY, sql),
                PARSER.parse(sql),
                networkSchema
            ).columns()
        );
    }

    /** A merged join column of one {@code citext} on both sides is a citext. */
    @Test
    void shouldMergeAJoinColumnOfOneCitextType() {
        String sql = "SELECT handle FROM hosts JOIN aliases USING (handle)";

        QueryModel model = analyzer.analyze(
            new Query("ListHandles", QueryType.MANY, sql),
            PARSER.parse(sql),
            networkSchema
        );

        assertEquals(
            List.of(new QueryColumn("handle", ColumnType.CITEXT, true)),
            model.columns()
        );
    }

    /**
     * A {@code citext} or a network address column paired with any other type
     * keeps the rejection its clause states: a set operation names the cast
     * that states one type for every branch, and a merged join column names the
     * {@code ON} condition that takes one.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = {
            "SELECT handle AS value FROM hosts UNION SELECT bio FROM hosts"
                + "|Set operation column value has types citext and text;"
                + " cast it to one type in every branch, such as value::citext",
            "SELECT address AS value FROM hosts UNION SELECT network FROM hosts"
                + "|Set operation column value has types inet and cidr;"
                + " cast it to one type in every branch, such as value::inet",
            "SELECT mac AS value FROM hosts UNION SELECT mac8 FROM hosts"
                + "|Set operation column value has types macaddr and macaddr8;"
                + " cast it to one type in every branch, such as value::macaddr",
            "SELECT handle AS value FROM hosts UNION SELECT handles FROM hosts"
                + "|Set operation column value has types citext and citext[];"
                + " cast it to one type in every branch, such as value::citext",
            "SELECT address FROM hosts JOIN aliases USING (address)"
                + "|Join column address has types inet and text;"
                + " write the join condition with ON and a cast."
        }
    )
    void shouldRejectACitextOrNetworkTypePairedWithAnotherType(String sql, String message) {
        Query query = new Query("ListValues", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, networkSchema)
        );

        assertEquals(message, exception.getMessage());
    }

    /**
     * A placeholder a scalar {@code INTERVAL} column types — a comparison, an
     * {@code IN} element, and a {@code BETWEEN} bound — is an interval
     * parameter, so the generated method takes the runtime interval value and
     * the database types the text it is bound as from the comparison itself.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "age = $1|1",
            "$1 = age|1",
            "age IN ($1, $2)|2",
            "age BETWEEN $1 AND $2|2"
        }
    )
    void shouldTypeAScalarPlaceholderOfAnIntervalColumn(String predicate, int count) {
        String sql = "SELECT id, age FROM durations WHERE " + predicate;

        QueryModel model = analyzer.analyze(
            new Query("FindDurations", QueryType.MANY, sql),
            PARSER.parse(sql),
            intervalSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("age", ColumnType.INTERVAL, true)
            ),
            model.columns()
        );

        List<QueryParameter> expected = new ArrayList<>();

        for (int index = 1; index <= count; index++) {
            expected.add(new QueryParameter(index, "age", ColumnType.INTERVAL));
        }

        assertEquals(expected, model.parameters());
    }

    /**
     * An {@code = ANY} list over a scalar {@code INTERVAL} column binds an
     * array of intervals, because PostgreSQL maps an {@code interval} array.
     */
    @Test
    void shouldTypeAListParameterOfAnIntervalColumn() {
        String sql = "SELECT id, ages FROM durations WHERE age = ANY($1)";

        QueryModel model = analyzer.analyze(
            new Query("ListDurations", QueryType.MANY, sql),
            PARSER.parse(sql),
            intervalSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("ages", ColumnType.INTERVAL, true, null, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "age", ColumnType.INTERVAL, null, true)),
            model.parameters()
        );
    }

    /**
     * A cast states {@code INTERVAL} for a placeholder and for a result
     * column, scalar and one-dimensional array alike, with any fields or
     * precision the spelling carries, as it states any other mapped type.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "interval|INTERVAL|false",
            "INTERVAL(3)|INTERVAL|false",
            "interval year to month|INTERVAL|false",
            "interval[]|INTERVAL|true"
        }
    )
    void shouldTypeAnIntervalCast(String castType, ColumnType type, boolean array) {
        String sql = "SELECT :value::%s AS value FROM durations WHERE id = :id"
            .formatted(castType);

        QueryModel model = analyzer.analyze(
            new Query("ReadValue", QueryType.ONE, sql),
            PARSER.parse(sql),
            intervalSchema
        );

        assertEquals(
            List.of(new QueryColumn("value", type, true, null, array)),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "value", type, null, array),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    /**
     * A cast interval placeholder is typed inside an expression the analyzer
     * does not otherwise read, so a window measured from a timestamp column,
     * {@code created_at > now() - :age::interval}, takes one interval
     * parameter named by its own name.
     */
    @Test
    void shouldTypeACastIntervalPlaceholderInATimestampExpression() {
        String sql = """
            SELECT id, created_at
            FROM durations
            WHERE created_at > now() - :age::interval""";

        QueryModel model = analyzer.analyze(
            new Query("FindRecentDurations", QueryType.MANY, sql),
            PARSER.parse(sql),
            intervalSchema
        );

        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, false),
                new QueryColumn("created_at", ColumnType.TIMESTAMP, true)
            ),
            model.columns()
        );

        assertEquals(
            List.of(new QueryParameter(1, "age", ColumnType.INTERVAL)),
            model.parameters()
        );
    }

    /**
     * PostgreSQL 16 orders intervals and defines a {@code SUM} and an
     * {@code AVG} of one, so every aggregate of a scalar interval column is an
     * interval, and a {@code MIN} or {@code MAX} of an interval array keeps its
     * array type as any other ordered array does.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT MIN(age) AS n FROM durations|false",
            "SELECT MAX(age) AS n FROM durations|false",
            "SELECT SUM(age) AS n FROM durations|false",
            "SELECT AVG(age) AS n FROM durations|false",
            "SELECT MIN(ages) AS n FROM durations|true"
        }
    )
    void shouldTypeAggregatesOfAnIntervalColumn(String sql, boolean array) {
        QueryModel model = analyzer.analyze(
            new Query("ReadDurationAggregate", QueryType.ONE, sql),
            PARSER.parse(sql),
            intervalSchema
        );

        assertEquals(
            List.of(new QueryColumn("n", ColumnType.INTERVAL, true, null, array)),
            model.columns()
        );
    }

    /**
     * A cast states the floating-point type a {@code FLOAT} precision selects
     * for a placeholder and for a result column, scalar and one-dimensional
     * array alike: no precision and {@code 53} are {@code DOUBLE PRECISION}
     * and {@code 24} is {@code REAL}.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "float|DOUBLE_PRECISION|false",
            "float(24)|REAL|false",
            "FLOAT(53)|DOUBLE_PRECISION|false",
            "float(24)[]|REAL|true"
        }
    )
    void shouldTypeAFloatCast(String castType, ColumnType type, boolean array) {
        String sql = "SELECT :value::%s AS value FROM users WHERE id = :id"
            .formatted(castType);

        QueryModel model = analyzer.analyze(
            new Query("ReadValue", QueryType.ONE, sql),
            PARSER.parse(sql),
            schema
        );

        assertEquals(
            List.of(new QueryColumn("value", type, true, null, array)),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "value", type, null, array),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    /**
     * A placeholder a column of a domain types is a parameter of the domain's
     * base type, in a comparison, an {@code IN} list, a {@code LIKE} pattern,
     * and an {@code = ANY} list alike, so the generated method takes the base
     * type's Java type and PostgreSQL compares the bound value as the domain.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id FROM contacts WHERE email = $1|false",
            "SELECT id FROM contacts WHERE email IN ($1)|false",
            "SELECT id FROM contacts WHERE email LIKE $1|false",
            "SELECT id FROM contacts WHERE email = ANY($1)|true"
        }
    )
    void shouldTypeAPlaceholderOfADomainColumn(String sql, boolean array) {
        QueryModel model = analyzer.analyze(
            new Query("FindContacts", QueryType.MANY, sql),
            PARSER.parse(sql),
            domainSchema
        );

        assertEquals(
            List.of(new QueryParameter(1, "email", ColumnType.CITEXT, null, array)),
            model.parameters()
        );
    }

    /**
     * A cast may name a domain, which states the domain's base type for a
     * placeholder and for a result column, under its unqualified or its
     * {@code public}-qualified name.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "email_address|CITEXT",
            "public.email_address|CITEXT",
            "positive|INTEGER"
        }
    )
    void shouldTypeACastToADomain(String castType, ColumnType type) {
        String sql = "SELECT :value::%s AS value FROM contacts WHERE id = :id"
            .formatted(castType);

        QueryModel model = analyzer.analyze(
            new Query("ReadValue", QueryType.ONE, sql),
            PARSER.parse(sql),
            domainSchema
        );

        assertEquals(
            List.of(new QueryColumn("value", type, true, null, false)),
            model.columns()
        );

        assertEquals(
            List.of(
                new QueryParameter(1, "value", type, null, false),
                new QueryParameter(2, "id", ColumnType.BIGINT)
            ),
            model.parameters()
        );
    }

    /**
     * An array of a domain, a domain over a type sqlcj does not map, and a
     * domain name qualified with another schema have no Java type, so a cast
     * naming one is rejected naming the placeholder it would have typed and
     * the type as the schema records it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "email_address[]|EMAIL_ADDRESS[]",
            "price|PRICE",
            "reporting.email_address|REPORTING.EMAIL_ADDRESS"
        }
    )
    void shouldRejectACastToADomainItDoesNotMap(String castType, String type) {
        String sql = "SELECT id FROM contacts WHERE id = :value::%s".formatted(castType);

        Query query = new Query("FindContact", QueryType.OPTIONAL, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, domainSchema)
        );

        assertEquals(
            "Placeholder :value has unsupported cast type %s".formatted(type),
            exception.getMessage()
        );
    }

    /**
     * A column of a domain over a type sqlcj does not map is recorded with its
     * declared type, so a query that reads it fails naming that type, as it
     * does for any other recorded column.
     */
    @Test
    void shouldRejectQueryThatReadsAColumnOfADomainOverAnUnmappedType() {
        String sql = "SELECT id, amount FROM contacts";

        Query query = new Query("ListContacts", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> analyzer.analyze(query, parsedSql, domainSchema)
        );

        assertEquals(
            "Column 'amount' has unsupported type PRICE",
            exception.getMessage()
        );
    }

    /**
     * A source that names no modeled table suggests the modeled table closest
     * to the written name, compared in schema declaration order.
     */
    @Test
    void shouldSuggestTheClosestModeledTable() {
        String sql = "SELECT id FROM usrs";

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Table not found in schema: usrs. Did you mean 'users'?",
            exception.getMessage()
        );
    }

    /**
     * An unqualified reference no source has suggests the closest column of the
     * sources the diagnostic lists, whichever of them exposes it.
     */
    @Test
    void shouldSuggestTheClosestColumnOfTheListedSources() {
        String sql = """
            SELECT u.id
            FROM users u
            JOIN profiles p ON p.user_id = u.id
            WHERE nickame = :nickname
            """;

        Query query = new Query("ListUsers", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Column not found in sources u, p: nickame. Did you mean 'nickname'?",
            exception.getMessage()
        );
    }

    /**
     * A qualified reference its source does not have suggests the closest
     * column of that source alone.
     */
    @Test
    void shouldSuggestTheClosestColumnOfTheQualifiedSource() {
        String sql = """
            SELECT p.nickame
            FROM profiles p
            """;

        Query query = new Query("ListNicknames", QueryType.MANY, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Column not found in table profiles: nickame. Did you mean 'nickname'?",
            exception.getMessage()
        );
    }

    /** An {@code INSERT} column list suggests the closest column of its table. */
    @Test
    void shouldSuggestTheClosestColumnOfAnInsertTarget() {
        String sql = "INSERT INTO profiles (user_id, nickame) VALUES (:userId, :nickname)";

        Query query = new Query("CreateProfile", QueryType.EXEC, sql);
        ParsedSql parsedSql = PARSER.parse(sql);

        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> analyzer.analyze(query, parsedSql, joinSchema)
        );

        assertEquals(
            "Column not found in table profiles: nickame. Did you mean 'nickname'?",
            exception.getMessage()
        );
    }

    private static final TypeOverride TITLE = new TypeOverride("com.x.Title", "com.x.TitleConverter");

    private static final TypeOverride COUNT = new TypeOverride("com.x.Count", "com.x.CountConverter");

    private static final TypeOverride CODE = new TypeOverride("com.x.Code", "com.x.CodeConverter");

    private static final TypeOverride FEELING = new TypeOverride("com.x.Feeling", "com.x.FeelingConverter");

    private static final TypeOverride NODE = new TypeOverride("com.x.Node", "com.x.NodeConverter");

    /**
     * A schema whose {@code text}, {@code integer}, {@code bigint},
     * {@code jsonb}, blank-padded, and {@code mood} types are overridden, while
     * {@code varchar} is not.
     */
    private static final Schema overriddenSchema = new Schema(
        List.of(
            new Table(
                "books",
                List.of(
                    new Column("id", ColumnType.UUID, false),
                    new Column("title", ColumnType.TEXT, false),
                    new Column("name", ColumnType.VARCHAR, false),
                    new Column("code", ColumnType.VARCHAR, false, null, null, false, true),
                    new Column("stock", ColumnType.INTEGER, true),
                    new Column("mood", ColumnType.ENUM, true, null, "Mood"),
                    new Column("tags", ColumnType.TEXT, false, null, null, true),
                    new Column("data", ColumnType.JSONB, false)
                ),
                List.of()
            )
        ),
        List.of(new EnumType("Mood", List.of("happy")))
    ).withOverrides(
        Map.of(
            new OverriddenType(ColumnType.TEXT, null, false),
            TITLE,
            new OverriddenType(ColumnType.INTEGER, null, false),
            COUNT,
            new OverriddenType(ColumnType.BIGINT, null, false),
            COUNT,
            new OverriddenType(ColumnType.VARCHAR, null, true),
            CODE,
            new OverriddenType(ColumnType.ENUM, "mood", false),
            FEELING,
            new OverriddenType(ColumnType.JSONB, null, false),
            NODE
        )
    );

    /**
     * Every result of an overridden type carries its override, whether a
     * column, a cast, an expression, a set operation, a derived source, or a
     * returned column states it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id, title, name, code, stock, mood, tags FROM books|null Title null Code Count Feeling Title",
            "SELECT count(*) AS n, '{}'::jsonb AS j, array_agg(title) AS t, max(stock) AS m FROM books|Count Node Title Count",
            "SELECT title FROM books UNION SELECT title FROM books|Title",
            "WITH b AS (SELECT * FROM books) SELECT b.code FROM b|Code",
            "UPDATE books SET stock = 1 RETURNING title, name, 'x'::text AS y, 1::bigint AS z|Title null Title Count",
            "DELETE FROM books RETURNING *|null Title null Code Count Feeling Title Node"
        }
    )
    void shouldCarryTheOverrideOfEachResultType(String sql, String expected) {
        assertEquals(
            expected,
            overriddenModel(sql).columns()
                .stream()
                .map(column -> overrideName(column.override()))
                .collect(Collectors.joining(" "))
        );
    }

    /** An embedded row carries the overrides of its own columns. */
    @Test
    void shouldCarryTheOverridesOfAnEmbeddedRow() {
        QueryModel model = overriddenModel("SELECT b.*, 1 AS one FROM books b");

        assertNull(model.columns().get(0).override());
        assertEquals(TITLE, model.columns().get(0).rowColumns().get(1).override());
        assertEquals(COUNT, model.columns().get(1).override());
    }

    /**
     * A parameter of an overridden type carries its override, and a cast
     * decides it by its own type. An uncast pattern and an uncast row count are
     * no values of the type they are bound as, so they carry none.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "title = :p|Title",
            "title IN (:p)|Title",
            "title = ANY(:p)|Title",
            ":p = ANY(tags)|Title",
            "mood = :p|Feeling",
            "code = :p|Code",
            "name = :p|null",
            "name = :p::text|Title",
            "title = :p::varchar|null",
            "stock - :p > 1|Count",
            "data @> :p|Node",
            "data ->> 'a' = :p|Title",
            "title LIKE :p|null",
            "title ILIKE :p|null",
            "title LIKE :p::text|Title",
            "title ~~ :p|null",
            "title ~ :p|null",
            "title ~* :p|null",
            "title !~ :p|null",
            "title !~* :p|null",
            "title OPERATOR(pg_catalog.~) :p|null",
            "title ~ :p::text|Title",
            ":p ~ title|Title",
            "data ->> 'a' ~ :p|null",
            "data @@ :p|null",
            "true LIMIT :p|null",
            "true OFFSET :p|null",
            "true LIMIT :p::bigint|Count",
            ":p::text IS NULL OR title = :p|Title"
        }
    )
    void shouldCarryTheOverrideOfEachParameterType(String condition, String expected) {
        QueryModel model = overriddenModel("SELECT id FROM books WHERE " + condition);

        assertEquals(1, model.parameters().size());
        assertEquals(expected, overrideName(model.parameters().get(0).override()));
    }

    /** A written value carries the override and stays as nullable as its column. */
    @Test
    void shouldCarryTheOverrideOfAWrittenValue() {
        QueryModel model = overriddenModel("UPDATE books SET mood = :mood, title = :title WHERE code = :code");

        assertEquals(
            List.of(FEELING, TITLE, CODE),
            model.parameters().stream().map(QueryParameter::override).toList()
        );
        assertEquals(
            List.of(true, false, false),
            model.parameters().stream().map(QueryParameter::nullable).toList()
        );
    }

    /** Uses of one placeholder with different overrides are different types. */
    @Test
    void shouldRejectOnePlaceholderOfTwoOverrides() {
        UnsupportedOperationException exception = assertThrows(
            UnsupportedOperationException.class,
            () -> overriddenModel("SELECT id FROM books WHERE title = :p OR name = :p")
        );

        assertEquals(
            "Placeholder :p has conflicting types: Title and String"
                + "; write the same cast at every use, such as :p::<type>,"
                + " or use two placeholders",
            exception.getMessage()
        );

        exception = assertThrows(
            UnsupportedOperationException.class,
            () -> overriddenModel("SELECT id FROM books WHERE mood = ANY(:p) OR code = ANY(:p)")
        );

        assertEquals(
            "Placeholder :p has conflicting types: List<Feeling> and List<Code>"
                + "; write the same cast at every use, such as :p::<type>,"
                + " or use two placeholders",
            exception.getMessage()
        );
    }

    private QueryModel overriddenModel(String sql) {
        Query query = new Query("Overridden", QueryType.MANY, sql);

        if (sql.startsWith("UPDATE") && !sql.contains("RETURNING")) {
            query = new Query("Overridden", QueryType.EXEC, sql);
        }

        return analyzer.analyze(query, PARSER.parse(sql), overriddenSchema);
    }

    private String overrideName(TypeOverride override) {
        return override == null
            ? "null"
            : override.javaType().substring("com.x.".length());
    }

    private static final TypeOverride ID = new TypeOverride("com.x.Id", "com.x.IdConverter");

    private static final TypeOverride EMAIL = new TypeOverride("com.x.Email", "com.x.EmailConverter");

    private static final TypeOverride LABEL = new TypeOverride("com.x.Label", "com.x.LabelConverter");

    /**
     * A schema whose customer ids are overridden column by column, except in
     * {@code invoices}, and whose {@code email} and {@code labels} domains and
     * {@code text} type are overridden, while {@code bigint} is not.
     */
    private static final Schema ownOverrideSchema = new DdlSchemaParser()
        .parse(
            """
                CREATE DOMAIN email AS text;
                CREATE DOMAIN work_email AS email;
                CREATE DOMAIN labels AS text[];
                CREATE TABLE customers (
                    id     BIGINT PRIMARY KEY,
                    email  email NOT NULL,
                    work   work_email,
                    labels labels,
                    name   text,
                    refs   BIGINT[]
                );
                CREATE TABLE orders (id BIGINT PRIMARY KEY, customer_id BIGINT NOT NULL, total BIGINT);
                CREATE TABLE payments (customer_id BIGINT NOT NULL, paid BIGINT);
                CREATE TABLE invoices (customer_id BIGINT NOT NULL, due BIGINT);
                CREATE VIEW contacts AS SELECT id AS customer, email, name FROM customers;
                CREATE VIEW contact_keys (key, mail) AS SELECT customer, email FROM contacts;
                """
        )
        .withOverrides(
            Map.of(
                new OverriddenColumn("Customers", "ID"),
                ID,
                new OverriddenColumn("customers", "refs"),
                ID,
                new OverriddenColumn("orders", "customer_id"),
                ID,
                new OverriddenColumn("payments", "customer_id"),
                ID,
                new OverriddenDomain("EMAIL"),
                EMAIL,
                new OverriddenDomain("labels"),
                LABEL,
                new OverriddenType(ColumnType.TEXT, null, false),
                TITLE
            )
        );

    /**
     * A direct reference to a column carries the column's own override through
     * every source, a cast to a domain carries that domain's, two paired columns
     * keep only an override both have, and every other expression has its
     * type's.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            // The column itself, and a domain over an overridden domain.
            "SELECT id, email, work, labels, name, refs FROM customers|Id Email Title Label Title Id",
            "SELECT c.id AS other FROM customers c|Id",
            "SELECT c.id FROM orders o LEFT JOIN customers c ON c.id = o.customer_id|Id",
            // Derived sources, renamed or not, views, and a view over a view.
            "SELECT * FROM (SELECT id, email AS mail FROM customers) c|Id Email",
            "WITH c (a) AS (SELECT id FROM customers) SELECT a, 1 AS one FROM c|Id null",
            "SELECT c.* FROM contacts c|Id Email Title",
            "SELECT mail, key FROM contact_keys|Email Id",
            // A returned column.
            "UPDATE orders SET total = 1 RETURNING customer_id AS c, id|Id null",
            "DELETE FROM customers RETURNING *|Id Email Title Label Title Id",
            // An aggregated array takes the override of its elements.
            "SELECT array_agg(id) AS a, array_agg(email) AS b FROM customers|Id Email",
            // A cast decides by its own type or domain.
            "SELECT 'x'::email AS a, email::text AS b, 'x'::work_email AS c, '{}'::labels AS d FROM customers|"
                + "Email Title Title Label",
            "SELECT id::bigint AS a FROM customers|null",
            "UPDATE customers SET name = 'x' RETURNING name::email AS a, email::text AS b|Email Title",
            // Set operations.
            "SELECT id FROM customers UNION SELECT customer_id FROM orders|Id",
            "SELECT id FROM customers UNION SELECT id FROM orders|null",
            "SELECT customer_id FROM invoices UNION ALL SELECT id FROM customers|null",
            "SELECT id FROM customers EXCEPT SELECT customer_id FROM invoices|null",
            "SELECT email FROM customers UNION SELECT name FROM customers|Title",
            "SELECT id FROM customers UNION SELECT customer_id FROM orders UNION SELECT total FROM orders|null",
            // Recursive clauses.
            "WITH RECURSIVE t AS (SELECT id FROM customers UNION ALL SELECT id FROM t) SELECT id FROM t|Id",
            "WITH RECURSIVE t AS (SELECT id FROM customers UNION ALL SELECT o.id FROM t JOIN orders o "
                + "ON o.customer_id = t.id) SELECT id FROM t|null",
            // Merged columns.
            "SELECT customer_id FROM orders JOIN payments USING (customer_id)|Id",
            "SELECT customer_id FROM orders JOIN invoices USING (customer_id)|null",
            "SELECT customer_id FROM invoices JOIN orders USING (customer_id)|null",
            "SELECT customer_id FROM orders NATURAL JOIN payments|Id",
            "SELECT customer_id FROM orders NATURAL LEFT JOIN invoices|null",
            "SELECT o.customer_id FROM orders o JOIN invoices i USING (customer_id)|Id",
            // Every other expression.
            "SELECT max(id) AS a, max(email) AS b, COALESCE(id, 1) AS c FROM customers|null Title null",
            "SELECT CASE WHEN true THEN email ELSE email END AS a FROM customers|Title",
            "SELECT (SELECT id FROM customers) AS a, (SELECT email FROM customers) AS b|null Title",
            "SELECT unnest(refs) AS a, unnest(labels) AS b FROM customers|null Title",
            "SELECT u.a FROM customers c, unnest(c.refs) AS u (a)|null"
        }
    )
    void shouldCarryTheOverrideOfEachResultColumn(String sql, String expected) {
        assertEquals(
            expected,
            ownOverrideModel(sql).columns()
                .stream()
                .map(column -> overrideName(column.override()))
                .collect(Collectors.joining(" "))
        );
    }

    /** An embedded row and a returned row carry the overrides of its columns. */
    @Test
    void shouldCarryTheOverridesOfTheColumnsOfARow() {
        QueryModel model = ownOverrideModel(
            "SELECT o.*, i.* FROM orders o LEFT JOIN invoices i ON i.customer_id = o.customer_id"
        );

        assertEquals(
            Arrays.asList(null, ID, null),
            model.columns().get(0).rowColumns().stream().map(QueryColumn::override).toList()
        );
        assertEquals(
            Arrays.asList(null, null),
            model.columns().get(1).rowColumns().stream().map(QueryColumn::override).toList()
        );
    }

    /**
     * A parameter compared with, listed with, or written into a column carries
     * the column's own override, an arithmetic operand its type's, and a
     * pattern none, and a cast decides by its own type or domain.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "SELECT id FROM customers WHERE id = :p|Id",
            "SELECT id FROM customers WHERE :p <= id|Id",
            "SELECT id FROM customers WHERE id IS DISTINCT FROM :p|Id",
            "SELECT id FROM customers WHERE id IN (:p, 1)|Id",
            "SELECT id FROM customers WHERE id BETWEEN :p AND 9|Id",
            "SELECT id FROM customers WHERE id = ANY(:p)|Id",
            "SELECT id FROM customers WHERE refs = :p|Id",
            "SELECT id FROM customers WHERE :p = ANY(refs)|Id",
            "SELECT id FROM customers WHERE :p <> ALL(labels)|Label",
            "SELECT id FROM customers WHERE email = :p|Email",
            "SELECT id FROM customers WHERE work = :p|Title",
            "SELECT key FROM contact_keys WHERE key = :p|Id",
            "SELECT customer_id FROM orders JOIN payments USING (customer_id) WHERE customer_id = :p|Id",
            "SELECT customer_id FROM orders JOIN invoices USING (customer_id) WHERE customer_id = :p|null",
            "SELECT id FROM customers WHERE :p IS NULL OR id = :p|Id",
            "INSERT INTO orders (id, customer_id) VALUES (1, :p)|Id",
            "INSERT INTO customers (id, email) SELECT 1, :p|Email",
            "UPDATE orders SET customer_id = :p|Id",
            "INSERT INTO payments (customer_id) VALUES (1) ON CONFLICT DO NOTHING RETURNING :p::bigint AS a|null",
            "SELECT id FROM customers WHERE id + :p > 1|null",
            "UPDATE orders SET customer_id = customer_id + :p|null",
            "SELECT id FROM customers WHERE email LIKE :p|null",
            "SELECT id FROM customers WHERE email ~ :p|null",
            "SELECT id FROM customers LIMIT :p|null",
            "SELECT id FROM customers OFFSET :p|null",
            "SELECT id FROM customers WHERE id = :p::bigint|null",
            "SELECT id FROM customers WHERE email = :p::text|Title",
            "SELECT id FROM customers WHERE name = :p::email|Email",
            "SELECT id FROM customers WHERE email LIKE :p::email|Email",
            "SELECT id FROM customers WHERE labels = :p::labels|Label",
            "SELECT id FROM customers GROUP BY id HAVING max(id) = :p|null"
        }
    )
    void shouldCarryTheOverrideOfTheColumnAParameterIsBoundTo(String sql, String expected) {
        QueryModel model = ownOverrideModel(sql);

        assertEquals(1, model.parameters().size());
        assertEquals(expected, overrideName(model.parameters().get(0).override()));
    }

    /** An arithmetic operand takes the override of its type, not its column's. */
    @Test
    void shouldCarryTheTypesOverrideOfAnArithmeticOperand() {
        Schema schema = overriding(
            Map.of(
                new OverriddenColumn("orders", "total"),
                ID,
                new OverriddenType(ColumnType.BIGINT, null, false),
                COUNT
            )
        );

        assertEquals(
            List.of(COUNT, ID),
            ownOverrideModel("UPDATE orders SET total = total - :by WHERE total > :min", schema)
                .parameters()
                .stream()
                .map(QueryParameter::override)
                .toList()
        );
    }

    /** A cast that states another Java type than the column's override conflicts. */
    @Test
    void shouldRejectACastOfAPlaceholderAnOverriddenColumnTypes() {
        assertEquals(
            "Placeholder :id has conflicting types: Long and Id"
                + "; write the same cast at every use, such as :id::<type>,"
                + " or use two placeholders",
            assertThrows(
                UnsupportedOperationException.class,
                () -> ownOverrideModel("SELECT id FROM customers WHERE :id::bigint IS NULL OR id = :id")
            )
                .getMessage()
        );
    }

    /** A column's override wins over its domain's, and that over its type's. */
    @Test
    void shouldPreferTheOverrideOfTheColumnThenOfTheDomain() {
        Map<OverrideTarget, TypeOverride> overrides = new HashMap<>(
            Map.of(
                new OverriddenColumn("customers", "email"),
                ID,
                new OverriddenDomain("email"),
                EMAIL,
                new OverriddenType(ColumnType.TEXT, null, false),
                TITLE
            )
        );

        for (TypeOverride expected : List.of(ID, EMAIL, TITLE)) {
            assertEquals(
                expected,
                ownOverrideModel("SELECT email FROM customers", overriding(overrides)).columns()
                    .get(0)
                    .override()
            );

            overrides.values().remove(expected);
        }
    }

    /**
     * A row of a grouping set reads each grouped value the set does not list as
     * {@code NULL}, so a value is nullable unless every set lists it.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        id | ROLLUP (id) | true
        o.id | CUBE (id) | true
        id, user_id | GROUPING SETS ((id), (user_id)) | true true
        id, user_id | GROUPING SETS ((id, user_id), (id)) | false true
        id, user_id | GROUPING SETS ((id, user_id)) | false false
        id, user_id | id, ROLLUP (user_id) | false true
        id, user_id | ROLLUP ((id, user_id)) | true true
        id, user_id | ROLLUP (id), GROUPING SETS (user_id, ()) | true true
        id AS key | ROLLUP (key) | true
        id AS key | ROLLUP (1) | true
        id::text AS a | ROLLUP (id) | true
        abs(o.id) AS a | ROLLUP (abs(id)) | true
        abs(id)::text AS a | ROLLUP (abs(id)) | true
        id::bigint AS a, id::bigint::int AS b | ROLLUP (id::bigint) | true true
        id > 1 AS a | ROLLUP (id > 1) | true
        CASE WHEN id > 1 THEN 1 ELSE 2 END AS a | ROLLUP (CASE WHEN id > 1 THEN 1 ELSE 2 END) | true
        coalesce(id, 0) AS a, count(*) AS n | ROLLUP (id) | false false
        id, count(*) AS n | id | false false
        """)
    void shouldReadAValueAGroupingSetLeavesOutAsNullable(
        String projection,
        String grouping,
        String nullable
    ) {
        String sql = "SELECT %s FROM orders o GROUP BY %s".formatted(projection, grouping);

        assertEquals(
            Arrays.stream(nullable.split(" ")).map(Boolean::valueOf).toList(),
            groupingModel(sql).columns().stream().map(QueryColumn::nullable).toList()
        );
    }

    /** A column a join merged is one value, whichever of its sources names it. */
    @ParameterizedTest
    @ValueSource(strings = { "user_id", "o.user_id", "p.user_id" })
    void shouldReadAMergedColumnAGroupingSetLeavesOutAsNullable(String column) {
        String sql = """
            SELECT %s FROM orders o JOIN profiles p USING (user_id) GROUP BY ROLLUP (user_id)
            """.formatted(column);

        assertTrue(groupingModel(sql).columns().get(0).nullable());
    }

    /**
     * A wildcard over left-out columns returns a result of its own, because the
     * table's shared row record states them non-null.
     */
    @Test
    void shouldReturnNoSharedRowOfColumnsAGroupingSetLeavesOut() {
        QueryModel model = groupingModel(
            "SELECT * FROM profiles GROUP BY ROLLUP ((id, user_id, nickname))"
        );

        assertNull(model.rowTable());
        assertEquals(
            List.of(
                new QueryColumn("id", ColumnType.BIGINT, true),
                new QueryColumn("user_id", ColumnType.BIGINT, true),
                new QueryColumn("nickname", ColumnType.VARCHAR, true)
            ),
            model.columns()
        );
    }

    /**
     * A schema whose {@code members} table has a column of each kind a
     * {@code RETURNING} column may be of, with an override of its
     * id, of one domain, and of one type.
     */
    private static final Schema returnedSchema = new DdlSchemaParser()
        .parse(
            """
                CREATE TYPE mood AS ENUM ('happy', 'sad');
                CREATE DOMAIN email AS text;
                CREATE TABLE members (
                    id      BIGINT PRIMARY KEY,
                    mail    email NOT NULL,
                    feeling mood,
                    code    CHAR(4) NOT NULL,
                    tags    TEXT[] NOT NULL,
                    team_id BIGINT
                );
                CREATE TABLE teams (id BIGINT PRIMARY KEY, title VARCHAR(40) NOT NULL);
                CREATE TABLE log (member_id BIGINT NOT NULL, note TEXT);
                CREATE VIEW member_codes AS SELECT id, code FROM members;
                """
        )
        .withOverrides(
            Map.of(
                new OverriddenColumn("members", "id"),
                ID,
                new OverriddenColumn("log", "member_id"),
                ID,
                new OverriddenDomain("email"),
                EMAIL,
                new OverriddenType(ColumnType.TEXT, null, false),
                TITLE
            )
        );

    /**
     * The columns of a {@code WITH} item that writes rows are the ones the same
     * write returns as a query of its own: direct, aliased, cast, enum, domain,
     * overridden, array, and wildcard columns, and those of a source a join
     * null-extends. A wildcard beside another column embeds a row in the write's
     * own result, whose columns the item exposes one by one.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "INSERT INTO members (id, mail, code, tags) VALUES (1, 'a', 'b', '{}')"
                + " RETURNING id, mail AS address, feeling, code, tags, team_id::text AS team",
            "INSERT INTO members (id, mail, code, tags) VALUES (1, 'a', 'b', '{}') RETURNING *",
            "INSERT INTO members AS m (id, mail, code, tags) VALUES (1, 'a', 'b', '{}')"
                + " ON CONFLICT (id) DO UPDATE SET mail = EXCLUDED.mail RETURNING m.*, m.mail::email AS address",
            "UPDATE members SET feeling = 'sad' RETURNING id, mail, feeling AS \"Now\", code, tags",
            "UPDATE members SET feeling = 'sad' RETURNING *, feeling::mood AS now",
            "UPDATE members m SET feeling = 'sad' FROM log l LEFT JOIN teams t ON t.id = l.member_id"
                + " WHERE m.id = l.member_id RETURNING m.*, t.title, l.member_id",
            "DELETE FROM members RETURNING id, mail, feeling, code AS short_code, tags",
            "DELETE FROM members RETURNING members.*",
            "DELETE FROM members m USING log l LEFT JOIN teams t ON t.id = l.member_id"
                + " WHERE m.id = l.member_id RETURNING t.id, t.title AS team, m.mail"
        }
    )
    void shouldReadTheColumnsAWriteReturnsFromAWithItem(String write) {
        List<QueryColumn> returned = analyzeReturned(QueryType.MANY, write).columns()
            .stream()
            .flatMap(
                column -> column.row()
                    ? column.rowColumns().stream()
                    : Stream.of(column)
            )
            .toList();

        assertEquals(
            returned,
            analyzeReturned(QueryType.MANY, "WITH w AS (" + write + ") SELECT * FROM w").columns()
        );
    }

    /**
     * A parameter compared with a column of a {@code WITH} item that writes rows
     * is the one the written table's own column gives, blank padding included.
     */
    @ParameterizedTest
    @ValueSource(strings = { "id", "mail", "feeling", "code" })
    void shouldTypeAParameterFromAColumnAWriteReturns(String column) {
        assertEquals(
            analyzeReturned(QueryType.MANY, "SELECT id FROM members WHERE %s = :wanted".formatted(column))
                .parameters(),
            analyzeReturned(
                QueryType.MANY,
                "WITH w AS (DELETE FROM members RETURNING *) SELECT id FROM w WHERE %s = :wanted"
                    .formatted(column)
            ).parameters()
        );
    }

    /** A column list renames the returned columns in order, and may name only the first ones. */
    @Test
    void shouldRenameTheColumnsAWriteReturns() {
        assertEquals(
            List.of(
                new QueryColumn("member", ColumnType.BIGINT, false, null, false, ID),
                new QueryColumn("feeling", ColumnType.ENUM, true, "mood")
            ),
            analyzeReturned(
                QueryType.MANY,
                "WITH w (member) AS (UPDATE members SET feeling = 'sad' RETURNING id, feeling)"
                    + " SELECT member, feeling FROM w"
            ).columns()
        );
    }

    /**
     * Writes stand beside reads in one {@code WITH} list, read the items before
     * them, and return rows or not, under each main statement, which alone
     * decides the annotation and the written table.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "MANY|members|WITH gone AS (DELETE FROM log) SELECT id FROM members",
            "EXEC|log|WITH gone AS (DELETE FROM members RETURNING id) INSERT INTO log (member_id) SELECT id FROM gone",
            "MANY|log|WITH gone AS (DELETE FROM members RETURNING id)"
                + " INSERT INTO log (member_id) SELECT id FROM gone RETURNING member_id",
            "EXEC|teams|WITH gone AS (DELETE FROM members RETURNING team_id) UPDATE teams SET title = 'x'"
                + " FROM gone WHERE teams.id = gone.team_id",
            "EXEC|teams|WITH gone AS (DELETE FROM members RETURNING team_id) DELETE FROM teams USING gone"
                + " WHERE teams.id = gone.team_id",
            "BATCH_EXEC|log|WITH changed AS (UPDATE members SET feeling = 'sad' WHERE id = :id RETURNING id)"
                + " INSERT INTO log (member_id) SELECT id FROM changed",
            "EXEC|teams|WITH old AS (SELECT id FROM members WHERE feeling = 'sad'),"
                + " gone AS (DELETE FROM members USING old WHERE members.id = old.id RETURNING members.id),"
                + " logged AS (INSERT INTO log (member_id) SELECT id FROM gone)"
                + " DELETE FROM teams WHERE id IN (SELECT id FROM gone)",
            "MANY|gone|WITH RECURSIVE n AS (SELECT 1 AS v UNION ALL SELECT v + 1 FROM n WHERE v < 3),"
                + " gone AS (DELETE FROM members USING n WHERE id = v RETURNING id) SELECT id FROM gone",
            // An item that has the name of a written table does not hide that table.
            "MANY|members|WITH log AS (DELETE FROM log RETURNING member_id),"
                + " again AS (INSERT INTO log (member_id) SELECT member_id FROM log)"
                + " DELETE FROM members USING log WHERE id = member_id RETURNING id",
            // An item of the write's own WITH.
            "MANY|gone|WITH gone AS (WITH old AS (SELECT id FROM teams)"
                + " DELETE FROM members USING old WHERE members.id = old.id RETURNING members.id) SELECT id FROM gone"
        }
    )
    void shouldAnalyzeWritesInsideWith(QueryType type, String table, String sql) {
        assertEquals(table, analyzeReturned(type, sql).table());
    }

    /**
     * Parameters keep the order of the whole statement, and one that two parts
     * write is one parameter, at the position of its first use.
     */
    @Test
    void shouldKeepTheOrderOfParametersAcrossWrites() {
        QueryModel model = analyzeReturned(
            QueryType.EXEC,
            "WITH changed AS (UPDATE members SET feeling = :feeling WHERE id = :id RETURNING id),"
                + " logged AS (INSERT INTO log (member_id, note) VALUES (:id, :note))"
                + " UPDATE teams SET title = :title FROM changed WHERE teams.id = :team"
        );

        assertEquals(
            List.of("feeling", "id", "note", "title", "team"),
            model.parameters().stream().map(QueryParameter::name).toList()
        );
        assertEquals(
            List.of(
                ColumnType.ENUM,
                ColumnType.BIGINT,
                ColumnType.TEXT,
                ColumnType.VARCHAR,
                ColumnType.BIGINT
            ),
            model.parameters().stream().map(QueryParameter::type).toList()
        );
        assertEquals(
            List.of(true, false, true, false, false),
            model.parameters().stream().map(QueryParameter::nullable).toList()
        );
    }

    /** PostgreSQL allows a write only in the {@code WITH} of the outermost statement. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "SELECT s.id FROM (%s) AS s",
            "SELECT id FROM teams WHERE id IN (%s)",
            "SELECT id FROM teams WHERE EXISTS (%s)",
            "SELECT (%s)::bigint AS n",
            "SELECT id FROM teams UNION (%s)",
            "(%s) UNION SELECT id FROM teams",
            "INSERT INTO log (member_id) %s RETURNING member_id",
            "WITH a AS (%s) SELECT id FROM a",
            "WITH a AS (DELETE FROM log WHERE member_id IN (%s) RETURNING member_id) SELECT member_id FROM a",
            "SELECT id FROM teams ORDER BY (%s)"
        }
    )
    void shouldRejectAWriteInAnyOtherWith(String statement) {
        String nested = "WITH w AS (DELETE FROM members RETURNING id) SELECT id FROM w";

        assertEquals(
            "WITH clause w writes rows, which PostgreSQL allows only in the WITH of the outermost statement;"
                + " move it there.",
            returnedRejection(statement.formatted(nested))
        );
    }

    /** A main statement sqlcj does not support is named as such, whatever its {@code WITH} writes. */
    @Test
    void shouldRejectAnUnsupportedMainStatementBeforeItsWith() {
        assertEquals(
            "Only SELECT, INSERT, UPDATE, and DELETE statements are supported.",
            returnedRejection(
                "WITH w AS (DELETE FROM log RETURNING member_id) MERGE INTO members USING w"
                    + " ON id = member_id WHEN MATCHED THEN DELETE"
            )
        );
    }

    /** PostgreSQL cannot create such a view, so a query that reads one states why. */
    @Test
    void shouldRejectAViewThatWritesInsideWith() {
        Schema written = new DdlSchemaParser().parse(
            """
                CREATE TABLE members (id BIGINT PRIMARY KEY);
                CREATE VIEW gone AS WITH w AS (DELETE FROM members RETURNING id) SELECT id FROM w;
                """
        );
        String sql = "SELECT id FROM gone";

        assertEquals(
            "gone is a view whose query sqlcj cannot analyze: WITH clause w writes rows, which PostgreSQL"
                + " allows only in the WITH of the outermost statement; move it there.",
            assertThrows(
                UnsupportedOperationException.class,
                () -> analyzer.analyze(new Query("Read", QueryType.MANY, sql), PARSER.parse(sql), written)
            ).getMessage()
        );
    }

    /** Nothing reads a write without {@code RETURNING}, and no list names its columns. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "WITH w AS (DELETE FROM members) SELECT id FROM w",
            "WITH w AS (UPDATE members SET feeling = 'sad') SELECT id FROM teams ORDER BY (SELECT count(*) FROM w)",
            "WITH w AS (INSERT INTO log (member_id) VALUES (1)) SELECT id FROM teams"
                + " WHERE EXISTS (SELECT 1 FROM w)",
            "WITH w AS (DELETE FROM members), b AS (INSERT INTO log (member_id) SELECT id FROM w) SELECT 1 AS n",
            "WITH w (id) AS (DELETE FROM members) SELECT id FROM teams"
        }
    )
    void shouldRejectAReadOfAWriteWithoutReturning(String sql) {
        assertEquals(
            "WITH clause w writes rows without RETURNING, so nothing can read from it;"
                + " add RETURNING with the columns to read.",
            returnedRejection(sql)
        );
    }

    /** {@code RECURSIVE} gives a write no recursive form, wherever it reads itself. */
    @ParameterizedTest
    @ValueSource(
        strings = {
            "WITH RECURSIVE w AS (DELETE FROM members USING w WHERE members.id = w.id RETURNING members.id)"
                + " SELECT id FROM w",
            "WITH RECURSIVE w AS (UPDATE teams SET title = lower((SELECT max(title) FROM w)) RETURNING title)"
                + " SELECT title FROM w",
            "WITH RECURSIVE w AS (INSERT INTO log (member_id) SELECT member_id FROM w) SELECT id FROM teams"
        }
    )
    void shouldRejectAWriteThatReadsItself(String sql) {
        assertEquals(
            "WITH RECURSIVE w writes rows, so it may not read itself.",
            returnedRejection(sql)
        );
    }

    /** The checks of a write that stands alone hold for one inside {@code WITH}. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "DELETE FROM members RETURNING 1",
            "DELETE FROM members m USING teams t RETURNING *",
            "UPDATE members SET (mail, code) = ('a', 'b') RETURNING id",
            "INSERT INTO log VALUES (1) RETURNING member_id"
        }
    )
    void shouldRejectInsideWithWhatAWriteOfItsOwnRejects(String write) {
        assertEquals(
            returnedRejection(write),
            returnedRejection("WITH w AS (" + write + ") SELECT id FROM teams")
        );
    }

    /** A list that names too many columns says what the write returns. */
    @Test
    void shouldRejectAColumnListLongerThanReturning() {
        assertEquals(
            "The column list of w names 2 columns, but its RETURNING returns only 1.",
            returnedRejection("WITH w (a, b) AS (DELETE FROM members RETURNING id) SELECT a FROM w")
        );
    }

    /** Only the main statement decides which annotations fit. */
    @Test
    void shouldRejectTheAnnotationTheMainStatementDoesNotFit() {
        assertEquals(
            "Write queries without RETURNING must be declared as :exec or :batchexec",
            returnedRejection("WITH w AS (DELETE FROM members RETURNING id) DELETE FROM log")
        );
    }

    private String returnedRejection(String sql) {
        return assertThrows(
            UnsupportedOperationException.class,
            () -> analyzeReturned(QueryType.MANY, sql)
        ).getMessage();
    }

    private QueryModel analyzeReturned(QueryType type, String sql) {
        return analyzer.analyze(new Query("Returned", type, sql), PARSER.parse(sql), returnedSchema);
    }

    private QueryModel groupingModel(String sql) {
        return analyzer.analyze(
            new Query("Totals", QueryType.MANY, sql),
            PARSER.parse(sql),
            joinSchema
        );
    }

    /** The parameter of an uncast {@code LIMIT} or {@code OFFSET}. */
    private static QueryParameter rowCount(int index, String name) {
        return new QueryParameter(index, name, ColumnType.INTEGER).asRowCount();
    }

    private static Schema overriding(Map<OverrideTarget, TypeOverride> overrides) {
        return ownOverrideSchema.withOverrides(overrides);
    }

    private QueryModel ownOverrideModel(String sql) {
        return ownOverrideModel(sql, ownOverrideSchema);
    }

    private QueryModel ownOverrideModel(String sql, Schema schema) {
        boolean returns = sql.startsWith("SELECT") || sql.startsWith("WITH") || sql.contains("RETURNING");

        return analyzer.analyze(
            new Query("Overridden", returns ? QueryType.MANY : QueryType.EXEC, sql),
            PARSER.parse(sql),
            schema
        );
    }
}
