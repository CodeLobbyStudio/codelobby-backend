ALTER TABLE task_languages ADD COLUMN java_references JSONB;

-- Lobbies snapshot the references with the rest of the task.
ALTER TABLE lobby_tasks ADD COLUMN java_references JSONB;
