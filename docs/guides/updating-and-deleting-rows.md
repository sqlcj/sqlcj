---
description: Update and delete PostgreSQL rows through generated Java methods that return the number of affected rows.
---

# Updating and deleting rows

After this page, you can change and delete rows, and see how many rows a query
affected.

The examples use the tables of [Reading rows](reading-rows.md).

## Update a row

Use `:exec` for a write that returns no rows:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: RenameUser :exec
UPDATE users
SET name = :name
WHERE id = :id;
```

The method returns the number of affected rows. It is `0` if there is no such
row:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
int renamed = userRepository.renameUser("Alan M. Turing", user.id());
```

> [!NOTE]
> The parameters have the order in which they first occur in the SQL, so the name
> comes before the ID.

## Delete a row

A `DELETE` works the same way:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: DeleteUser :exec
DELETE FROM users
WHERE id = :id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
int deleted = userRepository.deleteUser(user.id());
```

## Next steps

- [Joining tables](joining-tables.md)
- [Writing many rows](writing-many-rows.md): update or delete for each element
  of a list.
- [Transactions](transactions.md): store several writes together, or none.
