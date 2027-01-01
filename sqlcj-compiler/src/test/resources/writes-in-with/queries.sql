-- One query per main statement with a write inside its WITH: a write that
-- returns rows and one that returns none, several writes that read the items
-- before them, an upsert, a WITH RECURSIVE list, and a batch. So PostgreSQL
-- states the types sqlcj analyzed and stores the rows each part writes.

-- name: ArchiveInactiveUsers :many
WITH archived AS (
    DELETE FROM users WHERE active = false RETURNING id, name
)
INSERT INTO archived_users (id, name)
SELECT id, name FROM archived
RETURNING id, name;

-- The main statement reads the name from before the UPDATE.
-- name: RenameUser :one
WITH renamed AS (
    UPDATE users SET name = :name WHERE id = :id RETURNING *
)
SELECT r.id, r.name AS new_name, u.name AS old_name, r.bio
FROM renamed r
         JOIN users u ON u.id = r.id;

-- name: SaveUser :one
WITH saved AS (
    INSERT INTO users (name, email) VALUES (:name, :email)
        ON CONFLICT (email) DO UPDATE SET name = EXCLUDED.name
        RETURNING id, name
),
     logged AS (
         INSERT INTO events (user_id, action) SELECT id, 'saved' FROM saved
     )
SELECT id, name FROM saved;

-- name: DeleteUser :exec
WITH logged AS (
    INSERT INTO events (user_id, action)
        VALUES (:id, 'deleted'), (:id, 'logged')
)
DELETE FROM users WHERE id = :id;

-- name: ArchiveAndDeactivate :exec
WITH wanted AS (
    SELECT id FROM users WHERE name = :name
),
     archived (user_id, label) AS (
         DELETE FROM users u USING wanted w WHERE u.id = w.id RETURNING u.id, u.name
     ),
     kept AS (
         INSERT INTO archived_users (id, name)
             SELECT user_id, label FROM archived
             RETURNING id
     ),
     logged AS (
         INSERT INTO events (user_id, action) SELECT id, :action FROM kept
     )
UPDATE users SET active = false WHERE id NOT IN (SELECT user_id FROM archived);

-- name: DeleteFirstUsers :many
WITH RECURSIVE numbers AS (
    SELECT 1::bigint AS n
    UNION ALL
    SELECT n + 1 FROM numbers WHERE n < :last::bigint
),
               gone AS (
                   DELETE FROM users USING numbers WHERE id = n RETURNING name
               )
SELECT name FROM gone ORDER BY name;

-- name: DeactivateUsers :batchexec
WITH changed AS (
    UPDATE users SET active = false WHERE id = :id AND active RETURNING id
)
INSERT INTO events (user_id, action)
SELECT id, :action FROM changed;
