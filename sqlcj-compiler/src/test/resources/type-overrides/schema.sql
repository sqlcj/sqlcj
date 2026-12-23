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

-- customers.id and its foreign key are overridden column by column, beside
-- other BIGINT columns that are not, and the domain by its own name.

CREATE DOMAIN email AS TEXT;

CREATE TABLE customers
(
    id        BIGINT PRIMARY KEY,
    email     email NOT NULL,
    backup    email,
    referrals BIGINT[] NOT NULL
);

CREATE TABLE orders
(
    id          BIGINT PRIMARY KEY,
    customer_id BIGINT NOT NULL REFERENCES customers (id),
    referrer_id BIGINT REFERENCES customers (id),
    total       BIGINT NOT NULL
);

CREATE VIEW order_contacts AS
SELECT o.id, o.customer_id, c.email
FROM orders o
         JOIN customers c ON c.id = o.customer_id;
