-- name: CreateOrder :one
INSERT INTO orders (user_id, total)
VALUES (:userId, :total)
RETURNING *;

-- name: GetOrder :one
SELECT *
FROM orders
WHERE id = :id;

-- name: ListOrdersByStatus :many
SELECT *
FROM orders
WHERE (:statuses IS NULL OR status = ANY(:statuses))
ORDER BY id;

-- name: ListOrdersSorted :many
SELECT *
FROM orders
ORDER BY CASE WHEN :sort::text = 'total' THEN total END,
         CASE WHEN :sort = 'status' THEN status END,
         id;

-- name: ListOrders :many
SELECT *
FROM orders
ORDER BY id
LIMIT :page.size OFFSET :page.offset;

-- name: SearchOrders :many
SELECT *
FROM orders
WHERE user_id = :userId
  AND (:statuses IS NULL OR status = ANY(:statuses))
  AND (:minTotal IS NULL OR total >= :minTotal)
ORDER BY CASE WHEN :sort::text = 'total' THEN total END, id
LIMIT :page.size OFFSET :page.offset;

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

-- name: SetOrderStatus :exec
UPDATE orders
SET status = :status, updated_at = now()
WHERE id = :id;

-- name: DeleteOrder :exec
DELETE FROM orders
WHERE id = :id;

-- name: InsertOrders :batchexec
INSERT INTO orders (user_id, total)
VALUES (:userId, :total);

-- name: ImportOrders :exec
INSERT INTO orders (user_id, total)
SELECT *
FROM unnest(:userIds::bigint[], :totals::numeric[]) AS t(user_id, total);
