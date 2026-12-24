---
description: Write a whole list of rows to PostgreSQL with one Java call, as a JDBC batch or as one INSERT statement.
---

# Writing many rows

After this page, you can write a whole list with one call, and choose between
the two ways to do it.

The examples use the `users` table of [Reading rows](reading-rows.md).

## Write many rows as a batch

Use `:batchexec` to run a write once for each element of a list:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: InsertUsers :batchexec
INSERT INTO users (name, email)
VALUES (:name, :email);
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
int[] counts = userRepository.insertUsers(List.of(
    new InsertUsersParams("Alan Turing", "alan@example.com"),
    new InsertUsersParams("Edsger Dijkstra", "edsger@example.com")
));
```

Each element is a record with the parameters of the query. The batch is stored
completely or, if one element fails, not at all.

## Write many rows in one statement

An `INSERT` can read its rows from lists, one list for each column:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: ImportUsers :exec
INSERT INTO users (name, email)
SELECT *
FROM unnest(:names::text[], :emails::text[]) AS t(name, email);
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
int count = userRepository.importUsers(
    List.of("Barbara Liskov", "Donald Knuth"),
    List.of("barbara@example.com", "donald@example.com")
);
```

The first elements of the lists are the first row. Each list needs its cast.

> [!WARNING]
> The lists for `unnest` must have the same length. PostgreSQL fills a shorter
> one with `NULL`.

## Which one to choose

| You need | Use |
| --- | --- |
| An `UPDATE` or a `DELETE` for each element | `:batchexec` |
| The number of affected rows for each element | `:batchexec` |
| The values of a row together, in one record | `:batchexec` |
| A `null` rejected before the SQL runs | `:batchexec` |
| A column that is an array | `:batchexec` |
| The new rows or their IDs back | `unnest` with `:many` and `RETURNING` |
| One statement for all rows | `unnest` |

## Next steps

- [Transactions](transactions.md): store several writes together, or none.
- [Batches](../reference/queries.md#batches): the details of both forms.
- [Writes](../reference/supported-sql.md#writes): which statements are
  supported.
