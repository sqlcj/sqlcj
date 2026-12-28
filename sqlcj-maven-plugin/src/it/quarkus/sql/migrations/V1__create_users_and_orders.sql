CREATE TABLE users
(
    id    BIGSERIAL PRIMARY KEY,
    name  TEXT      NOT NULL,
    email TEXT      NOT NULL UNIQUE
);

CREATE TABLE orders
(
    id      BIGSERIAL      PRIMARY KEY,
    user_id BIGINT         NOT NULL REFERENCES users (id),
    total   NUMERIC(10, 2) NOT NULL
);

CREATE TABLE notes
(
    id   BIGSERIAL PRIMARY KEY,
    text TEXT      NOT NULL
);
