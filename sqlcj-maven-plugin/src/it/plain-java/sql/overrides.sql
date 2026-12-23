-- name: CreateUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;

-- name: GetUser :one
SELECT *
FROM users
WHERE id = :id;

-- name: CreateOrder :one
INSERT INTO orders (user_id, total, details)
VALUES (:userId, :total, :details)
RETURNING *;

-- name: ListOrdersByUsers :many
SELECT *
FROM orders
WHERE user_id = ANY(:userIds)
ORDER BY id;
