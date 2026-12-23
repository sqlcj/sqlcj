-- name: CreateUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;

-- name: ListUsers :many
SELECT *
FROM users
ORDER BY id;

-- name: CountUsers :one
SELECT count(*) AS total
FROM users;
