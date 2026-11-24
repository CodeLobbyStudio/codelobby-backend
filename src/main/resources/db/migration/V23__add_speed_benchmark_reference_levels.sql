ALTER TABLE lobby_task_speed_rankings
    ADD COLUMN reference_variants JSONB NOT NULL DEFAULT '{}'::jsonb;
