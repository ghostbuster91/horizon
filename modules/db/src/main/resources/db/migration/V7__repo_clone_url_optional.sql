-- ADR 0014: Horizon no longer clones repositories, so `clone_url` drives nothing. It is
-- kept as optional repository metadata: `createIndexUpload` and `horizon repo register`
-- record it when given, and an upload without one leaves a recorded URL in place.
ALTER TABLE repo
    ALTER COLUMN clone_url DROP NOT NULL;
