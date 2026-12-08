CREATE TABLE artist (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL
);

CREATE TABLE album_group (
    id TEXT PRIMARY KEY,
    artist_id TEXT NOT NULL REFERENCES artist(id),
    title TEXT NOT NULL,
    original_year INTEGER,
    display_year INTEGER,
    release_group_mbid TEXT
);

CREATE TABLE edition (
    id TEXT PRIMARY KEY,
    group_id TEXT NOT NULL REFERENCES album_group(id),
    folder TEXT NOT NULL UNIQUE,
    label TEXT NOT NULL,
    edition_year INTEGER,
    release_mbid TEXT,
    created TEXT NOT NULL
);

CREATE TABLE track (
    id TEXT PRIMARY KEY,
    edition_id TEXT NOT NULL REFERENCES edition(id),
    path TEXT NOT NULL,
    available INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    title TEXT NOT NULL,
    artist TEXT NOT NULL,
    disc INTEGER NOT NULL,
    position INTEGER NOT NULL,
    seconds INTEGER NOT NULL,
    bytes BIGINT NOT NULL,
    suffix TEXT NOT NULL,
    recording_mbid TEXT,
    release_track_mbid TEXT
);

CREATE UNIQUE INDEX current_path ON track(path) WHERE available = 1;

CREATE INDEX edition_sequence ON track(edition_id, available, disc, position);

CREATE TABLE preference (
    listener TEXT NOT NULL,
    group_id TEXT NOT NULL REFERENCES album_group(id),
    edition_id TEXT NOT NULL REFERENCES edition(id),
    PRIMARY KEY(listener, group_id)
);

-- Snapshots are independent of mutable or missing catalog entries.
CREATE TABLE listen (
    id TEXT PRIMARY KEY,
    listener TEXT NOT NULL,
    played_at BIGINT NOT NULL,
    group_id TEXT NOT NULL,
    edition_id TEXT NOT NULL,
    track_id TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    album TEXT NOT NULL,
    version TEXT NOT NULL,
    artist TEXT NOT NULL,
    title TEXT NOT NULL,
    UNIQUE(listener, track_id, played_at)
);

CREATE INDEX listener_timeline ON listen(listener, played_at);
