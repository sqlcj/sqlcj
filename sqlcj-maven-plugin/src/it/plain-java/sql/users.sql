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

-- name: FindUsersByName :many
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

-- name: ListUsersByNames :many
SELECT *
FROM users
WHERE (:names IS NULL OR name = ANY(:names))
ORDER BY id;

-- name: ListUsersSorted :many
SELECT *
FROM users
ORDER BY CASE WHEN :sort::text = 'name' THEN name END,
         CASE WHEN :sort = 'age' THEN age END,
         id;

-- name: ListUsersByPage :many
SELECT *
FROM users
ORDER BY id
LIMIT :page.size
OFFSET :page.offset;

-- name: SearchUsers :many
SELECT *
FROM users
WHERE (:name IS NULL OR name = :name)
  AND (:email IS NULL OR email = :email)
  AND (:age IS NULL OR age = :age)
ORDER BY id
LIMIT :page.size
OFFSET :page.offset;

-- name: ListMatchingUsers :many
SELECT *
FROM users
WHERE (:filter.name IS NULL OR name = :filter.name)
  AND (:filter.email IS NULL OR email = :filter.email)
  AND (:filter.age IS NULL OR age = :filter.age)
ORDER BY id
LIMIT :page.size
OFFSET :page.offset;

-- name: CountMatchingUsers :one
SELECT count(*) AS total
FROM users
WHERE (:filter.name IS NULL OR name = :filter.name)
  AND (:filter.email IS NULL OR email = :filter.email)
  AND (:filter.age IS NULL OR age = :filter.age);

-- name: DeleteUser :exec
DELETE FROM users
WHERE id = :id;

-- name: InsertUsers :batchexec
INSERT INTO users (name, email)
VALUES (:name, :email);

-- name: ImportUsers :exec
INSERT INTO users (name, email)
SELECT *
FROM unnest(:names::text[], :emails::text[]) AS t(name, email);
