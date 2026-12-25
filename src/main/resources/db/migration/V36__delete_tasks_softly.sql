-- An author may delete a task: from then on it is in no list or search, cannot be opened, edited,
-- copied or chosen for a lobby. The row stays, because lobbies made with the task point at it (their
-- pages show their own snapshots). NULL: not deleted, as every task until now.
ALTER TABLE tasks ADD COLUMN deleted_at TIMESTAMPTZ;
