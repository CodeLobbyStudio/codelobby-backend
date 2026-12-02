-- Supports per-user ordering across lobbies without scanning every participant's history.
CREATE INDEX lobby_submissions_user_order_idx ON lobby_submissions (user_id, id);
