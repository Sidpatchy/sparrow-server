-- A merge only changes the displayed artist. Keep original artist and release identities.
CREATE TABLE artist_merge (
    artist_id TEXT PRIMARY KEY REFERENCES artist(id),
    primary_id TEXT NOT NULL REFERENCES artist(id),
    CHECK(artist_id<>primary_id)
);
CREATE INDEX artist_merge_primary ON artist_merge(primary_id);

CREATE VIEW artist_identity AS
SELECT a.id,coalesce(m.primary_id,a.id) AS primary_id
FROM artist a LEFT JOIN artist_merge m ON m.artist_id=a.id;

DROP VIEW catalog_track;
DROP VIEW catalog_group;
CREATE VIEW catalog_group AS
SELECT g.id,i.primary_id AS artist_id,
    coalesce((SELECT value FROM metadata_override WHERE scope='release' AND entity_id=g.id AND field='title'),g.title) AS title,
    coalesce((SELECT CAST(value AS INTEGER) FROM metadata_override WHERE scope='release' AND entity_id=g.id AND field='originalYear'),g.original_year) AS original_year,
    g.display_year,g.release_group_mbid,
    coalesce((SELECT value FROM metadata_override WHERE scope='release' AND entity_id=g.id AND field='releaseTypes'),g.release_types) AS release_types
FROM album_group g JOIN artist_identity i ON i.id=g.artist_id;

CREATE VIEW catalog_track AS
SELECT t.id,t.edition_id,t.path,t.available,t.sha256,
    coalesce((SELECT value FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='title'),t.title) AS title,
    coalesce((SELECT value FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='artist'),
        CASE WHEN lower(t.artist)=lower(original.name) OR lower(t.artist)=lower(primary_artist.name)
            OR EXISTS(SELECT 1 FROM artist_merge m JOIN artist a ON a.id=m.artist_id
                WHERE m.primary_id=i.primary_id AND lower(a.name)=lower(t.artist))
        THEN ca.name ELSE t.artist END) AS artist,
    coalesce((SELECT CAST(value AS INTEGER) FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='disc'),t.disc) AS disc,
    coalesce((SELECT CAST(value AS INTEGER) FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='position'),t.position) AS position,
    t.seconds,t.bytes,t.suffix,t.recording_mbid,t.release_track_mbid,t.audio_hash,t.sonic_features,
    coalesce((SELECT value FROM metadata_override WHERE scope='track' AND entity_id=t.id AND field='genre'),t.genre) AS genre,
    t.lyrics,t.lyrics_synced,t.lyrics_layers,t.sampling_rate,t.bit_depth,t.bit_rate
FROM track t JOIN edition e ON e.id=t.edition_id JOIN album_group g ON g.id=e.group_id
JOIN artist original ON original.id=g.artist_id JOIN artist_identity i ON i.id=g.artist_id
JOIN artist primary_artist ON primary_artist.id=i.primary_id JOIN catalog_artist ca ON ca.id=i.primary_id;

-- A primary artist's artwork wins. If missing, use a merged artist's image without copying it.
CREATE VIEW display_artist_art AS
SELECT primary_id AS artist_id,source_artist_id,mime,image,revision FROM (
    SELECT i.primary_id,a.artist_id AS source_artist_id,a.mime,a.image,a.revision,
        row_number() OVER(PARTITION BY i.primary_id ORDER BY
            CASE WHEN i.id=i.primary_id THEN 0 ELSE 1 END,i.id) AS priority
    FROM artist_identity i JOIN catalog_artist_art a ON a.artist_id=i.id
) ranked WHERE priority=1;
