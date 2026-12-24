---
description: Write one PostgreSQL query with optional filters, sorting, pages, and a total count, without building SQL at run time.
---

# Dynamic queries

After this page, you can write one query for a search page whose filters are
optional, with sorting, pages, and a total count.

> [!NOTE]
> sqlcj never builds SQL at run time. The query stays the same, and a `null`
> argument turns a filter off.

The examples use the `users` table of [Reading rows](reading-rows.md), with one more
column:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/migrations/V5__add_user_age.sql -->
```sql
ALTER TABLE users ADD COLUMN age INTEGER;
```

## Make a filter optional

Test the parameter with `IS NULL` first:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: FindUsersByName :many
SELECT *
FROM users
WHERE (:name::text IS NULL OR name ILIKE '%' || :name || '%')
ORDER BY id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<UsersRow> matching = userRepository.findUsersByName("love");
List<UsersRow> all = userRepository.findUsersByName(null);
```

- The `IS NULL` makes the parameter `@Nullable`. A parameter that you only
  compare with `=`, as in `email = :email`, rejects `null`.
- `:name` needs one cast here, because it is part of a longer pattern. A
  parameter that you compare with a column needs none.

## Filter by a list

Compare the column with `= ANY`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: ListUsersByNames :many
SELECT *
FROM users
WHERE (:names IS NULL OR name = ANY(:names))
ORDER BY id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<UsersRow> chosen = userRepository.listUsersByNames(
    List.of("Ada Lovelace", "Grace Hopper")
);
```

A `null` list returns all users. An empty list returns none.

## Let the caller sort

Read a sort key with `CASE`, one for each column:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: ListUsersSorted :many
SELECT *
FROM users
ORDER BY CASE WHEN :sort::text = 'name' THEN name END,
         CASE WHEN :sort = 'age' THEN age END,
         id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<UsersRow> youngestFirst = userRepository.listUsersSorted("age");
```

- The key is a value, not a part of the SQL, so a user cannot inject SQL with
  it. An unknown key sorts by `id`.
- The last column, `id`, gives users of the same age a fixed order.
- For the other direction, add a key and a line such as
  `CASE WHEN :sort = 'age_desc' THEN age END DESC NULLS LAST`.
- `:sort` does not accept `null`.

## Return one page

Use `LIMIT` and `OFFSET`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: ListUsersByPage :many
SELECT *
FROM users
ORDER BY id
LIMIT :page.size
OFFSET :page.offset;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<UsersRow> secondPage = userRepository.listUsersByPage(new Page(2, 2));
```

`:page.size` and `:page.offset` are a
[parameter group](../reference/queries.md#parameter-groups). They become the
record `Page` of the repository, which all its queries with a page share.

## Put it together

One query holds the filters and the page:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: SearchUsers :many
SELECT *
FROM users
WHERE (:name IS NULL OR name = :name)
  AND (:email IS NULL OR email = :email)
  AND (:age IS NULL OR age = :age)
ORDER BY id
LIMIT :page.size
OFFSET :page.offset;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<UsersRow> users = userRepository.searchUsers(
    name,
    email,
    age,
    new Page(20, 0)
);
```

## Share the filters with a count

A second query counts all matches. Give it the same `WHERE`, without the order
and the page. Write the filters as a group, such as `:filter.name`, and both
methods take the same record, `Filter`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: ListMatchingUsers :many
SELECT *
FROM users
WHERE (:filter.name IS NULL OR name = :filter.name)
  AND (:filter.email IS NULL OR email = :filter.email)
  AND (:filter.age IS NULL OR age = :filter.age)
ORDER BY id
LIMIT :page.size
OFFSET :page.offset;

-- name: CountMatchingUsers :one
SELECT count(*) AS total
FROM users
WHERE (:filter.name IS NULL OR name = :filter.name)
  AND (:filter.email IS NULL OR email = :filter.email)
  AND (:filter.age IS NULL OR age = :filter.age);
```

> [!WARNING]
> If you change one `WHERE`, change the other. sqlcj does not compare them.

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
Filter filter = new Filter(name, email, age);
List<UsersRow> users = userRepository.listMatchingUsers(
    filter,
    new Page(20, 0)
);
long total = userRepository.countMatchingUsers(filter);
```

> [!TIP]
> PostgreSQL can use one plan for all combinations of filters. If a search is
> slow, see
> [the plan of a query](../reference/generated-code.md#the-plan-of-a-query).

## Next steps

- [Writing many rows](writing-many-rows.md)
- [Parameter nullness](../reference/queries.md#parameter-nullness): when a
  parameter accepts `null`.
