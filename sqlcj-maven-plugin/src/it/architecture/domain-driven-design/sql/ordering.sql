-- name: FindCustomer :optional
SELECT *
FROM users
WHERE id = :id;
