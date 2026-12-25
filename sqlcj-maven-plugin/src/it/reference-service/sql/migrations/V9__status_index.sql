-- The status index, added without locking writes.

CREATE INDEX CONCURRENTLY tasks_status_idx ON tasks (status);
