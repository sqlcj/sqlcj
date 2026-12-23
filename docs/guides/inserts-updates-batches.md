# Inserts, updates, and batches

After this page, you can create, change, and delete rows, and write many rows at
once.

## Insert a row and get it back

Add `RETURNING *` and use `:one`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: CreateUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
UsersRow user = userRepository.createUser("Alan Turing", "alan@example.com");
```

The row has the `id` and the `created_at` that the database filled in. If a
query has many parameters of the same type, the option
[`params`](../reference/queries.md#one-record-for-all-parameters) turns them
into one record with a builder.

## Update and delete

Use `:exec` for a write that returns no rows:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: RenameUser :exec
UPDATE users
SET name = :name
WHERE id = :id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: DeleteOrder :exec
DELETE FROM orders
WHERE id = :id;
```

The method returns the number of affected rows. It is `0` if there is no such
row:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
int renamed = userRepository.renameUser("Alan M. Turing", user.id());
```

The parameters have the order in which they first occur in the SQL, so the name
comes before the ID.

## Insert or update

Use `ON CONFLICT` to update the row if it already exists:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: SaveUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
ON CONFLICT (email) DO UPDATE
    SET name = EXCLUDED.name
RETURNING *;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
UsersRow saved = userRepository.saveUser("Alan", "alan@example.com");
```

With `DO NOTHING`, use `:optional`, because an existing row is not returned.

## Write many rows as a batch

Use `:batchexec` to run a write once for each element of a list:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: InsertOrders :batchexec
INSERT INTO orders (user_id, total)
VALUES (:userId, :total);
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
int[] counts = orderRepository.insertOrders(List.of(
    new InsertOrdersParams(1L, new BigDecimal("9.99")),
    new InsertOrdersParams(2L, new BigDecimal("20.00"))));
```

Each element is a record with the parameters of the query. The batch is stored
completely or, if one element fails, not at all.

## Write many rows in one statement

An `INSERT` can read its rows from lists, one list for each column:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: ImportOrders :exec
INSERT INTO orders (user_id, total)
SELECT *
FROM unnest(:userIds::bigint[], :totals::numeric[]) AS t(user_id, total);
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
int count = orderRepository.importOrders(
    List.of(1L, 2L),
    List.of(new BigDecimal("9.99"), new BigDecimal("20.00")));
```

The first elements of the lists are the first row. Each list needs its cast.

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

The lists for `unnest` must have the same length. PostgreSQL fills a shorter one
with `NULL`.

## Next steps

- [Transactions](transactions.md): store several writes together, or none.
- [Batches](../reference/queries.md#batches): the details of both forms.
- [Writes](../reference/supported-sql.md#writes): which statements are
  supported.
