---
description: Write one PostgreSQL query with optional filters, sorting, pages, and a total count, without building SQL at run time.
---

# Dynamic queries

After this page, you can write one query for a search page whose filters are
optional, with sorting, pages, and a total count.

> [!NOTE]
> sqlcj never builds SQL at run time. The query stays the same, and a `null`
> argument turns a filter off.

The examples use the tables of [Reading rows](reading-rows.md). `orders` also
has a `status` column, of this type:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/migrations/V3__add_order_status_tags_and_details.sql -->
```sql
CREATE TYPE order_status AS ENUM ('open', 'paid', 'shipped');
```

## Make a filter optional

Test the parameter with `IS NULL` first:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/users.sql -->
```sql
-- name: SearchUsers :many
SELECT *
FROM users
WHERE (:name::text IS NULL OR name ILIKE '%' || :name || '%')
ORDER BY id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<UsersRow> matching = userRepository.searchUsers("love");
List<UsersRow> all = userRepository.searchUsers(null);
```

- The `IS NULL` makes the parameter `@Nullable`. A parameter that you only
  compare with `=`, as in `email = :email`, rejects `null`.
- `:name` needs one cast here, because it is part of a longer pattern. A
  parameter that you compare with a column needs none.

## Filter by a list

Compare the column with `= ANY`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: ListOrdersByStatus :many
SELECT *
FROM orders
WHERE (:statuses IS NULL OR status = ANY(:statuses))
ORDER BY id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<OrdersRow> unshipped = orderRepository.listOrdersByStatus(
    List.of(OrderStatus.OPEN, OrderStatus.PAID));
```

A `null` list returns all orders. An empty list returns none.

## Let the caller sort

Read a sort key with `CASE`, one for each column:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: ListOrdersSorted :many
SELECT *
FROM orders
ORDER BY CASE WHEN :sort::text = 'total' THEN total END,
         CASE WHEN :sort = 'status' THEN status END,
         id;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<OrdersRow> cheapestFirst = orderRepository.listOrdersSorted("total");
```

- The key is a value, not a part of the SQL, so a user cannot inject SQL with
  it. An unknown key sorts by `id`.
- The last column, `id`, gives orders with equal totals a fixed order.
- For the other direction, add a key and a line such as
  `CASE WHEN :sort = 'total_desc' THEN total END DESC`.
- `:sort` does not accept `null`.

## Return one page

Use `LIMIT` and `OFFSET`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: ListOrders :many
SELECT *
FROM orders
ORDER BY id
LIMIT :page.size OFFSET :page.offset;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<OrdersRow> secondPage = orderRepository.listOrders(new Page(2, 2));
```

`:page.size` and `:page.offset` are a
[parameter group](../reference/queries.md#parameter-groups). They become the
record `Page` of the repository, which all its queries with a page share.

## Put it together

One query holds the filters, the sort key, and the page. The user is required:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: SearchOrders :many
SELECT *
FROM orders
WHERE user_id = :userId
  AND (:statuses IS NULL OR status = ANY(:statuses))
  AND (:minTotal IS NULL OR total >= :minTotal)
ORDER BY CASE WHEN :sort::text = 'total' THEN total END, id
LIMIT :page.size OFFSET :page.offset;
```

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
List<OrdersRow> orders = orderRepository.searchOrders(
    userId, statuses, minTotal, "total", new Page(20, 0));
```

## Share the filters with a count

A second query counts all matches. Give it the same `WHERE`, without the order
and the page. Write the filters as a group, such as `:filter.statuses`, and both
methods take the same record, `Filter`:

<!-- example: sqlcj-maven-plugin/src/it/plain-java/sql/orders.sql -->
```sql
-- name: ListMatchingOrders :many
SELECT *
FROM orders
WHERE (:filter.statuses IS NULL OR status = ANY(:filter.statuses))
  AND (:filter.minTotal IS NULL OR total >= :filter.minTotal)
ORDER BY id
LIMIT :page.size OFFSET :page.offset;

-- name: CountMatchingOrders :one
SELECT count(*) AS total
FROM orders
WHERE (:filter.statuses IS NULL OR status = ANY(:filter.statuses))
  AND (:filter.minTotal IS NULL OR total >= :filter.minTotal);
```

> [!WARNING]
> If you change one `WHERE`, change the other. sqlcj does not compare them.

<!-- example: sqlcj-maven-plugin/src/it/plain-java/src/test/java/com/example/app/QueriesTest.java -->
```java
Filter filter = new Filter(statuses, minTotal);
List<OrdersRow> orders = orderRepository.listMatchingOrders(filter, new Page(20, 0));
long total = orderRepository.countMatchingOrders(filter);
```

> [!TIP]
> PostgreSQL can use one plan for all combinations of filters. If a search is
> slow, see
> [the plan of a query](../reference/generated-code.md#the-plan-of-a-query).

## Next steps

- [Writing many rows](writing-many-rows.md)
- [Parameter nullness](../reference/queries.md#parameter-nullness): when a
  parameter accepts `null`.
