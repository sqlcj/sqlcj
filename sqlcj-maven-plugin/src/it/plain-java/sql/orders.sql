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

-- name: SetOrderStatus :exec
UPDATE orders
SET status = :status, updated_at = now()
WHERE id = :id;

-- name: DeleteOrder :exec
DELETE FROM orders
WHERE id = :id;
