ALTER TABLE album_group ADD COLUMN release_type_source TEXT;
CREATE TABLE artwork_option (
    id TEXT PRIMARY KEY,
    scope TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    priority INTEGER NOT NULL,
    label TEXT NOT NULL,
    source TEXT NOT NULL,
    mime TEXT NOT NULL,
    image BYTEA NOT NULL
);
CREATE INDEX artwork_entity ON artwork_option(scope,entity_id,priority,id);

CREATE VIEW detected_online_art AS
SELECT o.* FROM artwork_option o WHERE o.id=(
    SELECT x.id FROM artwork_option x WHERE x.scope=o.scope AND x.entity_id=o.entity_id
    ORDER BY x.priority,x.id LIMIT 1
);
CREATE VIEW selected_online_art AS
SELECT o.* FROM artwork_option o JOIN metadata_override m
    ON m.scope=o.scope AND m.entity_id=o.entity_id AND m.field='artwork' AND m.value=o.id;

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
    AND NOT EXISTS(SELECT 1 FROM artist_art_override x WHERE x.artist_id=o.entity_id)
    AND NOT EXISTS(SELECT 1 FROM selected_online_art x WHERE x.scope='artist' AND x.entity_id=o.entity_id)
    AND NOT EXISTS(SELECT 1 FROM artist_art x WHERE x.artist_id=o.entity_id);

CREATE VIEW catalog_edition_art AS
SELECT entity_id AS edition_id,mime,image,'edition:' || entity_id || ':' || id AS cover_id
    FROM selected_online_art WHERE scope='edition'
UNION ALL
SELECT edition_id,mime,image,edition_id FROM edition_art a
    WHERE NOT EXISTS(SELECT 1 FROM selected_online_art x WHERE x.scope='edition' AND x.entity_id=a.edition_id)
UNION ALL
SELECT entity_id,mime,image,'edition:' || entity_id || ':' || id FROM detected_online_art o WHERE scope='edition'
    AND NOT EXISTS(SELECT 1 FROM selected_online_art x WHERE x.scope='edition' AND x.entity_id=o.entity_id)
    AND NOT EXISTS(SELECT 1 FROM edition_art x WHERE x.edition_id=o.entity_id);
