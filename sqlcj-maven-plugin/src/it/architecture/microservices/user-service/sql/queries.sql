-- name: FindUserById :optional
SELECT *
FROM users
WHERE id = :id;
