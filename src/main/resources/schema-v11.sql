CREATE TABLE track_waveform (
    audio_hash TEXT NOT NULL,
    version INTEGER NOT NULL,
    samples TEXT NOT NULL,
    PRIMARY KEY(audio_hash,version)
);

CREATE TABLE plex_snapshot (
    checksum TEXT PRIMARY KEY,
    source TEXT NOT NULL,
    filename TEXT NOT NULL,
    bytes BIGINT NOT NULL,
    imported_at BIGINT NOT NULL,
    mapping TEXT NOT NULL
);
CREATE TABLE plex_snapshot_chunk (
    checksum TEXT NOT NULL REFERENCES plex_snapshot(checksum),
    position INTEGER NOT NULL,
    data BYTEA NOT NULL,
    PRIMARY KEY(checksum,position)
);
CREATE TABLE plex_music_item (
    source TEXT NOT NULL,
    source_id BIGINT NOT NULL,
    guid TEXT,
    item_type INTEGER NOT NULL,
    section_id BIGINT,
    artist TEXT,
    album TEXT,
    title TEXT,
    release_year INTEGER,
    duration BIGINT,
    raw_data TEXT NOT NULL,
    PRIMARY KEY(source,source_id)
);
CREATE INDEX plex_music_guid ON plex_music_item(source,guid);
ALTER TABLE plex_event ADD COLUMN release_year INTEGER;
ALTER TABLE plex_setting ADD COLUMN skip_count BIGINT;
ALTER TABLE plex_setting ADD COLUMN last_skipped BIGINT;
ALTER TABLE plex_setting ADD COLUMN resume_offset BIGINT;
ALTER TABLE plex_setting ADD COLUMN last_rated BIGINT;
CREATE TABLE plex_activity (
    source TEXT NOT NULL,
    source_id BIGINT NOT NULL,
    listener TEXT NOT NULL,
    device_id TEXT,
    timespan INTEGER,
    at BIGINT,
    play_count BIGINT,
    duration BIGINT,
    raw_data TEXT NOT NULL,
    PRIMARY KEY(source,source_id)
);
CREATE INDEX plex_activity_listener ON plex_activity(listener,at);
