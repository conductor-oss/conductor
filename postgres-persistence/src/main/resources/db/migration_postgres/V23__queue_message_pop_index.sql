-- The queue poll and peek in PostgresQueueDAO read ready messages with
--   WHERE queue_name = ? AND popped = false [AND deliver_on <= now]
--   ORDER BY deliver_on, priority DESC, created_on
--
-- combo_queue_message (V7) has columns (queue_name, priority DESC, popped, deliver_on, created_on).
-- The ORDER BY columns come after popped, so Postgres cannot read rows in sort order. It scans all
-- matching rows and sorts them on each poll.
--
-- This migration creates queue_message_poll_idx with the correct column order:
--   (queue_name, popped, deliver_on, priority DESC, created_on)
--
-- After the equality filters (queue_name, popped), the remaining columns match ORDER BY. Postgres
-- reads the first LIMIT entries in order and stops. The index also covers popped = true queries
-- (processAllUnacks, processUnacks, queuesDetailVerbose) because popped is a key column, not a
-- partial predicate.
--
-- INCLUDE (message_id) lets the poll read message_id from the index without a heap lookup.
--
-- CONCURRENTLY keeps pushes and pops running while the index builds. Flyway runs this migration
-- outside a transaction, as it does V9 and V21. The new index is created before the old one is
-- dropped, so polls always have an index.
--
-- A failed CREATE INDEX CONCURRENTLY leaves an INVALID index behind. The first DROP removes it
-- so the migration can run again after flyway repair.
-- flyway:nonTransactional
DROP INDEX CONCURRENTLY IF EXISTS queue_message_poll_idx;

CREATE INDEX CONCURRENTLY queue_message_poll_idx
    ON queue_message (queue_name, popped, deliver_on, priority DESC, created_on)
    INCLUDE (message_id);

DROP INDEX CONCURRENTLY IF EXISTS combo_queue_message;
