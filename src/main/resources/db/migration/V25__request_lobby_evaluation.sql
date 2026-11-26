-- After a session the host starts the speed ranking with "Uruchom testy"; until then
-- finished lobbies only collect and grade submissions.
ALTER TABLE lobbies ADD COLUMN evaluation_requested_at TIMESTAMPTZ;

-- Lobbies finished before this change keep measuring on their own, as they did.
UPDATE lobbies SET evaluation_requested_at = now() WHERE status = 'FINISHED';
