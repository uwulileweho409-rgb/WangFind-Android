-- files.id is INTEGER PRIMARY KEY. A backwards scan gives baseline ASC,
-- event_time DESC and the implicit rowid DESC without storing the ID twice.
CREATE INDEX by_inbox ON files(baseline DESC,event_time ASC)
WHERE pending=0 AND hidden=0 AND dir=0;
