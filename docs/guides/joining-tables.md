---
description: Read a join of PostgreSQL tables as Java records, or return only the columns and counts that you need.
---

# Joining tables

After this page, you can read users together with their orders, and return only
the columns you need.

The examples use the tables of [Reading rows](reading-rows.md).

## Read a join

Select `u.*` and `o.*` to get the rows of both tables:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: ListUsersWithOrders :many
SELECT u.*, o.*
FROM users u
         LEFT JOIN orders o ON o.user_id = u.id
ORDER BY u.id, o.id;
```

The result has two components, a `UsersRow u` and an `OrdersRow o`. For a user
without orders, `o` is `null`.

> [!NOTE]
> A user with two orders is two elements of the list, because the database
> returns two rows.

## Return your own columns

Select the columns you need, such as a name and a count. sqlcj writes a record for
the query:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: CountOrdersByUser :many
SELECT u.name, count(o.id) AS orders
FROM users u
         LEFT JOIN orders o ON o.user_id = u.id
GROUP BY u.id
ORDER BY u.id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
for (CountOrdersByUserResult result : userRepository.countOrdersByUser()) {
    System.out.println(result.name() + ": " + result.orders());
}
```

The alias `orders` names the component. sqlcj knows the types of columns, of
`count`, and of [many other functions](../reference/supported-sql.md#functions).
For another expression, write the type as a cast, as in
`string_agg(email, ', ')::text AS emails`.

## Next steps

- [Dynamic queries](dynamic-queries.md): optional filters, sorting, and pages.
- [Sources](../reference/supported-sql.md#sources): which joins sqlcj supports.
