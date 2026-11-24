ALTER TABLE lobbies ADD COLUMN results_published_at TIMESTAMPTZ;

CREATE TABLE lobby_task_drafts (
    lobby_task_id BIGINT NOT NULL REFERENCES lobby_tasks(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES app_users(id),
    files JSONB NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (lobby_task_id, user_id)
);

CREATE INDEX idx_active_lobbies_deadline ON lobbies(ends_at) WHERE status = 'ACTIVE';
