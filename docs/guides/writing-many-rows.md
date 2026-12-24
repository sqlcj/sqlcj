---
description: Write a whole list of rows to PostgreSQL with one Java call, as a JDBC batch or as one INSERT statement.
---

# Writing many rows

After this page, you can write a whole list with one call, and choose between
the two ways to do it.

The examples use the tables of [Reading rows](reading-rows.md).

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
