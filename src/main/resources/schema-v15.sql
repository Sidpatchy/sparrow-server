-- Bounded, opt-in player incident reports. No media identifiers or credentials.
CREATE TABLE IF NOT EXISTS player_diagnostic_report (
    id TEXT PRIMARY KEY,
    listener TEXT NOT NULL,
    device TEXT NOT NULL,
    platform TEXT NOT NULL,
    build TEXT NOT NULL,
    route TEXT NOT NULL,
    reason TEXT NOT NULL,
    occurred_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    log TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS player_diagnostic_recent ON player_diagnostic_report(received_at,id);
CREATE INDEX IF NOT EXISTS player_diagnostic_listener ON player_diagnostic_report(listener,received_at);
