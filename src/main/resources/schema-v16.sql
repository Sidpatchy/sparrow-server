-- Manual matches are independent of detected tags and user-entered corrections.
-- An empty mbid explicitly suppresses automatic identification.
CREATE TABLE metadata_match (
    scope TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    field TEXT NOT NULL,
    value TEXT NOT NULL,
    source TEXT NOT NULL,
    PRIMARY KEY(scope,entity_id,field)
);
CREATE INDEX metadata_match_source ON metadata_match(scope,source);
CREATE VIEW catalog_metadata_value AS
SELECT scope,entity_id,field,value FROM metadata_override
UNION ALL
SELECT scope,entity_id,field,value FROM metadata_match m
WHERE NOT EXISTS(SELECT 1 FROM metadata_override o
    WHERE o.scope=m.scope AND o.entity_id=m.entity_id AND o.field=m.field);

DROP VIEW catalog_track;
DROP VIEW catalog_group;
DROP VIEW catalog_edition;
DROP VIEW catalog_artist;
CREATE VIEW catalog_artist AS
SELECT a.id,
    coalesce((SELECT value FROM catalog_metadata_value WHERE scope='artist' AND entity_id=a.id AND field='name'),a.name) AS name,
    nullif(coalesce((SELECT value FROM metadata_match WHERE scope='artist' AND entity_id=a.id AND field='mbid'),a.musicbrainz_id),'') AS musicbrainz_id
FROM artist a;

CREATE VIEW catalog_group AS
SELECT g.id,i.primary_id AS artist_id,
    coalesce((SELECT value FROM catalog_metadata_value WHERE scope='release' AND entity_id=g.id AND field='title'),g.title) AS title,
    CAST(nullif(coalesce((SELECT value FROM catalog_metadata_value WHERE scope='release' AND entity_id=g.id AND field='originalYear'),CAST(g.original_year AS TEXT)),'') AS INTEGER) AS original_year,
    g.display_year,
    nullif(coalesce((SELECT value FROM metadata_match WHERE scope='release' AND entity_id=g.id AND field='mbid'),g.release_group_mbid),'') AS release_group_mbid,
    coalesce((SELECT value FROM catalog_metadata_value WHERE scope='release' AND entity_id=g.id AND field='releaseTypes'),g.release_types) AS release_types
FROM album_group g JOIN artist_identity i ON i.id=coalesce(
    (SELECT value FROM catalog_metadata_value WHERE scope='release' AND entity_id=g.id AND field='albumArtistId'),g.artist_id);

CREATE VIEW catalog_edition AS
SELECT e.id,e.group_id,e.folder,
    coalesce((SELECT value FROM catalog_metadata_value WHERE scope='edition' AND entity_id=e.id AND field='label'),e.label) AS label,
    CAST(nullif(coalesce((SELECT value FROM catalog_metadata_value WHERE scope='edition' AND entity_id=e.id AND field='year'),CAST(e.edition_year AS TEXT)),'') AS INTEGER) AS edition_year,
    nullif(coalesce((SELECT value FROM metadata_match WHERE scope='edition' AND entity_id=e.id AND field='mbid'),e.release_mbid),'') AS release_mbid,
    e.created,e.recognition
FROM edition e;

CREATE VIEW catalog_track AS
SELECT t.id,t.edition_id,t.path,t.available,t.sha256,
    coalesce((SELECT value FROM catalog_metadata_value WHERE scope='track' AND entity_id=t.id AND field='title'),t.title) AS title,
    coalesce((SELECT value FROM catalog_metadata_value WHERE scope='track' AND entity_id=t.id AND field='artist'),
        CASE WHEN lower(t.artist)=lower(original.name) OR lower(t.artist)=lower(primary_artist.name)
            OR EXISTS(SELECT 1 FROM artist_merge m JOIN artist a ON a.id=m.artist_id
                WHERE m.primary_id=g.artist_id AND lower(a.name)=lower(t.artist))
        THEN ca.name ELSE t.artist END) AS artist,
    coalesce((SELECT CAST(value AS INTEGER) FROM catalog_metadata_value WHERE scope='track' AND entity_id=t.id AND field='disc'),t.disc) AS disc,
    coalesce((SELECT CAST(value AS INTEGER) FROM catalog_metadata_value WHERE scope='track' AND entity_id=t.id AND field='position'),t.position) AS position,
    t.seconds,t.bytes,t.suffix,
    nullif(coalesce((SELECT value FROM metadata_match WHERE scope='track' AND entity_id=t.id AND field='mbid'),t.recording_mbid),'') AS recording_mbid,
    nullif(coalesce((SELECT value FROM metadata_match WHERE scope='track' AND entity_id=t.id AND field='releaseTrackId'),t.release_track_mbid),'') AS release_track_mbid,
    t.audio_hash,t.sonic_features,
    coalesce((SELECT value FROM catalog_metadata_value WHERE scope='track' AND entity_id=t.id AND field='genre'),t.genre) AS genre,
    t.lyrics,t.lyrics_synced,t.lyrics_layers,t.sampling_rate,t.bit_depth,t.bit_rate
