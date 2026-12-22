-- One query per shape an unnest source is written in: a cast placeholder and a
-- column argument, one array and several, an alias alone and an alias with a
-- full or a partial column list, the implicit and the explicit LATERAL forms, a
-- CROSS JOIN LATERAL and a LEFT JOIN LATERAL that null-extends the source, and
-- the WITH-body and subquery positions, a wildcard over a delimited column list
-- that keeps its upper-case letters, and the INSERT ... SELECT, UPDATE ...
-- FROM and DELETE ... USING positions of a write. So PostgreSQL 16 states the
-- type and the nullness sqlcj analyzed for every element column, each nullable
-- column reads null from a NULL element or from a null-extended row, and each
-- write reads the rows its arrays expand.
--
-- The generate_series queries write each type a series has, a literal bound and
-- a literal step included, and the JSON array queries write both functions over
-- a cast placeholder, a column, and the element of a document. A LEFT JOIN
-- LATERAL null-extends each, and an INSERT ... SELECT writes one row per number.
--
-- The last query is the bulk insert: one statement that writes one row per
-- position of two parallel arrays, each bound from a named cast placeholder.

-- name: ListGivenTags :many
SELECT t.tag
FROM unnest($1::text[]) AS t(tag)
ORDER BY t.tag;

-- name: ListAliasedTags :many
SELECT t.t
FROM unnest($1::text[]) AS t
ORDER BY t.t;

-- name: ListTagPairs :many
SELECT p.tag,
       p.rank
FROM unnest($1::text[], $2::integer[]) AS p(tag, rank)
ORDER BY p.tag;

-- name: ListPartlyNamedPairs :many
SELECT p.tag,
       p.unnest
FROM unnest($1::text[], $2::integer[]) AS p(tag)
ORDER BY p.tag;

-- name: ListItemTags :many
SELECT i.id,
       t.tag
FROM items i,
     unnest(i.tags) AS t(tag)
ORDER BY i.id, t.tag;

-- name: ListItemRanks :many
SELECT i.id,
       r.rank
FROM items i,
     LATERAL unnest(i.ranks) AS r(rank)
ORDER BY i.id, r.rank;

-- name: ListItemStates :many
SELECT s.state
FROM items i
         CROSS JOIN LATERAL unnest(i.states) AS s(state)
ORDER BY s.state;

-- name: ListItemCodes :many
SELECT c.code
FROM items i,
     unnest(i.codes) AS c(code)
ORDER BY c.code;

-- name: ListItemPads :many
SELECT p.pad
FROM items i,
     unnest(i.pads) AS p(pad)
ORDER BY p.pad;

-- name: ListOptionalLabels :many
SELECT i.id,
       l.label
FROM items i
         LEFT JOIN LATERAL unnest(i.labels) AS l(label) ON TRUE
ORDER BY i.id, l.label;

-- name: ListWantedLabels :many
WITH wanted AS (SELECT w.tag FROM unnest($1::text[]) AS w(tag))
SELECT i.label
FROM items i
         JOIN wanted ON wanted.tag = ANY (i.tags)
ORDER BY i.label;

-- name: ListSubqueryTags :many
SELECT d.tag
FROM (SELECT t.tag FROM unnest($1::text[]) AS t(tag)) d
ORDER BY d.tag;

-- name: ListQuotedPairs :many
SELECT *
FROM unnest($1::text[], $2::integer[]) AS q("Tag", "Rank")
ORDER BY q."Tag";

-- name: ListIntegerSeries :many
SELECT s.n
FROM generate_series($1::integer, $2::integer) AS s(n)
ORDER BY s.n;

-- name: ListBigintSeries :many
SELECT s.s
FROM generate_series(1, 5, 2::bigint) AS s
ORDER BY s.s;

-- name: ListNumericSeries :many
SELECT s.amount
FROM generate_series(1, 2, 0.5) AS s(amount)
ORDER BY s.amount;

-- name: ListTimestampSeries :many
SELECT d.day
FROM schedules s,
     generate_series(s.opens, s.closes, '1 day') AS d(day)
ORDER BY d.day;

-- name: ListZonedSeries :many
SELECT d.day
FROM generate_series('2026-01-01 00:00+00', $1::timestamptz, INTERVAL '1 day') AS d(day)
ORDER BY d.day;

-- name: ListOptionalSlots :many
SELECT s.id,
       n.slot
FROM schedules s
         LEFT JOIN LATERAL generate_series(s.first_slot, s.last_slot) AS n(slot) ON TRUE
ORDER BY s.id, n.slot;

-- name: ListScheduleEntries :many
SELECT e.value
FROM schedules s,
     jsonb_array_elements(s.entries -> 'items') AS e
ORDER BY e.value;

-- name: ListOptionalNotes :many
SELECT s.id,
       n.note
FROM schedules s
         LEFT JOIN LATERAL jsonb_array_elements(s.notes) AS n(note) ON TRUE
ORDER BY s.id, n.note;

-- name: ListGivenWords :many
SELECT *
FROM jsonb_array_elements_text($1::jsonb) AS w
ORDER BY w.value;

-- name: CopyItems :exec
INSERT INTO items (id, label, tags)
SELECT t.id,
       i.label,
       i.tags
FROM unnest($1::bigint[]) AS t(id),
     items i
WHERE i.id = 2;

-- name: RenameItems :exec
UPDATE items
SET label = 'Gamma'
FROM unnest($1::bigint[]) AS t(id)
WHERE items.id = t.id;

-- name: DeleteItems :exec
DELETE
FROM items
USING unnest($1::bigint[]) AS t(id)
WHERE items.id = t.id;

-- name: CopySchedules :exec
INSERT INTO schedules (id, first_slot, opens, entries)
SELECT n.id,
       s.first_slot,
       s.opens,
       s.entries
FROM generate_series($1::bigint, $2::bigint) AS n(id),
     schedules s
WHERE s.id = 2;

-- name: InsertProjects :exec
INSERT INTO projects (account_id, title)
SELECT *
FROM unnest(:accountIds::uuid[], :titles::text[]) AS t(account_id, title);
