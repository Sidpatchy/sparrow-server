CREATE TABLE scan_checkpoint (
    folder TEXT PRIMARY KEY,
    fingerprint TEXT NOT NULL
);
CREATE TABLE scan_report (
    id INTEGER PRIMARY KEY,
    payload TEXT NOT NULL
);
