-- Six-digit codes by e-mail: confirming the address when signing up, and signing in without a
-- password. The page that asked holds a random ticket (token_hash is its hash); the code works
-- only together with it, once, for a few tries.
ALTER TABLE email_tokens ADD COLUMN code_hash VARCHAR(64);
ALTER TABLE email_tokens ADD COLUMN code_tries INTEGER NOT NULL DEFAULT 0;
ALTER TABLE email_tokens DROP CONSTRAINT ck_email_tokens_purpose;
ALTER TABLE email_tokens ADD CONSTRAINT ck_email_tokens_purpose
    CHECK (purpose IN ('VERIFY', 'RESET', 'CHANGE', 'SIGN_UP', 'SIGN_IN'));
ALTER TABLE email_tokens ADD CONSTRAINT ck_email_tokens_code
    CHECK ((purpose IN ('SIGN_UP', 'SIGN_IN')) = (code_hash IS NOT NULL));
