ALTER TABLE track ADD COLUMN audio_hash TEXT;
ALTER TABLE track ADD COLUMN sonic_features TEXT;
ALTER TABLE edition ADD COLUMN recognition TEXT;
CREATE INDEX track_file_hash ON track(sha256);
CREATE TABLE catalog_state (id INTEGER PRIMARY KEY, revision BIGINT NOT NULL);
INSERT INTO catalog_state VALUES(1,1);
CREATE TABLE edition_art (
    edition_id TEXT PRIMARY KEY REFERENCES edition(id),
    mime TEXT NOT NULL, image BYTEA NOT NULL
);

CREATE TABLE plex_event (
    source TEXT NOT NULL, source_id BIGINT NOT NULL, listener TEXT NOT NULL,
    guid TEXT, played_at BIGINT, artist TEXT, album TEXT, title TEXT, raw_data TEXT NOT NULL,
    PRIMARY KEY(source,source_id)
);
CREATE INDEX plex_timeline ON plex_event(listener,played_at);
CREATE INDEX plex_event_item ON plex_event(source,guid,listener);
CREATE TABLE plex_account (
    source TEXT NOT NULL, account_id TEXT NOT NULL, listener TEXT NOT NULL,
    PRIMARY KEY(source,account_id)
);
CREATE TABLE plex_link (
    source TEXT NOT NULL, guid TEXT NOT NULL, track_id TEXT NOT NULL REFERENCES track(id),
    PRIMARY KEY(source,guid)
);
CREATE TABLE plex_setting (
    source TEXT NOT NULL, source_id BIGINT NOT NULL, listener TEXT NOT NULL,
    guid TEXT, rating REAL, play_count BIGINT, last_played BIGINT, raw_data TEXT NOT NULL, item_type INTEGER,
    PRIMARY KEY(source,source_id)
);
CREATE INDEX plex_setting_item ON plex_setting(source,guid,listener);
CREATE TABLE plex_playlist (
    id TEXT PRIMARY KEY, source TEXT NOT NULL, source_id BIGINT NOT NULL, listener TEXT NOT NULL,
    title TEXT NOT NULL, definition TEXT, created TEXT NOT NULL, changed TEXT NOT NULL,
    UNIQUE(source,source_id,listener)
);
CREATE TABLE plex_entry (
    playlist_id TEXT NOT NULL REFERENCES plex_playlist(id), position INTEGER NOT NULL,
    guid TEXT, title TEXT, source_item BIGINT, definition TEXT,
    PRIMARY KEY(playlist_id,position)
);
