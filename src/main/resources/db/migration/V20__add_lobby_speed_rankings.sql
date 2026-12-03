CREATE TABLE lobby_task_speed_rankings (
    lobby_task_id BIGINT PRIMARY KEY REFERENCES lobby_tasks(id) ON DELETE CASCADE,
    job_id UUID NOT NULL UNIQUE,
    reference_request JSONB NOT NULL,
    frozen_suites JSONB NOT NULL,
    result JSONB,
    acknowledged BOOLEAN NOT NULL DEFAULT FALSE,
    started_at TIMESTAMPTZ,
    next_poll_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_token UUID,
    lease_until TIMESTAMPTZ
);
CREATE INDEX idx_lobby_speed_rankings_due ON lobby_task_speed_rankings(next_poll_at) WHERE result IS NULL;
