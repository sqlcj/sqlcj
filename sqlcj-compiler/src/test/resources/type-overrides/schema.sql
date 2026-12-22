-- A sqlcj-owned fixture whose every overridden type appears as a scalar and as
-- an array, nullable and NOT NULL, wherever PostgreSQL and sqlcj have one.

CREATE TYPE mood AS ENUM ('happy', 'sad');

CREATE TABLE notes
(
    id          UUID PRIMARY KEY,
    body        JSONB         NOT NULL,
    extra       JSONB,
    title       TEXT          NOT NULL,
    nn_mood     mood          NOT NULL,
    null_mood   mood,
    moods       mood[]        NOT NULL,
    span        INTERVAL      NOT NULL,
    null_span   INTERVAL,
    spans       INTERVAL[],
    related     UUID[]        NOT NULL,
    created_at  TIMESTAMPTZ   NOT NULL,
    edited_at   TIMESTAMPTZ[]
);

CREATE TABLE links
(
    id      BIGINT PRIMARY KEY,
    note_id UUID REFERENCES notes (id)
);
