CREATE TABLE users
(
    id         BIGSERIAL   PRIMARY KEY,
    name       TEXT        NOT NULL,
    email      TEXT        NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE orders
(
    id      BIGSERIAL      PRIMARY KEY,
    user_id BIGINT         NOT NULL REFERENCES users (id),
    total   NUMERIC(10, 2) NOT NULL
);
