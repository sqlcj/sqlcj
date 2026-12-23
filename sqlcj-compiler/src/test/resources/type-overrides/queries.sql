-- name: InsertNotes :batchexec
INSERT INTO notes (id, body, extra, title, nn_mood, null_mood, moods, span, null_span, spans, related, created_at,
                   edited_at)
VALUES (:id, :body, :extra, :title, :mood, :nullMood, :moods, :span, :nullSpan, :spans, :related, :createdAt,
        :editedAt);

-- name: GetNote :one
SELECT *
FROM notes
WHERE id = :id;

-- name: ListNotes :many
SELECT *
FROM notes
WHERE id = ANY (:ids)
ORDER BY created_at;

-- name: ListTitlesCreatedAt :many
SELECT title
FROM notes
WHERE created_at = ANY (:times)
ORDER BY title;

-- name: UpdateBody :one
UPDATE notes
SET body  = :body,
    extra = :extra
WHERE id = :id
RETURNING id, body, extra;

-- name: ListContaining :many
SELECT id
FROM notes
WHERE body @> :filter.part
  AND (:filter.mood::mood IS NULL OR nn_mood = :filter.mood)
  AND title LIKE :filter.pattern
  AND title ~ :filter.expression
ORDER BY title
LIMIT :filter.maximum;

-- name: GetEmpty :one
SELECT '{}'::jsonb AS empty;

-- name: InsertLink :exec
INSERT INTO links (id, note_id)
VALUES (:id, :noteId);

-- name: ListLinks :many
SELECT l.*, n.*
FROM links l
         LEFT JOIN notes n ON n.id = l.note_id
ORDER BY l.id;

-- name: InsertCustomer :exec
INSERT INTO customers (id, email, backup, referrals)
VALUES (:id, :email, :backup, :referrals);

-- name: InsertOrder :one
INSERT INTO orders (id, customer_id, referrer_id, total)
VALUES (:id, :customerId, :referrerId, :total)
RETURNING *;

-- name: GetCustomer :one
SELECT *
FROM customers
WHERE id = :id;

-- name: FindCustomerByEmail :optional
SELECT id, email::text AS plain_email
FROM customers
WHERE email = :email
  AND (:id IS NULL OR id = :id);

-- name: ListOrdersOf :many
SELECT o.id, o.customer_id, o.referrer_id, c.email
FROM orders o
         JOIN customers c ON c.id = o.customer_id
WHERE o.customer_id = ANY (:customerIds)
ORDER BY o.id;

-- name: ListReferredBy :many
SELECT id
FROM customers
WHERE :referral = ANY (referrals)
ORDER BY id;

-- name: CollectCustomers :one
SELECT array_agg(customer_id ORDER BY id) AS customers, max(customer_id) AS greatest
FROM orders;

-- name: ListOrderContacts :many
SELECT *
FROM order_contacts
WHERE customer_id = :customerId
ORDER BY id;
