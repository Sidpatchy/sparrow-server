CREATE TABLE player_preference (
    username TEXT NOT NULL REFERENCES account(username) ON DELETE CASCADE,
    name TEXT NOT NULL,
    value TEXT NOT NULL,
    PRIMARY KEY (username, name)
);
