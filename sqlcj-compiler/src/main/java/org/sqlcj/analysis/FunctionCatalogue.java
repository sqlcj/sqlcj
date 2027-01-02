package org.sqlcj.analysis;

import org.sqlcj.schema.ColumnType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The fixed catalogue of built-in PostgreSQL functions whose projected result
 * sqlcj types without a cast, and the type and nullness each returns for the
 * arguments it is called with.
 *
 * <p>The catalogue is syntax-free and schema-free: it reads one call's name,
 * its form, and the facts its caller analyzed for each argument — a type or
 * none, and whether the argument reads no {@code NULL} — and reports the result
 * type and nullness, or none for a call it types no result of. Resolving a
 * column, a nested call, or a placeholder against the query's sources belongs to
 * the analyzer that calls it.
 *
 * <p>A result type is either fixed, as {@code now()} and {@code row_number()}
 * are, or the common type of the arguments the result depends on, as
 * {@code coalesce} and {@code lag} are. Every type the catalogue reports is one
 * PostgreSQL 16 returns for the accepted arguments, so a call whose arguments do
 * not state it is left untyped rather than guessed.
 *
 * <p>Nullness follows PostgreSQL's own guarantee: a function that never returns
 * {@code NULL} is non-null, a strict function is non-null when every argument
 * reads no {@code NULL}, {@code coalesce}, {@code greatest}, and {@code least}
 * are non-null when at least one argument does, and a window function that
 * reads another row is always nullable. An argument with no type is read as
 * nullable, because nothing states what it returns.
 *
 * <p>{@link #holds} reports whether one name is a catalogue call at all, so
 * that the arguments of every other call are left to the rules of the
 * projection item they stand in.
 *
 * <p>The catalogue holds its functions in three readings: the functions it held
 * before the added ones, which {@link Reading#EARLIER} sees alone, every
 * function it holds, which {@link Reading#ALL} sees, and those over arguments
 * that are expressions, which {@link Reading#INFERRED} sees. A caller reads a
 * call in this order, so a call that states a result in one reading keeps
 * exactly that result.
 */
final class FunctionCatalogue {

    /**
     * PostgreSQL's text category, which {@code lower}, {@code upper}, and
     * {@code trim} take and which every added text position accepts. A
     * {@code char(n)} is a blank-padded {@code varchar} spelling, so it is one
     * of these too.
     */
    private static final Set<ColumnType> TEXT_TYPES = Set.of(
        ColumnType.TEXT,
        ColumnType.VARCHAR,
        ColumnType.CITEXT
    );

    /** The types {@code length} and {@code md5} measure. */
    private static final Set<ColumnType> MEASURED_TYPES = Set.of(
        ColumnType.TEXT,
        ColumnType.VARCHAR,
        ColumnType.CITEXT,
        ColumnType.BYTEA
    );

    /** The value types {@code extract} reads a field of. */
    private static final Set<ColumnType> EXTRACTED_TYPES = Set.of(
        ColumnType.DATE,
        ColumnType.TIME,
        ColumnType.TIMESTAMP,
        ColumnType.TIMESTAMP_WITH_TIME_ZONE,
        ColumnType.INTERVAL
    );

    /** The key types the one-argument advisory lock takes. */
    private static final Set<ColumnType> LOCK_KEY_TYPES = Set.of(
        ColumnType.SMALLINT,
        ColumnType.INTEGER,
        ColumnType.BIGINT
    );

    /**
     * The key types the two-argument advisory lock takes, which is also the
     * type set of a {@code lag} or {@code lead} offset, of a
     * {@code split_part} field, of a {@code round} scale, and of an
     * {@code array_length} dimension.
     */
    private static final Set<ColumnType> LOCK_KEY_PAIR_TYPES = Set.of(
        ColumnType.SMALLINT,
        ColumnType.INTEGER
    );

    /** The value types {@code date_trunc} truncates. */
    private static final Set<ColumnType> TRUNCATED_TYPES = Set.of(
        ColumnType.TIMESTAMP,
        ColumnType.TIMESTAMP_WITH_TIME_ZONE,
        ColumnType.DATE,
        ColumnType.INTERVAL
    );

    /**
     * The scalar numeric types a common type widens through, widest last, which
     * is the order PostgreSQL 16 resolves two numeric arguments in.
     */
    private static final List<ColumnType> NUMERIC_WIDENING = List.of(
        ColumnType.SMALLINT,
        ColumnType.INTEGER,
        ColumnType.BIGINT,
        ColumnType.DECIMAL,
        ColumnType.REAL,
        ColumnType.DOUBLE_PRECISION
    );

    /** The common types a numeric {@code generate_series} is defined for. */
    private static final Set<ColumnType> SERIES_TYPES = Set.of(
        ColumnType.INTEGER,
        ColumnType.BIGINT,
        ColumnType.DECIMAL
    );

    /**
     * The scalar numeric families PostgreSQL 16 compares across without
     * converting either operand, so a {@code nullif} of two types of one family
     * returns its first operand as written however wide the second is.
     */
    private static final List<Set<ColumnType>> NUMERIC_FAMILIES = List.of(
        Set.of(ColumnType.SMALLINT, ColumnType.INTEGER, ColumnType.BIGINT),
        Set.of(ColumnType.REAL, ColumnType.DOUBLE_PRECISION)
    );

    /** The value types {@code to_char} formats. */
    private static final Set<ColumnType> FORMATTED_TYPES = Set.of(
        ColumnType.SMALLINT,
        ColumnType.INTEGER,
        ColumnType.BIGINT,
        ColumnType.DECIMAL,
        ColumnType.REAL,
        ColumnType.DOUBLE_PRECISION,
        ColumnType.DATE,
        ColumnType.TIMESTAMP,
        ColumnType.TIMESTAMP_WITH_TIME_ZONE,
        ColumnType.INTERVAL
    );

    /**
     * The names whose arguments may be the whole row of a source, which
     * PostgreSQL defines over a composite value.
     */
    private static final Set<String> ROW_ARGUMENTS = Set.of(
        "concat",
        "jsonb_build_object",
        "to_jsonb",
        "jsonb_agg"
    );

    private static final ResultType TEXT = new ResultType(ColumnType.TEXT);

    private static final ResultType INTEGER = new ResultType(ColumnType.INTEGER);

    private static final ResultType NUMERIC = new ResultType(ColumnType.DECIMAL);

    private static final ResultType DOUBLE_PRECISION = new ResultType(
        ColumnType.DOUBLE_PRECISION
    );

    private static final ResultType DATE = new ResultType(ColumnType.DATE);

    private static final ResultType JSONB = new ResultType(ColumnType.JSONB);

    private static final ResultType BIGINT = new ResultType(ColumnType.BIGINT);

    private static final ResultType BOOLEAN = new ResultType(ColumnType.BOOLEAN);

    private static final ResultType UUID = new ResultType(ColumnType.UUID);

    private static final ResultType TIME = new ResultType(ColumnType.TIME);

    private static final ResultType TIMESTAMP = new ResultType(ColumnType.TIMESTAMP);

    private static final ResultType TIMESTAMP_WITH_TIME_ZONE = new ResultType(
        ColumnType.TIMESTAMP_WITH_TIME_ZONE
    );

    private static final ResultType INTERVAL = new ResultType(ColumnType.INTERVAL);

    /**
     * The rule of each plain call the catalogue held before the added ones, by
     * its own name, which is the whole catalogue of the earlier reading.
     */
    private final Map<String, Rule> plainCalls = Map.ofEntries(
        Map.entry("now", arguments -> fixed(arguments, TIMESTAMP_WITH_TIME_ZONE)),
        Map.entry("gen_random_uuid", arguments -> fixed(arguments, UUID)),
        Map.entry("nextval", this::advanced),
        Map.entry("pg_try_advisory_xact_lock", this::locked),
        Map.entry("lower", this::cased),
        Map.entry("upper", this::cased),
        Map.entry("trim", this::trimmed),
        Map.entry("date_trunc", this::truncated),
        Map.entry("coalesce", this::chosen),
        Map.entry("greatest", this::orderedChoice),
        Map.entry("least", this::orderedChoice)
    );

    /**
     * The rule of each window call of the catalogue, by its own name.
     * {@code lag}, {@code lead}, {@code first_value}, and {@code last_value}
     * read a row of the window frame, which may be absent, so each is nullable
     * however its arguments read.
     */
    private final Map<String, Rule> windowCalls = Map.of(
        "row_number", arguments -> fixed(arguments, BIGINT),
        "rank", arguments -> fixed(arguments, BIGINT),
        "dense_rank", arguments -> fixed(arguments, BIGINT),
        "lag", this::shifted,
        "lead", this::shifted,
        "first_value", this::valued,
        "last_value", this::valued
    );

    /**
     * The rule of each plain call the catalogue added to the earlier ones, by
     * its own name, which only the complete reading sees. No call written with
     * {@code VARIADIC} reaches them, because PostgreSQL 16 defines each for the
     * arguments the query writes one by one.
     */
    private final Map<String, Rule> addedCalls = Map.ofEntries(
        Map.entry("length", arguments -> measured(arguments, INTEGER)),
        Map.entry("md5", arguments -> measured(arguments, TEXT)),
        Map.entry("abs", this::absolute),
        Map.entry("round", this::rounded),
        Map.entry("concat", this::concatenated),
        Map.entry("split_part", this::splitPart),
        Map.entry("regexp_replace", this::replaced),
        Map.entry("to_char", this::formatted),
        Map.entry("to_jsonb", this::converted),
        Map.entry("jsonb_agg", this::collected),
        Map.entry("jsonb_build_object", this::builtObject),
        Map.entry("array_length", this::arrayLength),
        Map.entry("cardinality", this::counted)
    );

    /**
     * The rule of each call PostgreSQL's grammar writes as syntax of its own,
     * by the name the catalogue reads it under, which only the complete reading
     * sees. Each is read from its node rather than from a written name, so no
     * call the query spells with one of these names reaches them.
     */
    private final Map<String, Rule> syntaxCalls = Map.of(
        "nullif", this::nulled,
        "current_date", arguments -> fixed(arguments, DATE),
        "extract", this::extracted
    );

    /**
     * The rule of each current time the grammar writes as syntax of its own,
     * which only the inferring reading sees.
     */
    private final Map<String, Rule> currentTimes = Map.of(
        "current_timestamp", arguments -> fixed(arguments, TIMESTAMP_WITH_TIME_ZONE),
        "localtimestamp", arguments -> fixed(arguments, TIMESTAMP),
        "localtime", arguments -> fixed(arguments, TIME)
    );

    /**
     * Reports whether the catalogue holds one called name in one form and one
     * reading, which its caller reads before it analyzes any argument, so that
     * a call of every other name keeps the rules it has without this catalogue.
     */
    boolean holds(String name, Form form, Reading reading) {
        return rule(name, form, reading) != null;
    }

    /**
     * The result of one catalogue call, and {@code null} for a call this
     * catalogue types no result of in that reading, which its caller reads
     * again in the complete reading or leaves to a cast.
     *
     * @param name      the called name, which is matched case-insensitively
     * @param form      the form the query writes the call in
     * @param reading   the functions of the catalogue this reading sees
     * @param arguments the analyzed arguments, in the order the call writes them
     */
    Result result(String name, Form form, Reading reading, List<Argument> arguments) {
        Rule rule = rule(name, form, reading);

        return rule == null
            ? null
            : rule.result(arguments);
    }

    /**
     * Reports whether one call takes the whole row of a source at an argument
     * position, which PostgreSQL defines over a composite value, so its caller
     * reads a reference to a source there as the row it is rather than as a
     * column it cannot resolve.
     */
    boolean readsRows(String name, Form form) {
        return form == Form.PLAIN && ROW_ARGUMENTS.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * The type one uncast placeholder has at one argument position of a
     * catalogue call, and {@code null} at every position that states none: a
     * position of another call, of another number of arguments, or whose type
     * PostgreSQL 16 takes from the arguments rather than from the position
     * itself, such as a {@code coalesce} argument or the value {@code lag}
     * reads.
     *
     * <p>These are the types {@link #accepted} reads such a placeholder as, so
     * a call of a placeholder typed here states the result it states for a
     * typed argument of the same type.
     *
     * <p>No added function states one, so every position of a syntax form and
     * every added name states none, while a variadic call keeps the type the
     * earlier function of its name states for the position.
     *
     * @param name     the called name, which is matched case-insensitively
     * @param form     the form the query writes the call in
     * @param arity    the number of arguments the call writes
     * @param position the zero-based position of the argument among them
     */
    ColumnType placeholderType(String name, Form form, int arity, int position) {
        if (position < 0 || position >= arity) {
            return null;
        }

        String called = name.toLowerCase(Locale.ROOT);

        if (form == Form.WINDOW) {
            return isShifting(called) && arity <= 3 && position == 1
                ? ColumnType.INTEGER
                : null;
        }

        return switch (called) {
            case "lower", "upper" -> arity == 1
                ? ColumnType.TEXT
                : null;
            case "trim" -> arity <= 2
                ? ColumnType.TEXT
                : null;
            case "date_trunc" -> arity >= 2 && arity <= 3 && position != 1
                ? ColumnType.TEXT
                : null;
            case "pg_try_advisory_xact_lock" -> switch (arity) {
                case 1 -> ColumnType.BIGINT;
                case 2 -> ColumnType.INTEGER;
                default -> null;
            };
            default -> null;
        };
    }

    /**
     * The type of the series one {@code generate_series} source generates, and
     * {@code null} for arguments that make none sqlcj reads. A series is read as
     * a source alone, so no call map holds it and a projected call of it states
     * no result here.
     *
     * <p>A numeric series has two bounds and an optional step, and the common
     * type of all of them, so a {@code smallint} beside a wider argument widens
     * while {@code smallint} arguments alone, which PostgreSQL 16 finds
     * ambiguous, make no series. Every other series is one of time.
     */
    ColumnType seriesType(List<Argument> arguments) {
        if (arguments.size() < 2 || arguments.size() > 3) {
            return null;
        }

        ResultType common = commonType(arguments, null);

        if (common != null && !common.array() && SERIES_TYPES.contains(common.type())) {
            return common.type();
        }

        return arguments.size() == 3
            ? timeSeriesType(arguments.subList(0, 2), arguments.get(2))
            : null;
    }

    /**
     * The type of the series two time bounds and their step generate, which is
     * a {@code timestamptz} where either bound is one and a {@code timestamp}
     * otherwise. An untyped literal takes the type its position states, but one
     * bound at least has to state its own, and the step is an {@code interval}.
     */
    private ColumnType timeSeriesType(List<Argument> bounds, Argument step) {
        if (step.kind() != Kind.LITERAL && scalarType(step) != ColumnType.INTERVAL) {
            return null;
        }

        ColumnType series = null;

        for (Argument bound : bounds) {
            if (bound.kind() == Kind.LITERAL) {
                continue;
            }

            ColumnType type = scalarType(bound);

            if (type == ColumnType.TIMESTAMP_WITH_TIME_ZONE) {
                series = type;
            } else if (type != ColumnType.TIMESTAMP) {
                return null;
            } else if (series == null) {
                series = type;
            }
        }

        return series;
    }

    /** Reports whether one name is a window call that reads a shifted row. */
    private boolean isShifting(String name) {
        return "lag".equals(name) || "lead".equals(name);
    }

    /**
     * The rule one call reads, and {@code null} for a call this catalogue holds
     * none of in that reading.
     *
     * <p>The earlier reading sees the functions the catalogue held before the
     * added ones alone, so a call of an added function and every call of a
     * syntax form states nothing there. A plain call written with
     * {@code VARIADIC} reads those earlier functions in either reading, because
     * each added function is defined for no variadic spelling.
     */
    private Rule rule(String name, Form form, Reading reading) {
        String called = name.toLowerCase(Locale.ROOT);

        Map<String, Rule> earlier = switch (form) {
            case PLAIN, VARIADIC -> plainCalls;
            case WINDOW -> windowCalls;
            case SYNTAX -> Map.<String, Rule>of();
        };

        Rule rule = earlier.get(called);

        if (rule != null || reading == Reading.EARLIER) {
            return rule;
        }

        return switch (form) {
            case PLAIN -> addedCalls.get(called);
            case SYNTAX -> reading == Reading.INFERRED && currentTimes.containsKey(called)
                ? currentTimes.get(called)
                : syntaxCalls.get(called);
            case WINDOW, VARIADIC -> null;
        };
    }

    /**
     * The result of one call that takes no argument and never returns
     * {@code NULL}, and {@code null} where the query writes an argument.
     */
    private Result fixed(List<Argument> arguments, ResultType type) {
        return arguments.isEmpty()
            ? new Result(type, true)
            : null;
    }

    /**
     * The result of {@code nextval}, which advances the sequence its argument
     * names. The name reaches the database as written, so no type is read from
     * it and a typed argument, which names no sequence, leaves the call
     * untyped.
     */
    private Result advanced(List<Argument> arguments) {
        return strict(BIGINT, accepted(arguments, 1, Set.of(), null));
    }

    /**
     * The result of {@code pg_try_advisory_xact_lock}, which takes one
     * {@code bigint} key or two {@code integer} ones.
     */
    private Result locked(List<Argument> arguments) {
        List<Argument> keys = switch (arguments.size()) {
            case 1 -> accepted(arguments, 1, LOCK_KEY_TYPES, ColumnType.BIGINT);
            case 2 -> accepted(arguments, 2, LOCK_KEY_PAIR_TYPES, ColumnType.INTEGER);
            default -> null;
        };

        return strict(BOOLEAN, keys);
    }

    /** The result of {@code lower} and {@code upper}, which is a text of a text. */
    private Result cased(List<Argument> arguments) {
        return strict(TEXT, accepted(arguments, 1, TEXT_TYPES, ColumnType.TEXT));
    }

    /**
     * The result of {@code first_value} and {@code last_value}, which is the
     * type of the one value they read.
     */
    private Result valued(List<Argument> arguments) {
        return arguments.size() == 1
            ? nullable(commonType(arguments, null))
            : null;
    }

    /**
     * The result of {@code trim}, whose characters and string are each accepted
     * as {@code lower}'s argument is, in either of the spellings the parser
     * reports as one or two arguments.
     */
    private Result trimmed(List<Argument> arguments) {
        if (arguments.isEmpty() || arguments.size() > 2) {
            return null;
        }

        return strict(
            TEXT,
            accepted(arguments, arguments.size(), TEXT_TYPES, ColumnType.TEXT)
        );
    }

    /**
     * The result of {@code date_trunc}, whose unit and time zone are accepted as
     * {@code lower}'s argument is, and whose result type PostgreSQL 16 takes
     * from the truncated value and from whether a time zone is written: a
     * {@code timestamp} value alone stays a {@code timestamp}, an
     * {@code interval} stays an {@code interval} and takes no time zone, and
     * every other accepted value, a time zone included, is a
     * {@code timestamptz}.
     */
    private Result truncated(List<Argument> arguments) {
        if (arguments.size() < 2 || arguments.size() > 3) {
            return null;
        }

        List<Argument> units = new ArrayList<>();

        units.add(arguments.get(0));

        if (arguments.size() == 3) {
            units.add(arguments.get(2));
        }

        List<Argument> accepted = accepted(units, units.size(), TEXT_TYPES, ColumnType.TEXT);

        if (accepted == null) {
            return null;
        }

        ResultType truncated = truncatedType(arguments.get(1), arguments.size() == 3);

        if (truncated == null) {
            return null;
        }

        List<Argument> read = new ArrayList<>(accepted);

        read.add(arguments.get(1));

        return strict(truncated, read);
    }

    /**
     * The type one truncated value states, and {@code null} for a value
     * {@code date_trunc} states no result type for: one of another type, one of
     * no type, and an {@code interval} written beside a time zone, which
     * PostgreSQL 16 defines no {@code date_trunc} for.
     */
    private ResultType truncatedType(Argument value, boolean zoned) {
        ColumnType type = scalarType(value);

        if (type == null || !TRUNCATED_TYPES.contains(type)) {
            return null;
        }

        if (type == ColumnType.INTERVAL) {
            return zoned
                ? null
                : INTERVAL;
        }

        return type == ColumnType.TIMESTAMP && !zoned
            ? TIMESTAMP
            : TIMESTAMP_WITH_TIME_ZONE;
    }

    /**
     * The result of {@code coalesce}, which is the common type of its arguments
     * and reads no {@code NULL} as soon as one argument does.
     */
    private Result chosen(List<Argument> arguments) {
        if (arguments.isEmpty()) {
            return null;
        }

        ResultType type = commonType(arguments, TEXT);

        return type == null
            ? null
            : new Result(type, arguments.stream().anyMatch(Argument::nonNull));
    }

    /**
     * The result of {@code greatest} and {@code least}, which are
     * {@code coalesce}'s except that PostgreSQL 16 orders no {@code json}
     * value, so a {@code json} argument leaves the call untyped.
     */
    private Result orderedChoice(List<Argument> arguments) {
        boolean json = arguments.stream()
            .map(Argument::type)
            .anyMatch(type -> type != null && type.type() == ColumnType.JSON);

        return json
            ? null
            : chosen(arguments);
    }

    /**
     * The result of {@code lag} and {@code lead}: the common type of the read
     * value and the default beside it, with the offset between them accepted as
     * a {@code smallint} or an {@code integer}, which PostgreSQL 16 requires.
     */
    private Result shifted(List<Argument> arguments) {
        if (arguments.isEmpty() || arguments.size() > 3) {
            return null;
        }

        if (
            arguments.size() > 1
                && accepted(
                    arguments.subList(1, 2),
                    1,
                    LOCK_KEY_PAIR_TYPES,
                    ColumnType.INTEGER
                ) == null
        ) {
            return null;
        }

        List<Argument> valued = new ArrayList<>();

        valued.add(arguments.get(0));

        if (arguments.size() == 3) {
            valued.add(arguments.get(2));
        }

        return nullable(commonType(valued, null));
    }

    /**
     * The result of {@code length} and {@code md5}, which measure one value of
     * PostgreSQL's text category or one {@code bytea} and are strict.
     */
    private Result measured(List<Argument> arguments, ResultType type) {
        return strict(type, accepted(arguments, 1, MEASURED_TYPES, null));
    }

    /**
     * The result of {@code abs}, which is its argument's own numeric type, so
     * the argument has to state one.
     */
    private Result absolute(List<Argument> arguments) {
        if (arguments.size() != 1) {
            return null;
        }

        ColumnType type = numericType(arguments.get(0));

        return type == null
            ? null
            : strict(new ResultType(type), arguments);
    }

    /**
     * The result of {@code round}, whose value has to state a numeric type:
     * PostgreSQL 16 rounds a {@code numeric} to a {@code numeric} and resolves
     * every other numeric type to the {@code double precision} it prefers,
     * while the two-argument form is defined for a {@code numeric} value alone
     * and takes a {@code smallint} or an {@code integer} scale.
     */
    private Result rounded(List<Argument> arguments) {
        if (arguments.isEmpty() || arguments.size() > 2) {
            return null;
        }

        ColumnType value = numericType(arguments.get(0));

        if (value == null) {
            return null;
        }

        if (arguments.size() == 1) {
            return strict(
                value == ColumnType.DECIMAL
                    ? NUMERIC
                    : DOUBLE_PRECISION,
                arguments
            );
        }

        if (value != ColumnType.DECIMAL) {
            return null;
        }

        List<Argument> scale = accepted(
            arguments.subList(1, 2),
            1,
            LOCK_KEY_PAIR_TYPES,
            null
        );

        return scale == null
            ? null
            : strict(NUMERIC, read(List.of(arguments.get(0)), scale));
    }

    /**
     * The result of {@code concat}, which is a {@code text} of one or more
     * arguments of any kind and never {@code NULL}, because PostgreSQL 16 skips
     * a {@code NULL} argument rather than returning one.
     */
    private Result concatenated(List<Argument> arguments) {
        return arguments.isEmpty()
            ? null
            : new Result(TEXT, true);
    }

    /**
     * The result of {@code split_part}, whose string and delimiter are accepted
     * as {@code lower}'s argument is and whose field is a {@code smallint} or an
     * {@code integer}.
     */
    private Result splitPart(List<Argument> arguments) {
        if (arguments.size() != 3) {
            return null;
        }

        List<Argument> strings = accepted(arguments.subList(0, 2), 2, TEXT_TYPES, null);
        List<Argument> field = accepted(arguments.subList(2, 3), 1, LOCK_KEY_PAIR_TYPES, null);

        return strings == null || field == null
            ? null
            : strict(TEXT, read(strings, field));
    }

    /**
     * The result of {@code regexp_replace}, whose string, pattern, replacement,
     * and flags are each accepted as {@code lower}'s argument is.
     */
    private Result replaced(List<Argument> arguments) {
        if (arguments.size() < 3 || arguments.size() > 4) {
            return null;
        }

        return strict(TEXT, accepted(arguments, arguments.size(), TEXT_TYPES, null));
    }

    /**
     * The result of {@code to_char}, whose value has to state one of the types
     * PostgreSQL 16 formats and whose format is accepted as {@code lower}'s
     * argument is.
     */
    private Result formatted(List<Argument> arguments) {
        if (arguments.size() != 2) {
            return null;
        }

        List<Argument> value = values(
            arguments.subList(0, 1),
            type -> !type.array() && FORMATTED_TYPES.contains(type.type())
        );

        List<Argument> format = accepted(arguments.subList(1, 2), 1, TEXT_TYPES, null);

        return value == null || format == null
            ? null
            : strict(TEXT, read(value, format));
    }

    /**
     * The result of {@code extract}, which is the {@code numeric} PostgreSQL 16
     * returns for every field: the field itself is the string constant the
     * grammar writes, and the source has to state one of the types a field is
     * read from.
     */
    private Result extracted(List<Argument> arguments) {
        if (arguments.size() != 2) {
            return null;
        }

        List<Argument> field = accepted(arguments.subList(0, 1), 1, TEXT_TYPES, null);

        List<Argument> source = values(
            arguments.subList(1, 2),
            type -> !type.array() && EXTRACTED_TYPES.contains(type.type())
        );

        return field == null || source == null
            ? null
            : strict(NUMERIC, read(field, source));
    }

    /**
     * The result of {@code to_jsonb}, which is a {@code jsonb} of one value of
     * any type and is strict.
     */
    private Result converted(List<Argument> arguments) {
        return strict(JSONB, values(arguments, type -> true));
    }

    /**
     * The result of {@code jsonb_agg}, which is a {@code jsonb} of one value of
     * any type and is nullable however that value reads, because the aggregate
     * returns {@code NULL} over no row.
     */
    private Result collected(List<Argument> arguments) {
        return values(arguments, type -> true) == null
            ? null
            : new Result(JSONB, false);
    }

    /**
     * The result of {@code jsonb_build_object}, which is a {@code jsonb} of an
     * even number of arguments of any kind, the empty object included, and never
     * {@code NULL}.
     */
    private Result builtObject(List<Argument> arguments) {
        return arguments.size() % 2 == 0
            ? new Result(JSONB, true)
            : null;
    }

    /**
     * The result of {@code array_length}, whose array has to state an array type
     * and whose dimension is a {@code smallint} or an {@code integer}. It is
     * nullable however its arguments read, because an array holds no such
     * dimension.
     */
    private Result arrayLength(List<Argument> arguments) {
        if (arguments.size() != 2) {
            return null;
        }

        List<Argument> array = values(arguments.subList(0, 1), ResultType::array);
        List<Argument> dimension = accepted(
            arguments.subList(1, 2),
            1,
            LOCK_KEY_PAIR_TYPES,
            null
        );

        return array == null || dimension == null
            ? null
            : new Result(INTEGER, false);
    }

    /**
     * The result of {@code cardinality}, which counts the elements of one array
     * and is strict.
     */
    private Result counted(List<Argument> arguments) {
        return strict(INTEGER, values(arguments, ResultType::array));
    }

    /**
     * The result of {@code nullif}, which PostgreSQL 16 returns as its
     * {@code =} reads the first operand: its stated type, with a scalar
     * {@code varchar} read as the {@code text} the comparison resolves to, and
     * no result at all where that comparison is one PostgreSQL defines none of,
     * which {@code json} and {@code cidr} are. It is nullable, because the
     * equal case returns {@code NULL}.
     */
    private Result nulled(List<Argument> arguments) {
        if (arguments.size() != 2 || arguments.get(0).kind() != Kind.TYPED) {
            return null;
        }

        ResultType type = comparedType(arguments.get(0).type());

        if (type.type() == ColumnType.JSON || type.type() == ColumnType.CIDR) {
            return null;
        }

        return comparable(type, arguments.get(1))
            ? new Result(type, false)
            : null;
    }

    /**
     * The type one {@code nullif} operand is compared as, which reads a scalar
     * {@code varchar} of no blank-padded spelling as the {@code text} its
     * {@code =} resolves to and every other type as itself, so that a
     * {@code text} and such a {@code varchar} are one type here.
     */
    private ResultType comparedType(ResultType type) {
        return !type.array() && !type.blankPadded() && type.type() == ColumnType.VARCHAR
            ? TEXT
            : type;
    }

    /**
     * Reports whether one second {@code nullif} argument is one PostgreSQL 16
     * compares with the first without converting it: an untyped literal, which
     * takes the first argument's type; the same compared type; or, beside a
     * numeric first argument, a numeric one of the same family, which
     * PostgreSQL compares across, or one no wider, which it widens to the first
     * argument's own type.
     */
    private boolean comparable(ResultType type, Argument other) {
        if (other.kind() == Kind.LITERAL) {
            return true;
        }

        if (other.kind() != Kind.TYPED) {
            return false;
        }

        ResultType compared = comparedType(other.type());

        if (type.isSameAs(compared)) {
            return true;
        }

        int value = numericRank(type);
        int rank = numericRank(compared);

        if (value < 0 || rank < 0) {
            return false;
        }

        return rank <= value || sameFamily(type.type(), compared.type());
    }

    /** Reports whether two scalar numeric types are of one numeric family. */
    private boolean sameFamily(ColumnType type, ColumnType other) {
        return NUMERIC_FAMILIES.stream()
            .anyMatch(family -> family.contains(type) && family.contains(other));
    }

    /**
     * How wide one scalar numeric type is, widest last, and {@code -1} for every
     * type a common type widens through none of.
     */
    private int numericRank(ResultType type) {
        return type.array()
            ? -1
            : NUMERIC_WIDENING.indexOf(type.type());
    }

    /**
     * The scalar numeric type one argument states, and {@code null} for an
     * argument that states another type and for one that states none at all,
     * which a position the result type is read from accepts no argument of.
     */
    private ColumnType numericType(Argument argument) {
        if (argument.kind() != Kind.TYPED) {
            return null;
        }

        ColumnType type = scalarType(argument);

        return type != null && NUMERIC_WIDENING.contains(type)
            ? type
            : null;
    }

    /**
     * The value arguments of one call whose result the position rather than the
     * arguments states, each accepted where {@code accepts} reads the type it
     * states, and {@code null} where the argument list is not one argument or
     * the one argument is not one such a position takes.
     *
     * <p>An argument of no type is accepted and read as nullable, because it
     * reaches the database as written and PostgreSQL rather than sqlcj states
     * what it returns. A string literal, {@code NULL}, and an uncast
     * placeholder state no type at all, and each such position is one of
     * several PostgreSQL 16 defines, so none of them is accepted and the call is
     * left untyped instead.
     */
    private List<Argument> values(List<Argument> arguments, Predicate<ResultType> accepts) {
        if (arguments.size() != 1) {
            return null;
        }

        Argument argument = arguments.get(0);

        return switch (argument.kind()) {
            case TYPED -> accepts.test(argument.type())
                ? arguments
                : null;
            case UNTYPED -> arguments;
            default -> null;
        };
    }

    /** The arguments of two accepted argument lists, in that order. */
    private List<Argument> read(List<Argument> arguments, List<Argument> others) {
        List<Argument> read = new ArrayList<>(arguments);

        read.addAll(others);

        return read;
    }

    /**
     * The arguments of one call whose result does not depend on them, each read
     * at a position that accepts {@code types} and states
     * {@code placeholderType} for a placeholder, and {@code null} where the
     * argument list is not that many arguments or an argument is one such a
     * position does not accept.
     *
     * <p>A typed argument of another type leaves the call untyped, because
     * PostgreSQL 16 defines no such call. An untyped literal is accepted, as
     * PostgreSQL resolves one at these positions, and so is an argument of no
     * type, which reaches the database as written and is read as nullable; an
     * uncast placeholder takes the type the position states.
     */
    private List<Argument> accepted(
        List<Argument> arguments,
        int count,
        Set<ColumnType> types,
        ColumnType placeholderType
    ) {
        if (arguments.size() != count) {
            return null;
        }

        List<Argument> accepted = new ArrayList<>();

        for (Argument argument : arguments) {
            switch (argument.kind()) {
                case TYPED -> {
                    ColumnType type = scalarType(argument);

                    if (type == null || !types.contains(type)) {
                        return null;
                    }

                    accepted.add(argument);
                }
                case PLACEHOLDER -> accepted.add(
                    placeholderType == null
                        ? Argument.untyped()
                        : Argument.typed(new ResultType(placeholderType), argument.nonNull())
                );
                default -> accepted.add(argument);
            }
        }

        return accepted;
    }

    /**
     * The common type of the arguments one result depends on, {@code none} where
     * no argument is typed, and {@code null} where they resolve to no single
     * type.
     *
     * <p>An untyped literal takes no part, because PostgreSQL resolves it to the
     * type the other arguments state, while an argument of no type, an uncast
     * placeholder at a position that states none included, leaves the call
     * untyped. Arguments of one type, their enum type, array spelling, and
     * blank-padded spelling included, have that type; scalar numeric arguments
     * of different types widen to the widest of them, which is PostgreSQL's own
     * resolution; every other mix is left untyped, because PostgreSQL resolves
     * it by argument order, which no single type states.
     */
    private ResultType commonType(List<Argument> arguments, ResultType none) {
        List<ResultType> typed = new ArrayList<>();

        for (Argument argument : arguments) {
            switch (argument.kind()) {
                case TYPED -> typed.add(argument.type());
                case LITERAL -> {
                }
                default -> {
                    return null;
                }
            }
        }

        if (typed.isEmpty()) {
            return none;
        }

        ResultType first = typed.get(0);

        if (typed.stream().allMatch(first::isSameAs)) {
            return first;
        }

        int widest = -1;

        for (ResultType type : typed) {
            int rank = type.array() || type.type() == ColumnType.ENUM
                ? -1
                : NUMERIC_WIDENING.indexOf(type.type());

            if (rank < 0) {
                return null;
            }

            widest = Math.max(widest, rank);
        }

        return new ResultType(NUMERIC_WIDENING.get(widest));
    }

    /**
     * The result of one strict function of the given arguments, which reads no
     * {@code NULL} exactly where every argument does, and {@code null} where the
     * arguments are not the ones it accepts.
     */
    private Result strict(ResultType type, List<Argument> arguments) {
        return arguments == null
            ? null
            : new Result(type, arguments.stream().allMatch(Argument::nonNull));
    }

    /** One nullable result of the given type, and none where it has none. */
    private Result nullable(ResultType type) {
        return type == null
            ? null
            : new Result(type, false);
    }

    /**
     * The scalar type one argument states, and {@code null} for an argument of
     * no type and for one whose type is an array or an enum type, which no
     * position of a fixed type set accepts.
     */
    private ColumnType scalarType(Argument argument) {
        ResultType type = argument.type();

        return type == null || type.array() || type.type() == ColumnType.ENUM
            ? null
            : type.type();
    }

    /** The rule one catalogue call states its result by. */
    private interface Rule {

        /**
         * The result of this call for the given arguments, and {@code null}
         * where they are not the arguments it accepts.
         */
        Result result(List<Argument> arguments);
    }

    /** The form one call is written in, which decides the names it may carry. */
    enum Form {

        /** A call written as a plain function call, such as {@code lower(s)}. */
        PLAIN,

        /** A call written with {@code OVER}, such as {@code rank() OVER ()}. */
        WINDOW,

        /**
         * A plain call written with {@code VARIADIC}, such as
         * {@code concat(VARIADIC xs)}, which passes one array as the arguments
         * themselves.
         */
        VARIADIC,

        /**
         * A call PostgreSQL's grammar writes as syntax of its own, such as
         * {@code nullif(x, y)}, {@code current_date}, and
         * {@code extract(field FROM source)}, which the catalogue reads from the
         * node it is rather than from a written name.
         */
        SYNTAX
    }

    /** The functions of the catalogue one reading of a call sees. */
    enum Reading {

        /**
         * The functions the catalogue held before the added ones, which a caller
         * reads a call in first, so that a call these functions state a result
         * of keeps exactly that result.
         */
        EARLIER,

        /** Every function the catalogue holds, but no current time. */
        ALL,

        /**
         * Every function and every current time, over arguments that are
         * expressions, such as {@code round(total * 1.19, 2)}. A caller reads a
         * call in it last, so a call that states a result without it keeps
         * exactly that result.
         */
        INFERRED
    }

    /** What one analyzed argument states about its type. */
    enum Kind {

        /** An argument of a known type, such as a column of a mapped type. */
        TYPED,

        /**
         * An untyped literal — a string literal or {@code NULL} — which takes
         * the type its position or the other arguments state.
         */
        LITERAL,

        /**
         * An uncast placeholder, which takes the type its position states and
         * has none at a position that states one for no placeholder.
         */
        PLACEHOLDER,

        /** An argument of no type, which reaches the database as written. */
        UNTYPED
    }

    /**
     * One type a catalogue call reports, written as a result column carries it:
     * the column type, the declared enum type it names, whether it is an array
     * of that type, whether its declared spelling is blank padded, and the domain
     * of the elements that an {@code array_agg} collects.
     */
    record ResultType(
        ColumnType type,
        String enumType,
        boolean array,
        boolean blankPadded,
        String elementDomain
    ) {

        /** One scalar type of no enum type and no blank-padded spelling. */
        ResultType(ColumnType type) {
            this(type, null, false, false);
        }

        /** One type that is no array of a domain. */
        ResultType(ColumnType type, String enumType, boolean array, boolean blankPadded) {
            this(type, enumType, array, blankPadded, null);
        }

        /**
         * Reports whether two types are one type to this subset, which does not
         * tell an array of a domain from an array of its base type.
         */
        private boolean isSameAs(ResultType other) {
            return type == other.type
                && Objects.equals(enumType, other.enumType)
                && array == other.array
                && blankPadded == other.blankPadded;
        }
    }

    /**
     * The result of one catalogue call: its type and whether it reads no
     * {@code NULL}.
     */
    record Result(ResultType type, boolean nonNull) {
    }

    /**
     * One analyzed argument of a catalogue call: what it states about its type,
     * that type where it states one, and whether it reads no {@code NULL}.
     */
    record Argument(Kind kind, ResultType type, boolean nonNull) {

        /** One argument of a known type. */
        static Argument typed(ResultType type, boolean nonNull) {
            return new Argument(Kind.TYPED, type, nonNull);
        }

        /**
         * One untyped literal, which is non-null unless it is the {@code NULL}
         * literal itself.
         */
        static Argument literal(boolean nonNull) {
            return new Argument(Kind.LITERAL, null, nonNull);
        }

        /** One uncast placeholder, typed by the position it stands at. */
        static Argument placeholder(boolean nonNull) {
            return new Argument(Kind.PLACEHOLDER, null, nonNull);
        }

        /** One argument of no type, which is read as nullable. */
        static Argument untyped() {
            return new Argument(Kind.UNTYPED, null, false);
        }
    }
}
