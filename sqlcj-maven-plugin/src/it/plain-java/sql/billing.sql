-- name: CreateDetailedOrder :one
INSERT INTO orders (user_id, total, status, tags, details)
VALUES ($1, $2, $3, $4, $5)
RETURNING *;

-- name: ImportOrders :many
INSERT INTO orders (user_id, total)
SELECT *
FROM unnest(:userIds::bigint[], :totals::numeric[]) AS t(user_id, total)
RETURNING id;
