-- Preserve acquisition order when regular edits or late MediaStore registration
-- change the current filesystem timestamps. User files are never involved.
UPDATE files SET event_time=modified
WHERE baseline=1 AND seen>0 AND added>seen+60000;
-- next
ALTER TABLE recent_moves ADD COLUMN baseline_time INTEGER;
-- next
-- Nonzero pending values keep their v1/v2 meaning. The extra bits retain
-- lifecycle evidence only on rows that would already be excluded from search.
CREATE INDEX IF NOT EXISTS by_media_pending ON files(root,parent,confirmed) WHERE pending>=4;
