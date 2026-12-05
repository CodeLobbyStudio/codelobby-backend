-- Whether the person chose a password (accounts made with Google or GitHub have one nobody knows).
ALTER TABLE app_users ADD COLUMN password_set BOOLEAN NOT NULL DEFAULT TRUE;

-- When the person deleted the account: its personal data is gone, results in lobbies stay without it.
ALTER TABLE app_users ADD COLUMN deleted_at TIMESTAMPTZ;

-- Changing the address: the link goes to the new one, which waits here until the link is opened.
ALTER TABLE email_tokens ADD COLUMN new_email VARCHAR(320);
ALTER TABLE email_tokens DROP CONSTRAINT ck_email_tokens_purpose;
ALTER TABLE email_tokens ADD CONSTRAINT ck_email_tokens_purpose CHECK (purpose IN ('VERIFY', 'RESET', 'CHANGE'));
