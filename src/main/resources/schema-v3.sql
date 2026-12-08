ALTER TABLE track ADD COLUMN genre TEXT;
ALTER TABLE track ADD COLUMN lyrics TEXT;
ALTER TABLE track ADD COLUMN lyrics_synced TEXT;
ALTER TABLE track ADD COLUMN lyrics_layers TEXT;
ALTER TABLE artist ADD COLUMN musicbrainz_id TEXT;
ALTER TABLE catalog_state ADD COLUMN modified BIGINT NOT NULL DEFAULT 0;

CREATE TABLE annotation (
    listener TEXT NOT NULL, item_id TEXT NOT NULL, starred TEXT, rating INTEGER,
    PRIMARY KEY(listener,item_id)
);
CREATE TABLE playlist (
    id TEXT PRIMARY KEY, listener TEXT NOT NULL, name TEXT NOT NULL, comment TEXT NOT NULL,
    shared INTEGER NOT NULL, created TEXT NOT NULL, changed TEXT NOT NULL, deleted INTEGER NOT NULL
);
CREATE TABLE playlist_entry (
    playlist_id TEXT NOT NULL REFERENCES playlist(id), position INTEGER NOT NULL,
    track_id TEXT NOT NULL REFERENCES track(id), PRIMARY KEY(playlist_id,position)
);
CREATE TABLE play_queue (
    listener TEXT PRIMARY KEY, tracks TEXT NOT NULL, current_index INTEGER,
    position BIGINT NOT NULL, changed TEXT NOT NULL, client TEXT NOT NULL
);
CREATE TABLE bookmark (
    listener TEXT NOT NULL, track_id TEXT NOT NULL, position BIGINT NOT NULL,
    comment TEXT NOT NULL, created TEXT NOT NULL, changed TEXT NOT NULL, PRIMARY KEY(listener,track_id)
);
CREATE TABLE now_playing (
    listener TEXT NOT NULL, client TEXT NOT NULL, track_id TEXT NOT NULL, media_type TEXT NOT NULL,
    state TEXT NOT NULL, position BIGINT NOT NULL, rate REAL NOT NULL, updated BIGINT NOT NULL,
    session_start BIGINT NOT NULL, listened BIGINT NOT NULL, counted INTEGER NOT NULL,
    PRIMARY KEY(listener,client)
);
CREATE TABLE account (
    username TEXT PRIMARY KEY, secret TEXT NOT NULL, email TEXT NOT NULL, active INTEGER NOT NULL,
    admin INTEGER NOT NULL, settings INTEGER NOT NULL, stream INTEGER NOT NULL,
    download INTEGER NOT NULL, comment_role INTEGER NOT NULL, max_bitrate INTEGER NOT NULL, share_role INTEGER NOT NULL,
    jukebox_role INTEGER NOT NULL, podcast_role INTEGER NOT NULL
);
CREATE TABLE api_key (
    token_hash TEXT PRIMARY KEY, username TEXT NOT NULL REFERENCES account(username), label TEXT NOT NULL
);
CREATE TABLE station (
    id TEXT PRIMARY KEY, name TEXT NOT NULL, stream_url TEXT NOT NULL, homepage_url TEXT
);
CREATE TABLE chat_message (
    id TEXT PRIMARY KEY, username TEXT NOT NULL, time BIGINT NOT NULL, message TEXT NOT NULL
);
CREATE TABLE media_share (
    id TEXT PRIMARY KEY, listener TEXT NOT NULL, description TEXT NOT NULL, tracks TEXT NOT NULL,
    created TEXT NOT NULL, expires BIGINT NOT NULL, visited BIGINT, visits BIGINT NOT NULL
);
CREATE VIEW edition_play AS
SELECT listener,edition_id,track_id,played_at FROM listen
UNION ALL
SELECT h.listener,t.edition_id,t.id,h.played_at FROM plex_event h
JOIN plex_link l ON l.source=h.source AND l.guid=h.guid JOIN track t ON t.id=l.track_id;

CREATE TABLE podcast_channel (
    id TEXT PRIMARY KEY, url TEXT NOT NULL UNIQUE, title TEXT NOT NULL, description TEXT NOT NULL,
    image_url TEXT, status TEXT NOT NULL, error TEXT, deleted INTEGER NOT NULL
);
CREATE TABLE podcast_episode (
    id TEXT PRIMARY KEY, channel_id TEXT NOT NULL REFERENCES podcast_channel(id), guid TEXT NOT NULL,
    url TEXT NOT NULL, title TEXT NOT NULL, description TEXT NOT NULL, published TEXT,
    created TEXT NOT NULL, status TEXT NOT NULL, bytes BIGINT, sha256 TEXT, suffix TEXT,
    seconds INTEGER, deleted INTEGER NOT NULL, UNIQUE(channel_id,guid)
);
CREATE TABLE podcast_listen (
    id TEXT PRIMARY KEY, listener TEXT NOT NULL, played_at BIGINT NOT NULL, episode_id TEXT NOT NULL,
    channel_title TEXT NOT NULL, title TEXT NOT NULL, sha256 TEXT,
    UNIQUE(listener,episode_id,played_at)
);
