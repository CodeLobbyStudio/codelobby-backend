CREATE TABLE submission_grading_jobs (
    submission_id BIGINT PRIMARY KEY REFERENCES lobby_submissions(id),
    request_payload JSONB,
    grade JSONB NOT NULL,
    terminal BOOLEAN NOT NULL DEFAULT FALSE,
    acknowledged BOOLEAN NOT NULL DEFAULT FALSE,
    deadline_at TIMESTAMPTZ NOT NULL DEFAULT now() + interval '10 minutes',
    next_poll_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_token UUID,
    lease_until TIMESTAMPTZ
);
CREATE INDEX idx_grading_jobs_due ON submission_grading_jobs(next_poll_at) WHERE NOT terminal;
