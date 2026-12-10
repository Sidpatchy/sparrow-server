-- Project the immutable anchor from saved station state. Database migration fills
-- existing rows with the backend's JSON extractor; new stations supply it at creation.
ALTER TABLE sonic_station ADD COLUMN anchor_id TEXT;

CREATE TABLE taste_reset (
    listener TEXT PRIMARY KEY,
    reset_at BIGINT NOT NULL
);

-- Only needed for accepted fast-clock reports whose original timestamp was
-- ahead of a subsequent reset. No track, session, or listening data survives.
CREATE TABLE taste_reset_retry (
    listener TEXT NOT NULL,
    event_id TEXT NOT NULL,
    client_at BIGINT NOT NULL,
    PRIMARY KEY(listener,event_id)
);

CREATE TABLE taste_event (
    listener TEXT NOT NULL,
    event_id TEXT NOT NULL,
    track_id TEXT NOT NULL REFERENCES track(id),
    listened_ms BIGINT NOT NULL CHECK(listened_ms BETWEEN 1 AND 86400000),
    duration_ms BIGINT NOT NULL CHECK(duration_ms BETWEEN 0 AND 86400000),
    occurred_at BIGINT NOT NULL,
    client_at BIGINT,
    action TEXT NOT NULL CHECK(action IN ('complete','skip','stop')),
    source TEXT NOT NULL CHECK(source IN ('manual','queue','radio','shuffle','replay')),
    session_id TEXT NOT NULL,
    station_id TEXT REFERENCES sonic_station(id),
    PRIMARY KEY(listener,event_id)
);
CREATE INDEX taste_timeline ON taste_event(listener,occurred_at);
CREATE INDEX taste_track_timeline ON taste_event(listener,track_id,occurred_at);
