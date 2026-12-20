-- The source the select-list expression queries read: one NOT NULL and one
-- nullable column of every type a typed boolean expression is written over.

CREATE TABLE items
(
    id       bigint  NOT NULL PRIMARY KEY,
    label    text    NOT NULL,
    note     text,
    score    integer NOT NULL,
    rating   integer,
    active   boolean NOT NULL,
    flagged  boolean,
    document jsonb   NOT NULL,
    extra    jsonb,
    tags     text[]  NOT NULL,
    topics   text[]  NOT NULL,
    labels   text[]
);
