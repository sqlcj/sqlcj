-- name: InsertNotes :batchexec
INSERT INTO notes (id, body, extra, title, nn_mood, null_mood, moods, span, null_span, spans, related, created_at,
                   edited_at)
VALUES (:id, :body, :extra, :title, :mood, :nullMood, :moods, :span, :nullSpan, :spans, :related, :createdAt,
        :editedAt);

-- name: GetNote :one
SELECT *
FROM notes
WHERE id = :id;

-- name: ListNotes :many
SELECT *
FROM notes
WHERE id = ANY (:ids)
ORDER BY created_at;

-- name: ListTitlesCreatedAt :many
SELECT title
FROM notes
WHERE created_at = ANY (:times)
ORDER BY title;

-- name: UpdateBody :one
UPDATE notes
SET body  = :body,
    extra = :extra
WHERE id = :id
RETURNING id, body, extra;

-- name: ListContaining :many
SELECT id
FROM notes
WHERE body @> :filter.part
  AND (:filter.mood::mood IS NULL OR nn_mood = :filter.mood)
  AND title LIKE :filter.pattern
  AND title ~ :filter.expression
ORDER BY title
LIMIT :filter.maximum;

-- name: GetEmpty :one
SELECT '{}'::jsonb AS empty;

-- name: InsertLink :exec
INSERT INTO links (id, note_id)
VALUES (:id, :noteId);

-- name: ListLinks :many
SELECT l.*, n.*
FROM links l
         LEFT JOIN notes n ON n.id = l.note_id
ORDER BY l.id;
