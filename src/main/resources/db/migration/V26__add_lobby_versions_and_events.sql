-- Live lobby updates. Every change a lobby member can see bumps lobbies.version once, and the
-- new version is announced on channel lobby_events (NOTIFY is delivered when the transaction
-- commits). Leases, heartbeats and poll times of the background workers never count.
ALTER TABLE lobbies ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

-- A change of the lobby row itself counts once. A pure version bump (from a child table below)
-- already carries its new value and is kept as it is.
CREATE FUNCTION lobby_count_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.version = OLD.version THEN
        NEW.version := OLD.version + 1;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER lobbies_count_change BEFORE UPDATE ON lobbies
    FOR EACH ROW WHEN (OLD.* IS DISTINCT FROM NEW.*) EXECUTE FUNCTION lobby_count_change();

CREATE FUNCTION lobby_announce_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('lobby_events', json_build_object('lobbyId', NEW.id, 'version', NEW.version)::text);
    RETURN NULL;
END
$$;

CREATE TRIGGER lobbies_announce_version AFTER UPDATE ON lobbies
    FOR EACH ROW WHEN (OLD.version IS DISTINCT FROM NEW.version) EXECUTE FUNCTION lobby_announce_version();

-- A change in a table that belongs to a lobby bumps that lobby's version. TG_ARGV[0] says how the
-- row reaches its lobby (lobby, lobby_task or submission), TG_ARGV[1] names the key column.
CREATE FUNCTION lobby_child_changed() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    child JSONB;
    parent BIGINT;
    target BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        child := to_jsonb(OLD);
    ELSE
        child := to_jsonb(NEW);
    END IF;
    parent := (child ->> TG_ARGV[1])::BIGINT;
    IF TG_ARGV[0] = 'lobby' THEN
        target := parent;
    ELSIF TG_ARGV[0] = 'lobby_task' THEN
        SELECT lobby_id INTO target FROM lobby_tasks WHERE id = parent;
    ELSIF TG_ARGV[0] = 'submission' THEN
        SELECT t.lobby_id INTO target FROM lobby_submissions s
            JOIN lobby_tasks t ON t.id = s.lobby_task_id WHERE s.id = parent;
    END IF;
    IF target IS NOT NULL THEN
        UPDATE lobbies SET version = version + 1 WHERE id = target;
    END IF;
    RETURN NULL;
END
$$;

-- Members join and leave.
CREATE TRIGGER lobby_members_changed AFTER INSERT OR DELETE ON lobby_members
    FOR EACH ROW EXECUTE FUNCTION lobby_child_changed('lobby', 'lobby_id');
CREATE TRIGGER lobby_members_updated AFTER UPDATE ON lobby_members
    FOR EACH ROW WHEN (OLD.* IS DISTINCT FROM NEW.*) EXECUTE FUNCTION lobby_child_changed('lobby', 'lobby_id');

-- The task list of a lobby that is still being set up.
CREATE TRIGGER lobby_tasks_changed AFTER INSERT OR DELETE ON lobby_tasks
    FOR EACH ROW EXECUTE FUNCTION lobby_child_changed('lobby', 'lobby_id');
CREATE TRIGGER lobby_tasks_updated AFTER UPDATE ON lobby_tasks
    FOR EACH ROW WHEN (OLD.* IS DISTINCT FROM NEW.*) EXECUTE FUNCTION lobby_child_changed('lobby', 'lobby_id');

-- Task progress: a participant opened a task (ON CONFLICT DO NOTHING inserts nothing again).
CREATE TRIGGER lobby_task_openings_changed AFTER INSERT OR DELETE ON lobby_task_openings
    FOR EACH ROW EXECUTE FUNCTION lobby_child_changed('lobby_task', 'lobby_task_id');

-- Submissions, and the host's public test evaluation of them.
CREATE TRIGGER lobby_submissions_changed AFTER INSERT OR DELETE ON lobby_submissions
    FOR EACH ROW EXECUTE FUNCTION lobby_child_changed('lobby_task', 'lobby_task_id');
CREATE TRIGGER lobby_submissions_updated AFTER UPDATE ON lobby_submissions
    FOR EACH ROW WHEN (OLD.* IS DISTINCT FROM NEW.*) EXECUTE FUNCTION lobby_child_changed('lobby_task', 'lobby_task_id');

-- Grades: only when the grade or its finality changes, never for leases or poll times.
CREATE TRIGGER submission_grading_jobs_changed AFTER INSERT OR DELETE ON submission_grading_jobs
    FOR EACH ROW EXECUTE FUNCTION lobby_child_changed('submission', 'submission_id');
CREATE TRIGGER submission_grading_jobs_graded AFTER UPDATE OF grade, terminal ON submission_grading_jobs
    FOR EACH ROW WHEN (OLD.grade IS DISTINCT FROM NEW.grade OR OLD.terminal IS DISTINCT FROM NEW.terminal)
    EXECUTE FUNCTION lobby_child_changed('submission', 'submission_id');

-- Speed rankings: prepared or reset (a new job), started at the Runner (acknowledged), finished
-- (result). Leases, start times and poll times do not count.
CREATE TRIGGER lobby_task_speed_rankings_changed AFTER INSERT OR DELETE ON lobby_task_speed_rankings
    FOR EACH ROW EXECUTE FUNCTION lobby_child_changed('lobby_task', 'lobby_task_id');
CREATE TRIGGER lobby_task_speed_rankings_updated
    AFTER UPDATE OF result, acknowledged, job_id, reference_request, frozen_suites, reference_variants
    ON lobby_task_speed_rankings
    FOR EACH ROW WHEN (OLD.result IS DISTINCT FROM NEW.result OR OLD.acknowledged IS DISTINCT FROM NEW.acknowledged
        OR OLD.job_id IS DISTINCT FROM NEW.job_id)
    EXECUTE FUNCTION lobby_child_changed('lobby_task', 'lobby_task_id');
