CREATE TABLE feedback_identity (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    encrypted_nsec TEXT NOT NULL CHECK (length(encrypted_nsec) = 162)
) STRICT;
