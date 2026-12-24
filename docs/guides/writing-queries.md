# Writing queries

After this page, you can write queries that read users and their orders, and
call them from Java.

The guides use two tables:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/migrations/V1__create_users_and_orders.sql -->
```sql
CREATE TABLE users
(
    id         BIGSERIAL PRIMARY KEY,
    name       TEXT        NOT NULL,
    email      TEXT        NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE orders
(
    id      BIGSERIAL PRIMARY KEY,
    user_id BIGINT         NOT NULL REFERENCES users (id),
    total   NUMERIC(10, 2) NOT NULL
);
```

They have one query file for each table, `sql/users.sql` and `sql/orders.sql`,
and so one repository for each. The [quickstart](../quickstart.md) shows how to
set up a project.

## Read one row

Start each query with a name and an annotation:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: GetUser :one
SELECT *
FROM users
WHERE id = :id;

-- name: FindUserByEmail :optional
SELECT *
FROM users
WHERE email = :email;
```

Each query is a method of `UserRepository`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
UsersRow user = userRepository.getUser(1L);
Optional<UsersRow> found = userRepository.findUserByEmail("ada@example.com");
```

- Use `:one` if the row must exist. Without it, the method throws a
  `QueryCardinalityException`.
- Use `:optional` if the row can be missing.
- Both throw that exception if they find more than one row.

`:id` and `:email` become the parameters of the method. sqlcj takes their types
from the columns you compare them with, so `getUser` takes a `Long`.

## Read many rows

Use `:many` to get a `List`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: ListUsers :many
SELECT *
FROM users
ORDER BY name;

-- name: ListEmails :many
SELECT email
FROM users
ORDER BY email;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<UsersRow> users = userRepository.listUsers();
List<String> emails = userRepository.listEmails();
```

A query for all columns of a table returns the row record of the table. A query
for one column that is never null returns the values themselves.

## Return your own columns

For any other result, sqlcj writes a record for the query:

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
`(total * 2)::numeric AS doubled`.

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
without orders, `o` is `null`. A user with two orders is two elements of the
list, because the database returns two rows.

## When sqlcj rejects a query

If you write `WHERE emial = :email`, the build stops and writes no code:

```text
sqlcj: /app/sql/users.sql:11: Invalid query 'FindUserByEmail': Column not found in sources users: emial. Did you mean 'email'?
```

sqlcj checks the tables, aliases, and columns in every clause. It does not check
function names, the types in an expression, or the rules of `GROUP BY`
([details](../reference/supported-sql.md#which-names-sqlcj-checks)). To let
PostgreSQL check the rest, run
[`verify`](checking-in-ci.md#check-the-queries-against-postgresql), or run each
query once in a [test](testing.md).

If sqlcj does not support a query, you can still run it as
[your own SQL](../reference/runtime.md#your-own-sql).

## Next steps

- [Filters, sorting, and pagination](filters-sorting-pagination.md)
- [Inserts, updates, and batches](inserts-updates-batches.md)
- [Queries](../reference/queries.md): all rules for headers and parameters.
- [Supported SQL](../reference/supported-sql.md): what works, and what does not.
