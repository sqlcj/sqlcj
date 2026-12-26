---
description: Look up every field of sqlcj.yaml, from the SQL files and the Java package to type overrides.
---

# Configuration

Use this page to look up a field of `sqlcj.yaml`. A complete file looks like
this:

```yaml
version: "1"
sql:
  - name: User
    schema: sql/schema.sql
    queries: sql/users.sql
  - name: Order
    schema: sql/migrations
    queries: sql/orders.sql
    namespace: sales
    java:
      package: com.example.app.sales.db
java:
  package: com.example.app.db
  out: target/generated-sources/sqlcj
  overrides:
    - column: [users.id, orders.user_id]
      javaType: com.example.app.UserId
      converter: com.example.app.UserIdConverter
```

Each item under `sql` is an **entry**. An entry has one query file and becomes
one repository class.

## Fields

| Field | Required | Meaning |
| --- | --- | --- |
| `version` | yes | The version of this file format. The only value is `"1"`, with quotes. |
| `sql` | yes | A list of one or more entries. |
| `sql[].name` | yes | The name of the entry. `User` gives the class `UserRepository`. It must be a valid Java identifier. |
| `sql[].schema` | yes | The [schema files](schema-input.md): a file, a directory, or a list of both. |
| `sql[].queries` | yes | The [query file](queries.md). It is one file. |
| `sql[].namespace` | no | The PostgreSQL schema that holds the entry's tables. The default is `public`. |
| `sql[].java.package` | in an entry's `java` block | The Java package of this entry. Without the block, the entry uses `java.package`. |
| `sql[].java.overrides` | no | [Type overrides](#override-fields) for this entry alone. |
| `java.package` | yes | The Java package of every entry that does not set its own. |
| `java.out` | yes | The directory for the generated code. sqlcj creates the package directories in it. |
| `java.overrides` | no | [Type overrides](#override-fields) for all entries. |

A field that is not in this table is an error, and so is a blank string, such as
`namespace: ""`. An optional field without a value, such as `namespace:` or
`overrides:`, is the same as no field.

## Where sqlcj looks for the file

sqlcj reads `sqlcj.yaml` or `sqlcj.yml`:

- the command line looks in the current directory
- the Maven plugin looks in the directory of the module's `pom.xml`
- the Gradle plugin looks in the project directory

It is an error if both files exist, or neither. To use another file, see
[Commands](commands.md).

A relative path in the file starts at the directory of the file, not at the
directory you run sqlcj from. This is true for `schema`, `queries`, and `out`.

## Packages

sqlcj generates into three subpackages of an entry's package: `repositories`,
`rows`, and `enums`. [Generated code](generated-code.md#packages-and-files)
shows them.

To give an entry its own package, set `java.package` in the entry:

```yaml
sql:
  - name: User
    schema: sql/schema.sql
    queries: sql/users.sql
    java:
      package: com.example.app.user.db
```

These rules apply:

- The top-level `java.package` stays required, even if every entry sets its own.
- An entry's `java` block needs a `package`, also when it only adds `overrides`.
- Entries with the same package share their row records and enums. Their schemas
  must then define a shared table or enum in the same way.
- Entries with the same package need different names. `User` and `USER` are not
  different enough.
- Entries with different packages share nothing. If both return rows of `users`,
  there are two `UsersRow` records, one in each package, and an enum type gives
  two enums in the same way.
- Two packages must not differ only by upper and lower case.
- A package must not be the `repositories`, `rows`, or `enums` subpackage of
  another entry, or lie inside one.
- Two configuration files must not generate the same package into the same
  `out` directory.

## Override fields

An override makes the generated code use a Java class of yours. Each item of
`overrides` has these fields:

| Field | Required | Meaning |
| --- | --- | --- |
| `type` | `type` or `column` | A PostgreSQL type, or an enum type or a domain from your schema. |
| `column` | `type` or `column` | One `table.column`, or a list of them. |
| `javaType` | yes | Your Java class, with its package. |
| `converter` | yes | The class that converts to and from `javaType`, with its package. |

- Each item has either `type` or `column`, never both.
- `type` is a type without arguments, so write `varchar`, not `varchar(10)`. It
  is not an array: an override of `uuid` also covers `uuid[]`. It is not
  `serial`: write `integer`.
- `column` names a column of a table, not of a view.
- `javaType` and `converter` cannot have type arguments, so a class such as
  `List<String>` needs a class of your own around it. Write a nested class with
  a dot, as in `com.example.app.Ids.UserId`.
- One list must not name the same type or column twice.
- An enum type, a domain, or a column that you override must exist: for a
  top-level override in the schema of at least one entry, and for an entry's
  override in its own schema. A built-in type needs no column that uses it.

[Type overrides](postgresql-types.md#type-overrides) shows how to write the two
classes and lists where an override applies.
