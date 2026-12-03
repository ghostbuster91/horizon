-- ADR 0026: what a snapshot was uploaded from decides what may replace it.
--
-- A snapshot's key is (repo_id, commit_sha, tool_name), without the ref, and a re-upload of
-- the same commit replaces it. So a job GHE started for that commit on any other ref could
-- replace the snapshot `main` or a release tag uploaded. `from_protected_ref` is GHE's own
-- word, from the Actions OIDC token's `ref_protected` claim, that the upload came from a
-- job on a ref GHE protects. A snapshot that has it is replaced only by an upload that has
-- it too, or by a tag's (`SnapshotWriter.replaceSnapshot`).
--
-- `false` for everything that existed before, and for every upload GHE does not vouch for
-- in that way: an upload token's, a signed-in human's, a pull request's, an Actions job's
-- on an unprotected ref. Those replace one another as they always did, except that a pull
-- request's replaces only its own, which the snapshot's `ref` already says.
--
-- On `index_upload` it is recorded at `createIndexUpload`, when the token is in hand; the
-- worker copies it to the snapshot it creates.
ALTER TABLE index_upload ADD COLUMN from_protected_ref boolean NOT NULL DEFAULT false;

ALTER TABLE snapshot ADD COLUMN from_protected_ref boolean NOT NULL DEFAULT false;
