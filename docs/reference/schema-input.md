---
description: See which SQL files sqlcj can read as your PostgreSQL schema, such as Flyway migrations or a pg_dump file.
---

# Schema input

Use this page to look up which SQL files sqlcj can read as your schema.

sqlcj reads your tables from SQL files. It generates the code without connecting
to a database, and it never runs a migration.

```yaml
sql:
  - name: User
    schema: sql/migrations
    queries: sql/users.sql
```

> [!WARNING]
> Keep the files and the database the same, for example by reading the files that
> your migration tool applies.

## Files and their order

`schema` is a file, a directory, or a list of both:

```yaml
    schema:
      - sql/baseline.sql
      - sql/migrations
```

sqlcj reads the list from top to bottom and applies all statements to one model,
so a later file can change a table of an earlier one.

In a directory, it reads the files whose names end in `.sql`:

1. first the versioned files, such as `V1__create_users.sql`, by version: `V2`
   comes before `V10`, and `V1_1` or `V1.1` comes between `V1` and `V2`
2. then all other files, by name

- Files in subdirectories are not read. List each directory.
- Undo files, such as `U1__create_users.sql`, are ignored.
- Two files with the same version are an error, and so is a directory without
  `.sql` files.

## Statements sqlcj uses

| Object | Statements |
| --- | --- |
| Tables | `CREATE TABLE`, `CREATE FOREIGN TABLE`, `ALTER TABLE`, `DROP TABLE`, `DROP FOREIGN TABLE` |
| Enum types | `CREATE TYPE ... AS ENUM`, `ALTER TYPE` |
| Domains | `CREATE DOMAIN`, `ALTER DOMAIN ... RENAME TO`, `DROP DOMAIN` |
| Views | `CREATE VIEW`, `CREATE MATERIALIZED VIEW`, and their `DROP` statements |

Every other statement is ignored. Your files can contain `CREATE INDEX`,
`GRANT`, `COMMENT ON`, `INSERT`, `DO`, functions, triggers, and extensions.

An `ALTER TABLE` that does not change columns is ignored too, such as `OWNER TO`
or `ENABLE ROW LEVEL SECURITY`. `SET SCHEMA` removes the table from the model.

## PostgreSQL schemas

One entry reads the tables of one PostgreSQL schema. It is `public`, unless you
set [`namespace`](configuration.md#fields).

- `users` and `public.users` are the same table.
- Tables and types of other schemas are ignored. For a second schema, add a
  second entry.
- `SET search_path` has no effect.

## Migration tools

| Your migrations | What to set as `schema` |
| --- | --- |
| Flyway SQL files | The migration directory |
| Liquibase SQL files | The files in the order of your root changelog, or their directory |
| Liquibase XML, YAML, or JSON | One SQL file that [Liquibase writes](#liquibase-xml-yaml-or-json) |
| MyBatis Migrations | The `scripts` directory |
| Java migrations, another tool, or none | A [`pg_dump` file](#pg_dump) |

- Liquibase SQL files are read as plain SQL. sqlcj applies every changeset and
  no rollback. It does not follow `--include` and `--includeAll`, so list the
  included files yourself.
- In MyBatis files, sqlcj ignores everything after the `-- //@UNDO` line.

### Liquibase XML, YAML, or JSON

sqlcj does not read these formats. Let Liquibase write the SQL. This needs no
database:

```bash
docker run --rm \
  -v "$PWD/src/main/resources/db/changelog":/liquibase/changelog:ro \
  -w /liquibase/changelog \
  -e LIQUIBASE_COMMAND_CHANGELOG_FILE=changelog.xml \
  -e 'LIQUIBASE_COMMAND_URL=offline:postgresql?outputLiquibaseSql=all&changeLogFile=/tmp/databasechangelog.csv' \
  liquibase/liquibase:5.0.4 update-sql > sql/liquibase-schema.sql
```

Run it again when the changelog changes.

### pg_dump

Dump the schema of a database that has all migrations:

```bash
pg_dump --schema-only -U <user> -d <database> > sql/schema.sql
```

You do not need to edit the file. sqlcj uses the tables, partitions, types,
domains, and views in it, and ignores the rest.

## Rejected statements

sqlcj rejects a statement if it cannot tell which columns result:

- `CREATE TABLE ... AS SELECT`, `CREATE TABLE ... OF`, and `INHERITS`. A
  temporary table, as in `CREATE TEMP TABLE ... AS SELECT`, is ignored instead.
- `ALTER FOREIGN TABLE`
- `ALTER TABLE ... SET SCHEMA` for a table with partitions
- `ALTER TYPE ... SET SCHEMA` for an enum type
- a statement that changes or drops a table, column, or enum label that does not
  exist, unless it says `IF EXISTS`
- a statement that adds a table, column, or enum label that already exists,
  unless it says `IF NOT EXISTS`
- a `CREATE TABLE`, `ALTER TABLE`, or a similar statement for a type or domain,
  with a syntax error

A view that sqlcj cannot analyze is not rejected here. Only a query that reads
it is.

## What happens on an error

If the line of an error is known, the message starts with the file and the line:

```text
sqlcj: /app/sql/schema.sql:12: Invalid schema source: Unsupported CREATE TABLE clause: AS SELECT
sqlcj: /app/sql/users.sql:3: Invalid query 'FindUser': Column not found in sources users: mail. Did you mean 'email'?
```

Otherwise, the message names the file later:

```text
sqlcj: Invalid schema source /app/sql/migrations: directory contains no .sql files
```

- A rejected query does not stop the run. sqlcj checks all queries of all
  entries and reports every rejected one.
- A rejected schema stops the run, because the queries need it. You see the
  messages of the entries before it, but not of the entries after it.
- In both cases sqlcj writes no files and [exits with
  `1`](commands.md#exit-codes).