FROM track t JOIN edition e ON e.id=t.edition_id JOIN album_group raw_group ON raw_group.id=e.group_id
JOIN catalog_group g ON g.id=raw_group.id JOIN artist original ON original.id=raw_group.artist_id
JOIN artist primary_artist ON primary_artist.id=g.artist_id JOIN catalog_artist ca ON ca.id=g.artist_id;

CREATE TABLE edition_art_override (
    edition_id TEXT PRIMARY KEY REFERENCES edition(id),
    mime TEXT NOT NULL,
    image BYTEA NOT NULL,
    revision TEXT NOT NULL
);
DROP VIEW catalog_edition_art;
CREATE VIEW catalog_edition_art AS
SELECT edition_id,mime,image,'edition:' || edition_id || ':' || revision AS cover_id
    FROM edition_art_override
UNION ALL
SELECT entity_id,mime,image,'edition:' || entity_id || ':' || id FROM selected_online_art o WHERE scope='edition'
    AND NOT EXISTS(SELECT 1 FROM edition_art_override x WHERE x.edition_id=o.entity_id)
UNION ALL
SELECT edition_id,mime,image,edition_id FROM edition_art a
    WHERE NOT EXISTS(SELECT 1 FROM edition_art_override x WHERE x.edition_id=a.edition_id)
    AND NOT EXISTS(SELECT 1 FROM selected_online_art x WHERE x.scope='edition' AND x.entity_id=a.edition_id)
UNION ALL
SELECT entity_id,mime,image,'edition:' || entity_id || ':' || id FROM detected_online_art o WHERE scope='edition'
    AND o.priority<10000
    AND NOT EXISTS(SELECT 1 FROM edition_art_override x WHERE x.edition_id=o.entity_id)
    AND NOT EXISTS(SELECT 1 FROM selected_online_art x WHERE x.scope='edition' AND x.entity_id=o.entity_id)
    AND NOT EXISTS(SELECT 1 FROM edition_art x WHERE x.edition_id=o.entity_id);

DROP VIEW display_artist_art;
DROP VIEW catalog_artist_art;
CREATE VIEW catalog_artist_art AS
SELECT artist_id,mime,image,revision FROM artist_art_override
UNION ALL
SELECT entity_id,mime,image,id FROM selected_online_art o WHERE scope='artist'
    AND NOT EXISTS(SELECT 1 FROM artist_art_override x WHERE x.artist_id=o.entity_id)
UNION ALL
SELECT artist_id,mime,image,revision FROM artist_art a
    WHERE NOT EXISTS(SELECT 1 FROM artist_art_override x WHERE x.artist_id=a.artist_id)
    AND NOT EXISTS(SELECT 1 FROM selected_online_art x WHERE x.scope='artist' AND x.entity_id=a.artist_id)
UNION ALL
SELECT entity_id,mime,image,id FROM detected_online_art o WHERE scope='artist'
    AND o.priority<10000
    AND NOT EXISTS(SELECT 1 FROM artist_art_override x WHERE x.artist_id=o.entity_id)
    AND NOT EXISTS(SELECT 1 FROM selected_online_art x WHERE x.scope='artist' AND x.entity_id=o.entity_id)
    AND NOT EXISTS(SELECT 1 FROM artist_art x WHERE x.artist_id=o.entity_id);

CREATE VIEW display_artist_art AS
SELECT primary_id AS artist_id,source_artist_id,mime,image,revision FROM (
    SELECT i.primary_id,a.artist_id AS source_artist_id,a.mime,a.image,a.revision,
        row_number() OVER(PARTITION BY i.primary_id ORDER BY
            CASE WHEN i.id=i.primary_id THEN 0 ELSE 1 END,i.id) AS priority
    FROM artist_identity i JOIN catalog_artist_art a ON a.artist_id=i.id
) ranked WHERE priority=1;
