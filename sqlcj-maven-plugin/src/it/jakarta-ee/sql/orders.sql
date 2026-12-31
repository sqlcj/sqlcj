-- name: CreateOrder :exec
INSERT INTO orders (user_id, total)
VALUES (:userId, :total);
