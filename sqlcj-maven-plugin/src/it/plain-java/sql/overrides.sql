-- name: CreateAuthor :one
INSERT INTO authors (name)
VALUES (:name)
RETURNING id;

-- name: CreateBook :one
INSERT INTO books (author_id, title, details)
VALUES (:authorId, :title, :details)
RETURNING *;

-- name: ListBooksByAuthors :many
SELECT *
FROM books
WHERE author_id = ANY (:authorIds)
ORDER BY id;
