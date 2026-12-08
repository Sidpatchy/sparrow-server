CREATE TABLE oidc_identity (
    issuer TEXT NOT NULL,
    subject TEXT NOT NULL,
    username TEXT NOT NULL UNIQUE REFERENCES account(username),
    provider_username TEXT,
    last_login BIGINT,
    authorized INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(issuer,subject)
);

CREATE TABLE oidc_credential (
    id TEXT PRIMARY KEY,
    username TEXT NOT NULL REFERENCES account(username),
    label TEXT NOT NULL,
    kind TEXT NOT NULL CHECK(kind IN ('apiKey','appPassword')),
    token_hash TEXT NOT NULL UNIQUE,
    secret TEXT,
    created_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL
);
CREATE INDEX oidc_credential_listener ON oidc_credential(username,expires_at);
