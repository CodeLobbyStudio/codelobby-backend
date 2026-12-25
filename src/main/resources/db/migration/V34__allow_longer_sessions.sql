-- The host may add time to a running session, which then lasts up to 240 minutes in all. A lobby is
-- still created with 5 to 120 minutes (CreateLobbyRequest); existing rows all fit the wider range.
ALTER TABLE lobbies DROP CONSTRAINT ck_lobbies_duration_minutes;
ALTER TABLE lobbies ADD CONSTRAINT ck_lobbies_duration_minutes CHECK (duration_minutes BETWEEN 5 AND 240);
