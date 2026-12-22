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
