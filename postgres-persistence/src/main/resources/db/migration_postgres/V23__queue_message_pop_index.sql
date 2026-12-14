-- The queue poll and peek in PostgresQueueDAO read ready messages with
--   WHERE queue_name = ? AND popped = false [AND deliver_on <= now]
--   ORDER BY deliver_on, priority DESC, created_on
-- combo_queue_message (V7) leads with priority DESC and keeps popped as a key column, so it
-- matches neither the filter nor the sort. Postgres reads every row of the queue and sorts it on
-- each poll. queue_message_pop_idx follows the ORDER BY, holds only unpopped rows and covers
-- message_id, so a poll reads the first LIMIT entries in order and stops.
--
-- CONCURRENTLY keeps pushes and pops running while the index builds. Every statement uses it, so
-- Flyway runs this migration outside a transaction, as it does V9 and V21. The new index is built
-- before the old one is dropped, so polls always have an index. Lookups by queue_name alone use
-- the (queue_name, message_id) primary key.
--
-- A failed CREATE INDEX CONCURRENTLY leaves an INVALID index behind. The first statement removes
-- it, so the migration can run again after flyway repair.
DROP INDEX CONCURRENTLY IF EXISTS queue_message_pop_idx;

CREATE INDEX CONCURRENTLY queue_message_pop_idx
    ON queue_message (queue_name, deliver_on, priority DESC, created_on)
    INCLUDE (message_id)
    WHERE popped = false;

DROP INDEX CONCURRENTLY IF EXISTS combo_queue_message;
