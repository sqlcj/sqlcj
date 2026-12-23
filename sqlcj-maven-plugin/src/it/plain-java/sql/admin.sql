-- name: ListUserPage :many
SELECT *
FROM users
ORDER BY id
LIMIT $1 OFFSET $2;

-- name: ReplaceUserEmail :exec
UPDATE users
SET email = $2
WHERE id = $1;

-- name: CountUsers :one
SELECT count(*) AS total
FROM users;
