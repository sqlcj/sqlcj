---
description: Find the Java type that sqlcj uses for a PostgreSQL type, and replace it with a type of your own.
---

# PostgreSQL types

Use this page to look up the Java type of a PostgreSQL type, and to replace it
with a type of your own.

## Type table

| PostgreSQL | Java |
| --- | --- |
| `SMALLINT`, `INT2`, `SMALLSERIAL`, `SERIAL2` | `Short` |
| `INTEGER`, `INT`, `INT4`, `SERIAL`, `SERIAL4` | `Integer` |
| `BIGINT`, `INT8`, `BIGSERIAL`, `SERIAL8` | `Long` |
| `NUMERIC`, `DECIMAL` | `java.math.BigDecimal` |
| `REAL`, `FLOAT4`, `FLOAT(1)` to `FLOAT(24)` | `Float` |
| `DOUBLE PRECISION`, `FLOAT8`, `FLOAT`, `FLOAT(25)` to `FLOAT(53)` | `Double` |
| `BOOLEAN`, `BOOL` | `Boolean` |
| `TEXT`, `VARCHAR`, `CHARACTER VARYING`, `CHAR`, `CHARACTER`, `CITEXT` | `String` |
| `UUID` | `java.util.UUID` |
| `DATE` | `java.time.LocalDate` |
| `TIME`, `TIME WITHOUT TIME ZONE` | `java.time.LocalTime` |
| `TIMESTAMP`, `TIMESTAMP WITHOUT TIME ZONE` | `java.time.LocalDateTime` |
| `TIMESTAMPTZ`, `TIMESTAMP WITH TIME ZONE` | `java.time.OffsetDateTime` |
| `INTERVAL` | `org.sqlcj.runtime.type.SqlInterval` |
| `JSON`, `JSONB` | `String` |
| `BYTEA` | `byte[]` |
| `INET`, `CIDR`, `MACADDR`, `MACADDR8` | `String` |
| An enum type | A [generated enum](generated-code.md#enums) |
| A [domain](#domains) | The Java type of its base type |
| An [array](#arrays) | `java.util.List` |

Upper and lower case do not matter, and neither does a length or a precision:
`VARCHAR(255)` is a `String` and `NUMERIC(10, 2)` is a `BigDecimal`. The fields
of an interval, as in `INTERVAL DAY TO SECOND`, do not matter either.

If a domain or an enum type has the name of a built-in type, sqlcj uses the
built-in type.

Some types need care:

- `CHAR(n)`: PostgreSQL fills the value with spaces. `ab` in a `CHAR(3)` column
  comes back as `ab` and one space.
- `TIMESTAMPTZ`: PostgreSQL does not store the offset. The value you read is the
  same instant, but its offset can differ. Compare with `isEqual`.
- `JSON` and `JSONB`: the `String` is the JSON text. sqlcj does not parse it.
  `JSONB` text comes back in PostgreSQL's format, not in yours.
- `BYTEA`: two records with equal bytes are not `equals`, because Java compares
  arrays by reference.
- `INET` and `CIDR`: the text includes the netmask, as in `192.168.0.10/24`.
- `CITEXT`: PostgreSQL ignores case when it compares the values. Java does not.
  The name can include the schema of the extension, as in `extensions.citext`.

### Intervals

`SqlInterval` is a record with `months`, `days`, and `microseconds`, because
PostgreSQL stores an interval that way. Create one from a `Period` or a
`Duration`:

```java
SqlInterval week = SqlInterval.of(Period.ofDays(7));
SqlInterval hour = SqlInterval.of(Duration.ofHours(1));
Period period = week.toPeriod();
```

`toPeriod()` and `toDuration()` throw an exception if the value does not fit.
Reading an interval needs PostgreSQL's default `IntervalStyle`, which is
`postgres`.

## Enums

An enum type in your schema files becomes a Java enum:

```sql
CREATE TYPE user_status AS ENUM ('active', 'blocked');

ALTER TABLE users
    ADD COLUMN status user_status NOT NULL DEFAULT 'active';
```

`UsersRow` then has the component `UserStatus status`, and a parameter that you
compare with the column is a `UserStatus`. [Enums](generated-code.md#enums)
shows the generated enum.

## Domains

A column of a domain has the Java type of the domain's base type:

```sql
CREATE DOMAIN email_address AS TEXT CHECK (VALUE LIKE '%@%');
```

- sqlcj does not check the domain's `CHECK`. PostgreSQL does.
- `NOT NULL` in the domain does not count. Write `NOT NULL` at the column.
- A [type override](#type-overrides) can give the domain a Java type of its own.

## Arrays

A one-dimensional array is a `List`. `TEXT[]` is a `List<String>`, and its
elements can be `null`. You can also write `TEXT ARRAY`. A size, as in
`TEXT[3]`, is ignored, as in PostgreSQL.

Arrays of `BYTEA`, `JSON`, `JSONB`, or a domain, and arrays with more than one
dimension, have no Java type.

## Column nullness

A column is never null if your schema files declare it `NOT NULL`, or as a
primary key, an identity, or a `SERIAL` type. Every other column is `@Nullable`.

A `LEFT`, `RIGHT`, or `FULL JOIN` makes the columns of the side it can leave
empty `@Nullable` too.

A `FULL JOIN` with `USING` or `NATURAL` has one column for both tables. It is
`@Nullable` if the column is nullable in either table, as `email` is here if it
is in `users` or in `contacts`:

```sql
SELECT email
FROM users
FULL JOIN contacts USING (email);
```

## Types without a Java type

These types have no Java type:

- built-in types that the [type table](#type-table) does not list, such as
  `TIMETZ`, `MONEY`, `XML`, `BIT`, `TSVECTOR`, and `POINT`
- range types, composite types, and types of extensions such as PostGIS
- the arrays that [Arrays](#arrays) excludes
- a domain over one of these types

A table can still have such a column. sqlcj rejects only a query that reads it,
compares it with a parameter, or includes it in a `*`:

```text
Column 'address' has unsupported type ADDRESS
```

List the columns you need instead of `*`, or cast the column, as in
`address::text AS address`. `address IS NULL` always works.

## Type overrides

An override replaces the Java type with a class of yours. In this example,
`users.id` becomes a `UserId` instead of a `Long`:

```yaml
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
  overrides:
    - column: [users.id, orders.user_id]
      javaType: com.example.app.UserId
      converter: com.example.app.UserIdConverter
```

Write the two classes in your own source code:

```java
public record UserId(long value) {
}
```

```java
public final class UserIdConverter implements ValueConverter<Long, UserId> {
    @Override
    public UserId fromDatabase(Long value) {
        return new UserId(value);
    }

    @Override
    public Long toDatabase(UserId value) {
        return value.value();
    }
}
```

`UsersRow` now has the component `UserId id`, and a parameter that you compare
with `users.id` is a `UserId`.
[Configuration](configuration.md#override-fields) lists the fields.

### Converter rules

- The first type of `ValueConverter` is the Java type without the override, from
  the [type table](#type-table). For an enum type, it is the generated enum. For
  an array, it is the type of the elements.
- The converter never gets `null` and must not return `null`. A `NULL` stays
  `null` without it.
- The class is `public` and has a public constructor without parameters.
- Each repository creates one converter and uses it from all threads, so it must
  be thread-safe.
- sqlcj runs before your classes are compiled. A missing class or a wrong type
  in a converter is therefore an error of the Java compiler, in the generated
  file.

### Where an override applies

An override of a **type** applies to every result and parameter of that type,
also to a cast or a function such as `count(*)`.

An override of a **column** or a **domain** applies to:

- the column, also through a join, a subquery, a `WITH` query, a view, or
  `RETURNING`
- a parameter that is compared with the column or written to it
- `array_agg` of the column
- a cast to the domain

It does not apply to other expressions, such as `max(id)`, `coalesce`, or
`CASE`. They have the normal Java type, or the one of a type override.

- In a `UNION` or a `JOIN ... USING`, both sides must have the same override.
- An array is converted element by element, so `UUID[]` becomes a `List` of your
  type.
- The pattern of a `LIKE` or of a regular expression such as `~`, and the values
  of `LIMIT` and `OFFSET`, keep their normal types. With a cast, as in
  `LIMIT :size::bigint`, the override of that type applies.
- If you rename a table, a column, or a domain after you create a view, the
  override does not apply to what you read through that view.

### Which override wins

If several overrides match, the most specific one wins: first the column, then
the domain, then the type. For the same target, the entry's override wins over
the top-level one.

### Arrays of a domain

The PostgreSQL driver cannot read an array of a domain over a number, `boolean`,
`uuid`, a date, a time, or a timestamp. sqlcj rejects a query that returns
`array_agg` of a column with such a domain, also through a subquery or a view, and
with or without an override. Cast the array to the base type:

```sql
SELECT array_agg(age)::integer[] AS ages
FROM users;
```

- The override does not apply to the array then.
- An array that the query does not return needs no cast, as in `WHERE age = ANY (ages)`.
  Only a comparison with a parameter does, and the parameter needs it too, as in
  `ages::integer[] = :ages::integer[]`. This holds for every domain, also over a
  text type.
- If `array_agg` collects a value that a subquery computes with `coalesce`,
  `first_value`, a scalar subquery, or a `UNION`, or the column of a
  `JOIN ... USING`, sqlcj does not know the domain. Write the cast there too.
  Without it, the query is accepted and fails when you read the result.
