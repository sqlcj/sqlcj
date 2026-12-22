-- The source the function-source queries read: one array column per element
-- type an unnest source expands — text, integer, a declared enum, a varchar(n),
-- and a blank-padded char(n) — beside the identity and label of the row they
-- belong to.
--
-- One row holds a full array of every type, each but its labels ending in a
-- NULL element, and the other holds NULL for every nullable array, so an
-- unnest of it reads no row at all and a join that null-extends it reads null
-- instead.

CREATE TYPE item_status AS ENUM ('happy', 'sad');

CREATE TABLE items
(
    id     bigint       NOT NULL PRIMARY KEY,
    label  text         NOT NULL,
    tags   text[]       NOT NULL,
    labels text[],
    ranks  integer[],
    states item_status[],
    codes  varchar(8)[],
    pads   char(4)[]
);
