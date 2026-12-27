-- Replace the full-text GIN indexes on json_data with a bounded expression
-- The old expression jsonb_to_tsvector('english', json_data, '["all"]') fed the
-- unbounded input, output and reasonForIncompletion payloads stored in json_data
-- into the tsvector verbatim, so a task or workflow with a large payload made the
-- tsvector exceed the Postgres limit of 1048575 bytes and every indexing insert
-- for that row failed with "string is too long for tsvector"
-- The new expression removes those three fields from the JSON vector and re-adds
-- each one as a plain vector built from only its first 4096 characters, so the
-- vector size stays bounded no matter how large those payload fields are and
-- indexing a large payload no longer fails
-- Payloads up to 4096 characters per field remain fully searchable, larger
-- payloads contribute only their prefix to free-text search, and the stored
-- json_data is unchanged so structured and JSON containment searches still see
-- the complete payload
-- This expression must stay identical to FULL_TEXT_SEARCH_EXPRESSION in
-- PostgresIndexQueryBuilder so free-text queries can use these indexes
-- Creating the indexes over rows that already contain oversized payloads is safe
-- because the oversized fields no longer enter the index expression in full
DROP INDEX CONCURRENTLY IF EXISTS workflow_index_json_data_json_idx;
DROP INDEX CONCURRENTLY IF EXISTS task_index_json_data_fulltext_idx;
CREATE INDEX CONCURRENTLY IF NOT EXISTS workflow_index_json_data_fulltext_idx ON workflow_index USING GIN ((jsonb_to_tsvector('english', json_data - 'input' - 'output' - 'reasonForIncompletion', '["all"]') || to_tsvector('english', left(coalesce(json_data ->> 'input', ''), 4096)) || to_tsvector('english', left(coalesce(json_data ->> 'output', ''), 4096)) || to_tsvector('english', left(coalesce(json_data ->> 'reasonForIncompletion', ''), 4096))));
CREATE INDEX CONCURRENTLY IF NOT EXISTS task_index_json_data_fulltext_idx ON task_index USING GIN ((jsonb_to_tsvector('english', json_data - 'input' - 'output' - 'reasonForIncompletion', '["all"]') || to_tsvector('english', left(coalesce(json_data ->> 'input', ''), 4096)) || to_tsvector('english', left(coalesce(json_data ->> 'output', ''), 4096)) || to_tsvector('english', left(coalesce(json_data ->> 'reasonForIncompletion', ''), 4096))));
