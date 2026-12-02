-- Old reports were writable by participant code. Retain them as audit data, never as verified grades.
ALTER TABLE submission_grading_jobs
    ADD COLUMN grading_integrity VARCHAR(32),
    ADD COLUMN legacy_grade JSONB;
UPDATE submission_grading_jobs
SET legacy_grade = grade,
    grade = '{"state":"FAILED","result":null,"error":{"code":"LEGACY_GRADING_UNVERIFIED","retryable":false}}'::jsonb,
    terminal = TRUE, lease_token = NULL, lease_until = NULL;
ALTER TABLE lobby_submissions ADD COLUMN legacy_public_evaluation JSONB;
ALTER TABLE lobby_submissions ADD COLUMN public_evaluation_integrity VARCHAR(32);
UPDATE lobby_submissions SET legacy_public_evaluation = public_evaluation, public_evaluation = NULL
WHERE public_evaluation IS NOT NULL;
