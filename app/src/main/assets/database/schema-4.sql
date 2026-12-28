-- Only observations of an explicit MediaStore write or trash flag. Never
-- record file names, paths, search terms, provider package names or contents.
CREATE TABLE media_holds (
    seq INTEGER PRIMARY KEY,
    volume_key TEXT NOT NULL,
    object_key TEXT NOT NULL,
    size INTEGER NOT NULL,
    modified INTEGER NOT NULL,
    pending INTEGER NOT NULL CHECK(pending IN (5,7,9,11,13,15)),
    baseline INTEGER NOT NULL,
    seen INTEGER NOT NULL,
    added INTEGER NOT NULL,
    event_time INTEGER NOT NULL,
    UNIQUE(volume_key,object_key)
);
-- next
-- Bound detached evidence even for a provider that never sends releases.
-- The current files row remains authoritative independently of this cache.
CREATE TRIGGER limit_media_holds AFTER INSERT ON media_holds
WHEN (SELECT COUNT(*) FROM media_holds)>8192
BEGIN
    DELETE FROM media_holds WHERE seq=(SELECT MIN(seq) FROM media_holds);
END;
