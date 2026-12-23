-- name: CreateOrder :exec
INSERT INTO orders (user_id, total)
VALUES (:userId, :total);

-- name: CountOrders :one
SELECT count(*) AS total
FROM orders;

-- name: ListUserOrders :many
SELECT *
FROM orders
WHERE user_id = :userId
ORDER BY id;
