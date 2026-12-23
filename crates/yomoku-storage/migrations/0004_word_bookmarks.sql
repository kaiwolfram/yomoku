ALTER TABLE vocabulary ADD COLUMN bookmarked INTEGER NOT NULL DEFAULT 0 CHECK (bookmarked IN (0, 1));
CREATE INDEX vocabulary_bookmarked_surface ON vocabulary(surface) WHERE bookmarked = 1;
