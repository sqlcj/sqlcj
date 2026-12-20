-- The source the select-list expression queries read: one NOT NULL and one
-- nullable column of every type a typed boolean expression is written over,
-- beside the remaining types of PostgreSQL's text category, which a typed
-- concatenation and a typed CASE are written over, and the nullable integer
-- array a typed unnest and an array-compared placeholder read.

CREATE EXTENSION IF NOT EXISTS citext;

CREATE TABLE items
(
    id       bigint      NOT NULL PRIMARY KEY,
    label    text        NOT NULL,
    note     text,
    name     varchar(32) NOT NULL,
    code     varchar(32),
    pad      char(4)     NOT NULL,
    handle   citext      NOT NULL,
    nickname citext,
    score    integer     NOT NULL,
    rating   integer,
    active   boolean     NOT NULL,
    flagged  boolean,
    document jsonb       NOT NULL,
    extra    jsonb,
    tags     text[]      NOT NULL,
    topics   text[]      NOT NULL,
    labels   text[],
    ranks    integer[]
);
