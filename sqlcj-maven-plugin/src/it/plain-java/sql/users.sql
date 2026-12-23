-- name: CreateUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;

-- name: GetUser :one
SELECT *
FROM users
WHERE id = :id;

-- name: FindUserByEmail :optional
SELECT *
FROM users
WHERE email = :email;

-- name: ListUsers :many
SELECT *
FROM users
ORDER BY name;

-- name: ListEmails :many
SELECT email
FROM users
ORDER BY email;

-- name: CountOrdersByUser :many
SELECT u.name, count(o.id) AS orders
FROM users u
         LEFT JOIN orders o ON o.user_id = u.id
GROUP BY u.id
ORDER BY u.id;

-- name: ListUsersWithOrders :many
SELECT u.*, o.*
FROM users u
         LEFT JOIN orders o ON o.user_id = u.id
ORDER BY u.id, o.id;

-- name: SearchUsers :many
SELECT *
FROM users
WHERE (:name::text IS NULL OR name ILIKE '%' || :name || '%')
ORDER BY id;

-- name: ListUsersByIds :many
SELECT *
FROM users
WHERE id = ANY(:ids)
ORDER BY id;

-- name: RenameUser :exec
UPDATE users
SET name = :name
WHERE id = :id;

-- name: SaveUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
ON CONFLICT (email) DO UPDATE
    SET name = EXCLUDED.name
RETURNING *;
