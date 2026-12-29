-- One query per group of select-list literals, boolean expressions,
-- concatenations, arithmetic, CASE expressions, scalar subqueries, JSON element
-- accesses, aggregates with OVER,
-- and unnest calls typed without a cast, beside the placeholders an array
-- comparison types, so PostgreSQL 16 states the type and the nullness sqlcj
-- analyzed, with the forms whose nullness depends on their operands written
-- once over NOT NULL operands and once over nullable ones, and the positions
-- that name no result column written without an alias.
--
-- A catalogue call and a whole-item EXISTS are written without an alias too,
-- so PostgreSQL 16 states the column label sqlcj named each of them by, at the
-- top level and through a wildcard of a derived source.

-- name: SelectLiterals :one
SELECT 1                     AS small,
       3000000000            AS big,
       100000000000000000000 AS huge,
       1.5                   AS fraction,
       1e3                   AS exponent,
       -1                    AS negative,
       -2147483648           AS least_integer,
       'x'                   AS text_value,
       true                  AS yes,
       false                 AS no;

-- name: SelectNewerLiterals :one
-- PostgreSQL 15 rejects these two spellings, which PostgreSQL 16 added.
SELECT 0x80000000    AS hexadecimal,
       5_000_000_000 AS separated;

-- name: CheckItems :many
SELECT score > 0                      AS positive,
       score = id                     AS numbered,
       label ~ '^A'                   AS matched,
       label LIKE 'A%'                AS prefixed,
       label ILIKE 'a%'               AS loosely_prefixed,
       score BETWEEN 1 AND 10         AS ranged,
       score IN (1, 3)                AS listed,
       note IS NULL                   AS unnoted,
       note IS NOT NULL               AS noted,
       rating IS DISTINCT FROM score  AS differs,
       rating IS NOT DISTINCT FROM id AS same,
       NOT active                     AS inactive,
       active AND score > 0           AS active_and_positive,
       document ? 'kind'              AS keyed,
       document ?| tags               AS any_keyed,
       document @> '{"kind": "a"}'    AS covers,
       tags <@ topics                 AS contained,
       tags && topics                 AS overlaps
FROM items
ORDER BY id;

-- name: CheckNullableItems :many
SELECT rating > 0        AS positive,
       note LIKE 'A%'    AS prefixed,
       note ~ '^A'       AS matched,
       rating IN (1, 3)  AS listed,
       flagged OR active AS either,
       NOT flagged       AS unflagged,
       extra ? 'kind'    AS keyed,
       document @> extra AS covers,
       tags && labels    AS overlaps
FROM items
ORDER BY id;

-- name: CheckQuantified :many
SELECT score = ANY(ARRAY[1, 3])                   AS any_score,
       rating = ANY(ARRAY[1, 3])                  AS any_rating,
       rating <> ALL(ARRAY[1, 3])                 AS all_rating,
       rating IN (SELECT i.rating FROM items i)   AS listed_rating,
       rating > ALL (SELECT i.score FROM items i) AS highest_rating
FROM items
ORDER BY id;

-- name: CheckExistence :many
SELECT EXISTS (SELECT 1 FROM items i WHERE i.label = items.label) AS present,
       NOT EXISTS (SELECT 1 FROM items i WHERE i.label = $1)      AS absent
FROM items
ORDER BY id;

-- name: CheckAbove :many
SELECT id,
       score > $1 AS above
FROM items
ORDER BY id;

-- name: ListFlags :many
SELECT true AS flag
FROM items
UNION ALL
SELECT false
FROM items;

-- name: ListScored :many
WITH scored (positive) AS (
    SELECT score > 0
    FROM items
)
SELECT positive
FROM scored;

-- name: ListDerived :many
SELECT d.rated
FROM (SELECT id, rating > 0 AS rated FROM items) d
ORDER BY d.id;

-- name: ConcatenateItems :many
SELECT label || name           AS labelled,
       pad || handle           AS padded,
       label || 'x'            AS suffixed,
       label || name || handle AS joined,
       score::text || label    AS scored,
       lower(label) || 'x'     AS cased,
       label || note           AS noted,
       name || code            AS coded,
       handle || nickname      AS nicknamed,
       label || NULL           AS nulled
