-- Limits on asking for e-mails (a new password link), per e-mail address and per network address.
-- Kept here, so they hold across restarts and instances, and taken in one statement (SendLimits).
-- Keys are HMACs made with a server secret: no address, mail or network, is stored.
CREATE TABLE send_limits (
    key_hash          VARCHAR(64) PRIMARY KEY,
    last_at           TIMESTAMPTZ NOT NULL,
    window_started_at TIMESTAMPTZ NOT NULL,
    count_in_window   INTEGER     NOT NULL
);

CREATE INDEX send_limits_last_at ON send_limits (last_at);
