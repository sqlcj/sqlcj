-- name: CreateUser :one
INSERT INTO users (name, email)
VALUES (:name, :email)
RETURNING *;

-- name: InsertUsers :batchexec
INSERT INTO users (name, email)
VALUES (:name, :email);

-- name: FindUserByEmail :optional
SELECT *
FROM users
WHERE email = :email;

-- name: CountNotes :one
SELECT count(*) AS total
FROM notes;