FROM items
ORDER BY id;

-- name: ClassifyItems :many
SELECT CASE WHEN active THEN 'yes' ELSE 'no' END     AS verdict,
       CASE WHEN active THEN label ELSE name END     AS named,
       CASE WHEN active THEN name ELSE label END     AS texted,
       CASE WHEN active THEN pad ELSE name END       AS padded,
       CASE WHEN active THEN name ELSE pad END       AS blanked,
       CASE WHEN active THEN handle ELSE 'other' END AS handled,
       CASE WHEN active THEN score ELSE 2.5 END      AS weighted,
       CASE score WHEN 1 THEN 'one' ELSE 'other' END AS counted,
       CASE WHEN active THEN label END               AS matched,
       CASE WHEN score = $1 THEN label ELSE note END AS compared
FROM items
ORDER BY id;

-- name: SummariseItems :many
SELECT (SELECT count(*) FROM items i)                                     AS total,
       (SELECT max(i.score) FROM items i)                                 AS highest,
       (SELECT i.label FROM items i WHERE i.id = items.id)                AS own_label,
       (SELECT i.note FROM items i WHERE i.id = items.id)                 AS own_note,
       (SELECT i.pad FROM items i ORDER BY i.id LIMIT 1)                  AS first_pad,
       (SELECT min(i.label) FROM items i UNION SELECT min(j.label) FROM items j) AS any_label,
       (SELECT i.note FROM items i WHERE i.id = $1)                       AS picked_note
FROM items
ORDER BY id;

-- name: ReadDocuments :many
SELECT document -> 'kind'        AS kind,
       document -> 0             AS element,
       document #> '{kind}'      AS kind_path,
       document -> 'kind' -> 'x' AS nested,
       extra -> 'kind'           AS extra_kind
FROM items
ORDER BY id;

-- name: UnnestTags :many
SELECT unnest(tags) AS tag
FROM items;

-- name: UnnestRanks :many
SELECT unnest(ranks) AS ranked
FROM items;

-- name: NameCatalogueCalls :many
SELECT lower(label),
       trim(label),
       trim(LEADING 'A' FROM label),
       trim(TRAILING 'a' FROM label),
       md5(label),
       coalesce(note, label),
       greatest(score, rating),
       least(score, rating),
       nullif(label, 'Beta'),
       extract(YEAR FROM current_date),
       current_date,
       row_number() OVER (ORDER BY id),
       EXISTS (SELECT 1 FROM items i WHERE i.id = items.id)
FROM items
ORDER BY id;

-- name: ListNamedDerived :many
SELECT *
FROM (
    SELECT lower(label),
           EXISTS (SELECT 1 FROM items i WHERE i.label = 'Alpha')
    FROM items
) d
ORDER BY d.lower;

-- name: CalculateItems :many
SELECT score + 1                              AS next,
       score * id                             AS product,
       score / 2                              AS half,
       score % 2                              AS remainder,
       score * 1.5                            AS weighted,
       score + rating                         AS rated,
       (score + rating) * 2                   AS doubled,
       score - coalesce(rating, 0)            AS rest,
       CASE WHEN active THEN score + 1 ELSE 0 END AS chosen,
       current_date - current_date            AS days,
       current_date + score                   AS due,
       now() - now()                          AS elapsed
FROM items
ORDER BY id;

-- name: TotalItems :many
SELECT count(*) OVER (),
       count(rating) OVER ()                  AS rated,
       sum(score) OVER (ORDER BY id)          AS running,
       avg(score) OVER (PARTITION BY active)  AS average,
       min(label) OVER ()                     AS first_label,
       max(rating) OVER (PARTITION BY id)     AS own_rating,
       count(*) OVER () - 1                   AS others,
       score - sum(score) OVER ()             AS difference
FROM items
ORDER BY id;

-- name: SummariseScores :one
SELECT sum(score) - count(*) AS above
FROM items;

-- name: ListTagged :many
SELECT id
FROM items
WHERE $1 = ANY(topics)
ORDER BY id;

-- name: CheckUnranked :many
SELECT id,
       $1 <> ALL(ranks) AS unranked
FROM items
ORDER BY id;
