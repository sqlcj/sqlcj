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

-- The source the generate_series and JSON array queries read: the bounds of an
-- integer series and of a timestamp one, and one document whose array stands
-- under a key beside one that is an array itself.
--
-- One row holds both bounds and arrays that each end in a JSON null, and the
-- other holds NULL for every nullable column, so a series or an array of it
-- reads no row at all.

CREATE TABLE schedules
(
    id         bigint    NOT NULL PRIMARY KEY,
    first_slot integer   NOT NULL,
    last_slot  integer,
    opens      timestamp NOT NULL,
    closes     timestamp,
    entries    jsonb     NOT NULL,
    notes      jsonb
);

-- The table the bulk insert writes, which no other query reads: a generated
-- identity beside the two columns the parallel arrays fill, each NOT NULL.

CREATE TABLE projects
(
    id         bigserial PRIMARY KEY,
    account_id uuid NOT NULL,
    title      text NOT NULL
);
