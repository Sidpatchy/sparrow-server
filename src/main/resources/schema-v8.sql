ALTER TABLE album_group ADD COLUMN release_types TEXT;
ALTER TABLE track ADD COLUMN sampling_rate INTEGER;
ALTER TABLE track ADD COLUMN bit_depth INTEGER;
ALTER TABLE track ADD COLUMN bit_rate INTEGER;
CREATE TABLE artist_art (
    artist_id TEXT PRIMARY KEY REFERENCES artist(id),
    mime TEXT NOT NULL,
    image BYTEA NOT NULL,
    revision TEXT NOT NULL
);
CREATE TABLE metadata_override (
    scope TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    field TEXT NOT NULL,
    value TEXT NOT NULL,
    PRIMARY KEY(scope, entity_id, field)
);

CREATE TABLE artist_art_override (
    artist_id TEXT PRIMARY KEY REFERENCES artist(id),
    mime TEXT NOT NULL,
    image BYTEA NOT NULL,
    revision TEXT NOT NULL
);

CREATE VIEW catalog_artist AS
SELECT a.id, coalesce(o.value,a.name) AS name, a.musicbrainz_id
FROM artist a LEFT JOIN metadata_override o
    ON o.scope='artist' AND o.entity_id=a.id AND o.field='name';

CREATE VIEW catalog_group AS
SELECT g.id,g.artist_id,
    coalesce((SELECT value FROM metadata_override WHERE scope='release' AND entity_id=g.id AND field='title'),g.title) AS title,
    coalesce((SELECT CAST(value AS INTEGER) FROM metadata_override WHERE scope='release' AND entity_id=g.id AND field='originalYear'),g.original_year) AS original_year,
    g.display_year,g.release_group_mbid,
    coalesce((SELECT value FROM metadata_override WHERE scope='release' AND entity_id=g.id AND field='releaseTypes'),g.release_types) AS release_types
FROM album_group g;

CREATE VIEW catalog_edition AS
SELECT e.id,e.group_id,e.folder,
    coalesce((SELECT value FROM metadata_override WHERE scope='edition' AND entity_id=e.id AND field='label'),e.label) AS label,
    coalesce((SELECT CAST(value AS INTEGER) FROM metadata_override WHERE scope='edition' AND entity_id=e.id AND field='year'),e.edition_year) AS edition_year,
    e.release_mbid,e.created,e.recognition
FROM edition e;

CREATE VIEW catalog_track AS
SELECT t.id,t.edition_id,t.path,t.available,t.sha256,
    coalesce((SELECT value FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='title'),t.title) AS title,
    coalesce((SELECT value FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='artist'),
        CASE WHEN lower(t.artist)=lower(a.name) THEN ca.name ELSE t.artist END) AS artist,
    coalesce((SELECT CAST(value AS INTEGER) FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='disc'),t.disc) AS disc,
    coalesce((SELECT CAST(value AS INTEGER) FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='position'),t.position) AS position,
    t.seconds,t.bytes,t.suffix,t.recording_mbid,t.release_track_mbid,t.audio_hash,t.sonic_features,
    coalesce((SELECT value FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='genre'),t.genre) AS genre,
    t.lyrics,t.lyrics_synced,t.lyrics_layers,t.sampling_rate,t.bit_depth,t.bit_rate
FROM track t JOIN edition e ON e.id=t.edition_id JOIN album_group g ON g.id=e.group_id
JOIN artist a ON a.id=g.artist_id JOIN catalog_artist ca ON ca.id=a.id;

CREATE VIEW catalog_artist_art AS
SELECT artist_id,mime,image,revision FROM artist_art_override
UNION ALL
SELECT artist_id,mime,image,revision FROM artist_art a
WHERE NOT EXISTS(SELECT 1 FROM artist_art_override o WHERE o.artist_id=a.artist_id);
