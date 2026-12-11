-- The task executions a task definition's rate limit counts in its window
CREATE TABLE IF NOT EXISTS task_rate_limit (
  task_def_name VARCHAR(255) NOT NULL,
  entry_id VARCHAR(255) NOT NULL,
  created_on_ms BIGINT NOT NULL,
  PRIMARY KEY (task_def_name, entry_id)
);
CREATE INDEX IF NOT EXISTS task_rate_limit_def_created ON task_rate_limit (task_def_name, created_on_ms);
