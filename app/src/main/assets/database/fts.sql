CREATE VIRTUAL TABLE grams USING fts4(tokens, tokenize=simple, matchinfo=fts3);
-- next
CREATE TRIGGER remove_grams AFTER DELETE ON files BEGIN
    DELETE FROM grams WHERE docid=OLD.id;
END;
