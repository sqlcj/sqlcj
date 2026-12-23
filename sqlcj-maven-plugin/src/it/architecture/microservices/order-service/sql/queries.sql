-- name: CreateOrder :one
INSERT INTO orders (user_id, total)
VALUES (:userId, :total)
RETURNING *;
