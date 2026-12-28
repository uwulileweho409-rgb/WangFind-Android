CREATE TABLE history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    query TEXT UNIQUE NOT NULL
);
-- next
CREATE TABLE recent_moves (
    root TEXT NOT NULL,
    identity TEXT NOT NULL,
    old_id INTEGER NOT NULL,
    size INTEGER NOT NULL,
    modified INTEGER NOT NULL,
    dir INTEGER NOT NULL,
    pending INTEGER NOT NULL,
    seen INTEGER NOT NULL,
    added INTEGER NOT NULL,
    baseline INTEGER NOT NULL,
    expires INTEGER NOT NULL,
    PRIMARY KEY(root,identity)
) WITHOUT ROWID;
-- next
CREATE INDEX by_expiry ON recent_moves(expires);
