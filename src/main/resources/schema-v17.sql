CREATE TABLE track_lyrics_cache (
    track_id TEXT PRIMARY KEY REFERENCES track(id) ON DELETE CASCADE,
    signature TEXT NOT NULL,
    source TEXT NOT NULL,
    instrumental INTEGER NOT NULL,
    plain TEXT,
    synced TEXT,
    expires_at BIGINT NOT NULL
);
