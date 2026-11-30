-- ADR 0014: Horizon no longer clones repositories, and nothing else used the clone URL.
ALTER TABLE repo
    DROP COLUMN clone_url;
