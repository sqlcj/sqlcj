-- name: FindUserByEmail :optional
SELECT *
FROM users
WHERE email = :email;
