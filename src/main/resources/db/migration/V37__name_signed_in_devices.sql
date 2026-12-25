-- What a signed-in device is called in the person's list of them: the browser's family and the system
-- ("Chrome, Windows"). Nothing else from the browser's header is kept, and no network address.
-- NULL: unknown, or signed in before this column existed.
ALTER TABLE auth_sessions ADD COLUMN device VARCHAR(40);
