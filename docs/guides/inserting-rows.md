---
description: Insert a row into PostgreSQL from Java and get it back with its ID, or update the row if it already exists.
---

# Inserting rows

After this page, you can store a new user and get it back, or update the user
who already exists.

The examples use the tables of [Reading rows](reading-rows.md).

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

The row has the `id` and the `created_at` that the database filled in.

> [!TIP]
> If a query has many parameters of the same type, the option
> [`params`](../reference/queries.md#one-record-for-all-parameters) turns them
> into one record with a builder.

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

## Find out which value already exists

A value that must be unique but already exists gives a
`UniqueViolationException`. To learn which constraint failed, give the executor
a function that reads the name from the PostgreSQL driver:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
JdbcQueryExecutor executor = new JdbcQueryExecutor(
    dataSource,
    e -> e instanceof PSQLException p && p.getServerErrorMessage() != null
        ? p.getServerErrorMessage().getConstraint()
        : null
);
```

Then ask the exception for the name:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
try {
    userRepository.createUser("Alan", "alan@example.com");
} catch (UniqueViolationException e) {
    if (!"users_email_key".equals(e.constraintName())) {
        throw e;
    }
    emailTaken = true;
}
```

If you do not name a constraint, PostgreSQL does: `users_email_key` is the
`UNIQUE` on `users.email`. In a Spring Boot application, see
[Catch an exception](spring-boot.md#catch-an-exception) instead.

## Next steps

- [Updating and deleting rows](updating-and-deleting-rows.md)
- [Writing many rows](writing-many-rows.md): insert a list with one call.
- [Constraint names](../reference/runtime.md#constraint-names) in the reference:
  when a constraint has no name.
