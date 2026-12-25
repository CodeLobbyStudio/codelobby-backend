-- The host may delete a lobby that has not started yet. What belongs to it goes with its row:
-- languages, tasks and their files join members, openings, drafts and rankings, which already did.
-- Submissions keep their plain reference on purpose: a lobby with anybody's work cannot be deleted.
ALTER TABLE lobby_languages DROP CONSTRAINT lobby_languages_lobby_id_fkey;
ALTER TABLE lobby_languages ADD CONSTRAINT lobby_languages_lobby_id_fkey
    FOREIGN KEY (lobby_id) REFERENCES lobbies(id) ON DELETE CASCADE;

ALTER TABLE lobby_tasks DROP CONSTRAINT lobby_tasks_lobby_id_fkey;
ALTER TABLE lobby_tasks ADD CONSTRAINT lobby_tasks_lobby_id_fkey
    FOREIGN KEY (lobby_id) REFERENCES lobbies(id) ON DELETE CASCADE;

ALTER TABLE lobby_task_files DROP CONSTRAINT lobby_task_files_lobby_task_id_fkey;
ALTER TABLE lobby_task_files ADD CONSTRAINT lobby_task_files_lobby_task_id_fkey
    FOREIGN KEY (lobby_task_id) REFERENCES lobby_tasks(id) ON DELETE CASCADE;

-- The last thing announced about a lobby: its open pages ask once more and learn that it is gone.
-- The rows deleted with it find no lobby to count a change in, so this is the only announcement.
CREATE FUNCTION lobby_announce_deletion() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('lobby_events',
        json_build_object('lobbyId', OLD.id, 'version', OLD.version + 1, 'deleted', true)::text);
    RETURN NULL;
END
$$;

CREATE TRIGGER lobbies_announce_deletion AFTER DELETE ON lobbies
    FOR EACH ROW EXECUTE FUNCTION lobby_announce_deletion();
