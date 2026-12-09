-- Acoustic results belong to decoded audio identity, not the edition or listener.
-- Version 1 shares the existing six-value baseline; NULL sections mean only the
-- legacy analysis is available. The existing display waveform cache is independent.
CREATE TABLE sonic_analysis (
    audio_hash TEXT NOT NULL,
    version INTEGER NOT NULL,
    features TEXT NOT NULL,
    opening TEXT,
    closing TEXT,
    duration_seconds DOUBLE PRECISION,
    waveform TEXT,
    PRIMARY KEY(audio_hash, version)
);

INSERT INTO sonic_analysis(audio_hash, version, features)
SELECT audio_hash, 1, min(sonic_features)
FROM track WHERE audio_hash IS NOT NULL AND sonic_features IS NOT NULL
GROUP BY audio_hash;

CREATE TABLE sonic_job (
    audio_hash TEXT NOT NULL,
    version INTEGER NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('pending','running','completed','failed')),
    attempts INTEGER NOT NULL,
    error TEXT,
    updated BIGINT NOT NULL,
    PRIMARY KEY(audio_hash, version)
);
CREATE INDEX sonic_job_status ON sonic_job(version,status,updated);
CREATE INDEX sonic_track_available_hash ON track(audio_hash)
WHERE available=1 AND audio_hash IS NOT NULL;

-- Listener-owned radio state. Request IDs retain ordered batch results across retries.
CREATE TABLE sonic_station (
    id TEXT PRIMARY KEY,
    listener TEXT NOT NULL,
    revision BIGINT NOT NULL,
    state TEXT NOT NULL,
    updated BIGINT NOT NULL
);
CREATE TABLE sonic_radio_batch (
    listener TEXT NOT NULL,
    request_id TEXT NOT NULL,
    station_id TEXT NOT NULL REFERENCES sonic_station(id),
    revision BIGINT NOT NULL,
    request TEXT NOT NULL,
    tracks TEXT NOT NULL,
    PRIMARY KEY(listener,request_id)
);
CREATE INDEX sonic_station_listener ON sonic_station(listener,updated);
