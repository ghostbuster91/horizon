-- ADR 0023: GHE's own id for the repository, which is what makes a `repo` row one
-- repository rather than whatever GHE currently serves under a name. A name can be changed
-- (a rename, a transfer) and reused (a new repository under a deleted one's name); the id
-- cannot.
--
-- Recorded by every upload, from the same source it cannot forge as the visibility
-- (ADR 0018). NULL for a row no upload has touched since this column appeared, and for one
-- `horizon repo register` created: such a row is still known by its name alone, and the
-- first upload under that name gives it its id.
ALTER TABLE repo
    ADD COLUMN ghe_repo_id bigint;

CREATE UNIQUE INDEX repo_ghe_repo_id ON repo (ghe_repo_id) WHERE ghe_repo_id IS NOT NULL;
