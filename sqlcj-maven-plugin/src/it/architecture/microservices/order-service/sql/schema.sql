CREATE TABLE orders
(
    id      BIGSERIAL      PRIMARY KEY,
    user_id BIGINT         NOT NULL,
    total   NUMERIC(10, 2) NOT NULL
);
