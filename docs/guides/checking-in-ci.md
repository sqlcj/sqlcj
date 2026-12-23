# Checking in CI

After this page, your CI build fails when a query does not fit your schema, or
when committed code is out of date.

sqlcj reads files and does not connect to a database, so none of these commands
needs PostgreSQL. Only your own [tests](testing.md) do.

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

## Committed code

Compare the committed code with what sqlcj would generate now. Do this before
the build, because the build generates the code again:

```bash
mvn sqlcj:diff
mvn verify
```

```bash
gradle diffSqlcj
gradle build
```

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
```

Both exit with `1` for an error. `diff` exits with `3` if the code is out of
date, so a script can tell the two apart.

## Next steps

- [Commands and build plugins](../reference/commands.md): every command,
  setting, and exit code.
- [What a new run changes](../reference/generated-code.md#what-a-new-run-changes):
  which files sqlcj deletes.
