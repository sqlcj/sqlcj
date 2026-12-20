-- One query per row and form of the function catalogue, each written without a
-- cast, so PostgreSQL 16 states the type and the nullness sqlcj analyzed, and
-- one query per argument position that types an uncast placeholder, so
-- PostgreSQL 16 infers the type sqlcj analyzed for the bare marker it binds
-- there.

-- name: SelectNow :one
SELECT now() AS read_at;

-- name: SelectGeneratedId :one
SELECT gen_random_uuid() AS generated_id;

-- name: NextEventNumber :one
SELECT nextval('event_number_seq') AS next_number;

-- name: TryLockEvent :one
SELECT pg_try_advisory_xact_lock($1::bigint) AS locked;

-- name: TryLockEventPair :one
SELECT pg_try_advisory_xact_lock($1::integer, $2::integer) AS locked;

-- name: TryLockEventKey :one
SELECT pg_try_advisory_xact_lock($1) AS locked;

-- name: TryLockEventKeyPair :one
SELECT pg_try_advisory_xact_lock($1, $2) AS locked;

-- name: NumberEvents :many
SELECT row_number() OVER (ORDER BY id) AS rn FROM events;

-- name: RankEvents :many
SELECT rank() OVER (ORDER BY visits) AS ranked,
       dense_rank() OVER (ORDER BY visits) AS densely_ranked
FROM events
ORDER BY id;

-- name: ListEventNames :many
SELECT lower(label)             AS lowered,
       upper(label)             AS uppered,
       lower(nickname)          AS lowered_nickname,
       trim(label)              AS trimmed,
       trim(BOTH ' ' FROM code) AS trimmed_code
FROM events
ORDER BY id;

-- name: FindEventByLabel :many
SELECT id
FROM events
WHERE lower(label) = lower($1)
ORDER BY id;

-- name: TrimEventLabels :many
SELECT trim(BOTH FROM label) AS trimmed,
       trim(BOTH FROM $1)    AS trimmed_input
FROM events
ORDER BY id;

-- name: ListEventSpans :many
SELECT id,
       date_trunc($1, span) AS truncated_span
FROM events
ORDER BY id;

-- name: ListEventOffsets :many
SELECT id,
       lag(score, $1) OVER (ORDER BY id) AS previous_score
FROM events
ORDER BY id;

-- name: ListEventDays :many
SELECT date_trunc('day', at_local)         AS local_day,
       date_trunc('day', at_zoned)         AS zoned_day,
       date_trunc('day', at_day)           AS calendar_day,
       date_trunc('hour', span)            AS truncated_span,
       date_trunc('day', at_local, 'UTC')  AS zoned_local_day
FROM events
ORDER BY id;

-- name: ListEventTotals :many
SELECT coalesce(score, 0)      AS score_or_zero,
       coalesce(score, total)  AS score_or_total,
       greatest(score, visits) AS highest,
       least(score, visits)    AS lowest
FROM events
ORDER BY id;

-- name: ListEventTrends :many
SELECT lag(score) OVER (ORDER BY id)       AS previous_score,
       lead(score) OVER (ORDER BY id)      AS next_score,
       lag(score, 1, 0) OVER (ORDER BY id) AS previous_or_zero,
       first_value(score) OVER (PARTITION BY id ORDER BY id) AS first_score,
       last_value(score) OVER (ORDER BY id) AS last_score
FROM events
ORDER BY id;

-- name: ListEventTexts :many
SELECT length(label)                   AS label_length,
       md5(label)                      AS label_hash,
       length(avatar)                  AS avatar_length,
       md5(avatar)                     AS avatar_hash,
       split_part(label, 'l', 1)       AS first_part,
       regexp_replace(label, 'a', 'o') AS replaced,
       concat(label, '-', score)       AS joined
FROM events
ORDER BY id;

-- name: ListEventNumbers :many
SELECT abs(score)       AS absolute_score,
       abs(amount)      AS absolute_amount,
       abs(weight)      AS absolute_weight,
       round(amount)    AS rounded_amount,
       round(amount, 1) AS rounded_tenth,
       round(visits)    AS rounded_visits,
       round(weight)    AS rounded_weight
FROM events
ORDER BY id;

-- name: ListEventFormats :many
SELECT to_char(amount, 'FM999999.00') AS amount_text,
       to_char(at_day, 'YYYY-MM-DD')  AS day_text,
       extract(YEAR FROM at_day)      AS day_year,
       extract(EPOCH FROM at_zoned)   AS zoned_epoch
FROM events
ORDER BY id;

-- name: SelectToday :one
SELECT current_date AS today;

-- name: ListEventDocuments :many
SELECT to_jsonb(label)                    AS label_json,
       to_jsonb(e)                        AS row_json,
       jsonb_build_object('label', label) AS label_object
FROM events e
ORDER BY id;

-- name: CollectEventLabels :one
SELECT jsonb_agg(label) AS collected_labels
FROM events;

-- name: CollectNoEventLabels :one
SELECT jsonb_agg(label) AS collected_labels
FROM events
WHERE id < 0;

-- name: ListEventArrays :many
SELECT array_length(labels, 1) AS label_count,
       cardinality(labels)     AS label_size
FROM events
ORDER BY id;

-- name: ListEventAlternatives :many
SELECT nullif(label, label)     AS blanked_label,
       nullif(nickname, 'Ally') AS other_nickname,
       nullif(code, 'AA  ')     AS other_code,
       nullif(visits, 0)        AS nonzero_visits
FROM events
ORDER BY id;
