CREATE TABLE volumes (
    root TEXT PRIMARY KEY NOT NULL,
    ready INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;
-- next
CREATE TABLE scans (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    root TEXT UNIQUE NOT NULL,
    whole INTEGER NOT NULL
);
-- next
CREATE TABLE files (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    path TEXT UNIQUE NOT NULL,
    parent TEXT NOT NULL,
    root TEXT NOT NULL,
    name TEXT NOT NULL,
    dir INTEGER NOT NULL,
    size INTEGER NOT NULL,
    modified INTEGER NOT NULL,
    mime TEXT NOT NULL,
    ext TEXT NOT NULL,
    kind TEXT NOT NULL,
    source TEXT NOT NULL,
    evidence TEXT NOT NULL,
    confidence INTEGER NOT NULL,
    added INTEGER NOT NULL,
    seen INTEGER NOT NULL,
    confirmed INTEGER NOT NULL,
    identity TEXT NOT NULL,
    hidden INTEGER NOT NULL,
    pending INTEGER NOT NULL,
    baseline INTEGER NOT NULL,
    event_time INTEGER NOT NULL,
    search_key TEXT NOT NULL,
    stamp INTEGER NOT NULL,
    stale INTEGER NOT NULL DEFAULT 0
);
-- next
CREATE INDEX by_dir ON files(parent,dir DESC,name COLLATE NOCASE);
-- next
CREATE INDEX by_identity ON files(root,identity) WHERE identity<>'';
-- next
CREATE INDEX by_event ON files(event_time DESC,id DESC);
-- next
CREATE INDEX by_ext ON files(ext,event_time DESC,id DESC);
-- next
CREATE INDEX by_size ON files(size DESC,id DESC);
-- next
CREATE INDEX by_name ON files(name COLLATE NOCASE,id);
-- next
CREATE INDEX by_modified ON files(modified DESC,id DESC);
-- next
CREATE INDEX by_stale ON files(stale) WHERE stale<>0;
