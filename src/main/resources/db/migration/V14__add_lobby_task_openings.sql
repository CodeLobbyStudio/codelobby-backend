CREATE TABLE lobby_task_openings (
    lobby_task_id BIGINT NOT NULL REFERENCES lobby_tasks(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES app_users(id),
    PRIMARY KEY (lobby_task_id, user_id)
);
