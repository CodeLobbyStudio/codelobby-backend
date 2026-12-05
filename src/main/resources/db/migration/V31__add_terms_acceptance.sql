-- Accepting the terms (Regulamin): which version and when; asked again when a new version is out.
ALTER TABLE app_users ADD COLUMN terms_version VARCHAR(32);
ALTER TABLE app_users ADD COLUMN terms_accepted_at TIMESTAMPTZ;
