-- name: CreateUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;

-- name: FindUserByEmail :optional
SELECT *
FROM users
WHERE email = :email;

-- name: ListUsers :many
SELECT *
FROM users
ORDER BY name;
