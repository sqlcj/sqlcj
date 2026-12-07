-- name: GetAuthor :one
SELECT id, name, nickname
FROM authors
WHERE id = $1;
