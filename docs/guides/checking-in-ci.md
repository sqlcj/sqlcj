---
description: Let your CI build fail when a query does not fit your PostgreSQL schema, or when committed Java code is out of date.
---

# Checking in CI

After this page, your CI build fails when a query does not fit your schema, or
when committed code is out of date.

Only the check [against PostgreSQL](#check-the-queries-against-postgresql) and
your own [tests](testing.md) need a database. The other commands read files.

## Choose where the generated code lives

| | Generated in each build | Committed to Git |
| --- | --- | --- |
| `java.out` | In the build directory, such as `target/generated-sources/sqlcj` | In your sources, such as `src/main/generated` |
| A change of a query | You see the SQL in the review | You see the SQL and the Java code |
| What CI must do | Build | Compare, then build |

Choose the first if you are not sure. It is what the
[quickstart](../quickstart.md) sets up, and the code cannot be out of date.

## Code generated in each build

Your build already runs sqlcj, so your CI needs no other step:

```bash
mvn verify
```

```bash
gradle build
```

A query that sqlcj rejects stops the build before Java is compiled. The message
names the file and the line.

## Check the queries alone

To check the SQL without a build, for example in a quick first job, use the
check. It writes nothing:

```bash
mvn sqlcj:check
```

```bash
gradle checkSqlcj
```

## Check the queries against PostgreSQL

`verify` needs a database that already has your migrations, so apply them in an
earlier step. It runs no migration and none of your queries, and it changes
nothing. It asks PostgreSQL about each query, and so finds mistakes that the
other commands accept.

Tell sqlcj how to connect. The password belongs in the secrets of your CI, here
in one with the name `DB_PASSWORD`:

```bash
export SQLCJ_DATABASE_URL="jdbc:postgresql://localhost:5432/app"
export SQLCJ_DATABASE_USER="app"
export SQLCJ_DATABASE_PASSWORD="$DB_PASSWORD"
```

Then run the check:

```bash
mvn sqlcj:verify
```

```bash
gradle verifySqlcj
```

> [!NOTE]
> `mvn verify` and `gradle build` do not include this check.

If you write `WHERE name = 5` in `FindUserByEmail`, sqlcj still generates the
code, but `verify` fails:

```text
sqlcj: /app/sql/users.sql:11: Invalid query 'FindUserByEmail': PostgreSQL rejects it: operator does not exist: text = integer
```

It also fails if a type in your schema files differs from the database. See
[what it compares](../reference/commands.md#checking-against-postgresql).

## Committed code

Compare the committed code with what sqlcj would generate now:

```bash
mvn sqlcj:diff
mvn verify
```

```bash
gradle diffSqlcj
gradle build
```

> [!WARNING]
> Compare before the build, because the build generates the code again.

If someone changed a query and did not commit the new code, the first command
fails and lists the files:

```text
changed /app/src/main/generated/com/example/app/db/repositories/UserRepository.java
```

To fix it, run `mvn sqlcj:generate` or `gradle generateSqlcj`, and commit the
result. Commit `sqlcj-manifest.txt` too, because `diff` compares it as well.

## Without a build plugin

The command line does the same:

```bash
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar check
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar diff
java -jar sqlcj-compiler-0.1.0-SNAPSHOT.jar verify
```

All three exit with `1` for an error. `diff` exits with `3` if the code is out of
date, so a script can tell the two apart.

## Next steps

- [Commands and build plugins](../reference/commands.md): every command,
  setting, and exit code.
- [What a new run changes](../reference/generated-code.md#what-a-new-run-changes):
  which files sqlcj deletes.
