CREATE TABLE web_session (
    token_hash TEXT PRIMARY KEY,
    username TEXT NOT NULL REFERENCES account(username) ON DELETE CASCADE,
    credential TEXT NOT NULL,
    expires_at BIGINT NOT NULL
);
CREATE INDEX web_session_expiry ON web_session(expires_at);
